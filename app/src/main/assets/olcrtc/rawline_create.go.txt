// Rawline: a VK Teams call the server makes itself.
//
// olcRTC joins an existing VK Teams call; CreateRoom starts one as a guest and
// returns its invite, so a server needs no invite from the user ("mode: gen").
// The build copies this file into internal/auth/vkteams (see hook.py); the
// guest chain and the join stay olcRTC's own.
package vkteams

import (
	"context"
	"fmt"
	"net/url"

	"github.com/openlibrecommunity/olcrtc/internal/auth"
	"github.com/openlibrecommunity/olcrtc/internal/protect"
)

// rawlineScope is the scope of a guest that has no call link yet.
const rawlineScope = "probe"

var _ auth.RoomCreator = Provider{}

// CreateRoom starts a call as a VK Teams guest and returns its canonical
// invite, the room string both ends of the tunnel must share.
func (p Provider) CreateRoom(ctx context.Context, cfg auth.Config) (string, error) {
	client := protect.NewHTTPClient(cfg.Resolver)
	defer client.CloseIdleConnections()
	ctx, cancel := context.WithTimeout(ctx, requestWait)
	defer cancel()

	guest, err := p.guestAuth(ctx, client, guestName(), rawlineScope)
	if err != nil {
		return "", err
	}
	aimsID, err := p.startSession(ctx, client, guest)
	if err != nil {
		return "", err
	}
	okToken, err := p.callToken(ctx, client, aimsID)
	if err != nil {
		return "", err
	}
	session, _, err := p.anonymLogin(ctx, client, okToken, guest.SN)
	if err != nil {
		return "", err
	}
	form := url.Values{}
	form.Set("conversationId", uuidV4())
	form.Set("isVideo", "true")
	form.Set("protocolVersion", protoVersion)
	form.Set("createJoinLink", "true")
	form.Set("anonymToken", okToken)
	form.Set("session_key", session)
	var started struct {
		JoinLink string `json:"join_link"`
	}
	if err := p.fbPost(ctx, client, "vchat.startConversation", form, &started); err != nil {
		return "", err
	}
	_, link, err := parseRoom(started.JoinLink)
	if err != nil {
		return "", fmt.Errorf("vkteams: created call: %w", err)
	}
	return link, nil
}
