// Rawline: VK Teams guest calls for olcRTC (provider "vkteams").
//
// VK Teams calls run on the same OK Calls platform (calls.okcdn.ru) as VK
// Calls, so the vkcalls engine carries them unchanged: only the guest login
// differs. A VK Teams guest signs in with no account, as the VK Teams web app
// does for an invite (https://calls.myteam.mail.ru/join/<code>), and the call
// service answers joinConversationByLink with the same signaling endpoint,
// token and ICE servers that a VK Calls guest gets.
//
// CreateRoom starts a call as a guest and returns its invite, so a server can
// make its own room without any account. The build copies this file into
// internal/auth/vkcalls and registers TeamsProvider as "vkteams".
package vkcalls

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"time"

	"github.com/openlibrecommunity/olcrtc/internal/auth"
	"github.com/openlibrecommunity/olcrtc/internal/protect"
)

const (
	// TeamsInviteHost is where VK Teams call invites point.
	TeamsInviteHost = "calls.myteam.mail.ru"
	teamsAPIBase    = "https://u.myteam.vmailru.net/api/v150/"
	teamsAppKey     = "CIAPPDKGDIHBABABA"
	teamsWimKey     = "ic1zmlWFTdkiTnkL"
	teamsOrigin     = "https://myteam.mail.ru"
)

// ErrTeamsInvite reports a room that is not a VK Teams call invite.
var ErrTeamsInvite = errors.New("vkteams: room must be https://calls.myteam.mail.ru/join/<code>")

// TeamsProvider issues guest credentials for VK Teams calls.
type TeamsProvider struct {
	// APIBase and FBBase default to the production endpoints; tests point
	// them at a fake server.
	APIBase string
	FBBase  string
}

// NewTeams returns a provider with the production endpoints.
func NewTeams() TeamsProvider { return TeamsProvider{} }

// Engine is vkcalls: the call itself is an OK Calls conversation.
func (TeamsProvider) Engine() string { return "vkcalls" }

// DefaultServiceURL is empty: an invite is needed, or gen mode makes one.
func (TeamsProvider) DefaultServiceURL() string { return "" }

// TeamsInviteCode returns the code of a VK Teams invite, or the code itself.
func TeamsInviteCode(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	code := raw
	if strings.Contains(raw, "://") {
		u, err := url.Parse(raw)
		if err != nil || u.Scheme != "https" || !strings.EqualFold(u.Host, TeamsInviteHost) || u.User != nil ||
			u.RawQuery != "" || u.Fragment != "" {
			return "", ErrTeamsInvite
		}
		var ok bool
		if code, ok = strings.CutPrefix(strings.TrimSuffix(u.Path, "/"), "/join/"); !ok {
			return "", ErrTeamsInvite
		}
	}
	if code == "" || len(code) > 256 || strings.ContainsFunc(code, func(r rune) bool {
		return !(r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '-' || r == '_')
	}) {
		return "", ErrTeamsInvite
	}
	return code, nil
}

func teamsInvite(code string) string { return "https://" + TeamsInviteHost + "/join/" + code }

// Issue joins the invite in cfg.RoomURL as a VK Teams guest.
func (p TeamsProvider) Issue(ctx context.Context, cfg auth.Config) (auth.Credentials, error) {
	if cfg.RoomURL == "" {
		return auth.Credentials{}, ErrRoomURLRequired
	}
	if cfg.Token != "" {
		return auth.Credentials{}, ErrTokenUnsupported
	}
	code, err := TeamsInviteCode(cfg.RoomURL)
	if err != nil {
		return auth.Credentials{}, err
	}
	client := protect.NewHTTPClient(cfg.Resolver)
	ctx, cancel := context.WithTimeout(ctx, requestWait)
	defer cancel()
	token, session, err := p.guest(ctx, client, cfg.Name)
	if err != nil {
		return auth.Credentials{}, err
	}
	join := struct {
		Endpoint   string `json:"endpoint"`
		Token      string `json:"token"`
		ID         any    `json:"id"`
		DeviceIdx  any    `json:"device_idx"`
		ClientType string `json:"client_type"`
		P2PForbid  *bool  `json:"p2p_forbidden"`
		StunServer any    `json:"stun_server"`
		TurnServer any    `json:"turn_server"`
	}{}
	if err := p.call(ctx, client, stageJoin, map[string]string{
		"joinLink": code, "isVideo": strTrue, "protocolVersion": "5",
		"anonymToken": token, "session_key": session,
	}, &join); err != nil {
		return auth.Credentials{}, err
	}
	participant, _ := decimalOf(join.ID)
	endpoint := join.Endpoint
	if u, err := url.Parse(endpoint); err == nil && join.ClientType != "" {
		q := u.Query()
		q.Set("clientType", join.ClientType)
		u.RawQuery = q.Encode()
		endpoint = u.String()
	}
	return credentialsFromJoin(teamsInvite(code), participant, endpoint, join.Token,
		join.DeviceIdx, join.ClientType, join.P2PForbid, join.StunServer, join.TurnServer)
}

// CreateRoom starts a call as a VK Teams guest and returns its invite.
func (p TeamsProvider) CreateRoom(ctx context.Context, cfg auth.Config) (string, error) {
	client := protect.NewHTTPClient(cfg.Resolver)
	ctx, cancel := context.WithTimeout(ctx, requestWait)
	defer cancel()
	token, session, err := p.guest(ctx, client, cfg.Name)
	if err != nil {
		return "", err
	}
	var started struct {
		JoinLink string `json:"join_link"`
	}
	if err := p.call(ctx, client, "vchat.startConversation", map[string]string{
		"conversationId": randomUUID(), "isVideo": strTrue, "protocolVersion": "6", "createJoinLink": strTrue,
		"anonymToken": token, "session_key": session,
	}, &started); err != nil {
		return "", fmt.Errorf("%w: %w", ErrCreationUnknown, err)
	}
	code, err := TeamsInviteCode(started.JoinLink)
	if err != nil {
		return "", fmt.Errorf("%w: %w", ErrCreatedLinkInvalid, err)
	}
	return teamsInvite(code), nil
}

// guest signs in as a VK Teams guest and returns the call platform's anonym
// token and session key.
func (p TeamsProvider) guest(ctx context.Context, client *http.Client, name string) (string, string, error) {
	if name == "" {
		name = "Гость " + strconv.Itoa(100+int(time.Now().UnixNano()%900))
	}
	device := randomUUID()
	var guest struct {
		Results struct {
			Token string `json:"token"`
			SN    string `json:"sn"`
		} `json:"results"`
	}
	if err := p.teamsJSON(ctx, client, "rapi/auth/guest", map[string]any{
		"reqId": randomUUID(), "params": map[string]any{"name": name, "scopes": []string{"calls/probe"}},
	}, "", &guest); err != nil {
		return "", "", err
	}
	if guest.Results.Token == "" || guest.Results.SN == "" {
		return "", "", &GuestAPIError{Stage: "vkteams guest", Kind: "missing_token"}
	}
	form := url.Values{
		"ts": {strconv.FormatInt(time.Now().Unix(), 10)}, "a": {guest.Results.Token}, "userSn": {guest.Results.SN},
		"k": {teamsWimKey}, "view": {"online"}, "clientName": {"webVKTeams"}, "language": {"en-US"},
		"deviceId": {device}, "sessionTimeout": {"2592000"},
		"assertCaps": {"094613584C7F11D18222444553540000,0946135C4C7F11D18222444553540000"},
		"events":     {"myInfo,presence,webrtcMsg"},
	}
	var session struct {
		Response struct {
			Data struct {
				AimSID string `json:"aimsid"`
			} `json:"data"`
		} `json:"response"`
	}
	if err := p.teamsPost(ctx, client, "wim/aim/startSession", "application/x-www-form-urlencoded",
		form.Encode(), "", &session); err != nil {
		return "", "", err
	}
	aimsid := session.Response.Data.AimSID
	if aimsid == "" {
		return "", "", &GuestAPIError{Stage: "vkteams session", Kind: "missing_aimsid"}
	}
	var grant struct {
		Results struct {
			Token string `json:"token"`
		} `json:"results"`
	}
	if err := p.teamsJSON(ctx, client, "rapi/okcalls/getAuthToken", map[string]any{
		"reqId": randomUUID(), "aimsid": aimsid,
	}, aimsid, &grant); err != nil {
		return "", "", err
	}
	if grant.Results.Token == "" {
		return "", "", &GuestAPIError{Stage: "vkteams call grant", Kind: "missing_token"}
	}
	identity, err := json.Marshal(map[string]any{
		"version": 3, "device_id": device, "client_version": "1.1", "client_type": "SDK_JS",
		"auth_token": grant.Results.Token,
	})
	if err != nil {
		return "", "", fmt.Errorf("vkteams: session data: %w", err)
	}
	var login sdkSession
	if err := p.call(ctx, client, stageLogin, map[string]string{"session_data": string(identity)}, &login); err != nil {
		return "", "", err
	}
	if login.SessionKey == "" {
		return "", "", &GuestAPIError{Stage: stageLogin, Kind: "missing_session_key"}
	}
	return grant.Results.Token, login.SessionKey, nil
}

// call is one OK Calls method with the VK Teams application key.
func (p TeamsProvider) call(ctx context.Context, client *http.Client, method string, params map[string]string, out any) error {
	params["method"] = method
	params["format"] = "JSON"
	params["application_key"] = teamsAppKey
	base := p.FBBase
	if base == "" {
		base = fbProdBase
	}
	body, err := Provider{}.raw(ctx, client, base+"/fb.do", params)
	if err != nil {
		return err
	}
	return decodeAPI(body, method, out)
}

func (p TeamsProvider) teamsJSON(ctx context.Context, client *http.Client, path string, payload any, aimsid string, out any) error {
	body, err := json.Marshal(payload)
	if err != nil {
		return fmt.Errorf("vkteams: %s: %w", path, err)
	}
	return p.teamsPost(ctx, client, path, "application/json", string(body), aimsid, out)
}

func (p TeamsProvider) teamsPost(ctx context.Context, client *http.Client, path, contentType, body, aimsid string, out any) error {
	base := p.APIBase
	if base == "" {
		base = teamsAPIBase
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, base+path, strings.NewReader(body))
	if err != nil {
		return fmt.Errorf("vkteams: build request: %w", err)
	}
	req.Header.Set("Content-Type", contentType)
	req.Header.Set("Origin", teamsOrigin)
	req.Header.Set("Referer", teamsOrigin+"/")
	if aimsid != "" {
		req.Header.Set("X-Teams-Aimsid", aimsid)
	}
	resp, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("vkteams: %s: %w", path, err)
	}
	defer func() { _ = resp.Body.Close() }()
	data, err := io.ReadAll(io.LimitReader(resp.Body, requestLimit))
	if err != nil {
		return fmt.Errorf("vkteams: read body: %w", err)
	}
	if resp.StatusCode != http.StatusOK {
		//nolint:err113 // the redacted body only rides inside the error text
		return fmt.Errorf("vkteams: %s: http %d: %.200s", path, resp.StatusCode, redact(data))
	}
	dec := json.NewDecoder(bytes.NewReader(data))
	dec.UseNumber()
	if err := dec.Decode(out); err != nil {
		return &GuestAPIError{Stage: "vkteams " + path, Kind: "invalid_response"}
	}
	return nil
}

func randomUUID() string {
	h := randomToken(16)
	return h[0:8] + "-" + h[8:12] + "-4" + h[13:16] + "-a" + h[17:20] + "-" + h[20:32]
}
