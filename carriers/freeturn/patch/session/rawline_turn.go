package session

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/pion/stun/v4"
	"github.com/samosvalishe/free-turn-proxy/internal/config"
	"github.com/samosvalishe/free-turn-proxy/internal/provider"
)

// RawlineTurnURL and RawlineTurnKey name Rawline's loopback TURN helper (qwdtt -turn-account-config, VK Teams).
// Set, they replace the VK account: buildProvider returns rawlineTurn before it looks at the links.
var RawlineTurnURL, RawlineTurnKey string

func rawlineTurnProvider(cfg *config.Client) provider.Provider {
	if RawlineTurnURL == "" || cfg.Provider.Name != config.ProviderVK {
		return nil
	}
	per := cfg.VK.StreamsPerCred
	if per <= 0 {
		per = 12
	}
	return &rawlineTurn{url: RawlineTurnURL, key: RawlineTurnKey, perCall: per, refresh: map[int]bool{},
		client: &http.Client{Timeout: 90 * time.Second}}
}

// rawlineTurn asks the helper for one call's TURN per StreamsPerCred streams, as the VK provider shares one call.
type rawlineTurn struct {
	url, key string
	perCall  int
	client   *http.Client
	mu       sync.Mutex
	refresh  map[int]bool
}

func (p *rawlineTurn) group(streamID int) int { return streamID / p.perCall }

func (p *rawlineTurn) GetCredentials(ctx context.Context, streamID int) (provider.Credentials, error) {
	group := p.group(streamID)
	p.mu.Lock()
	refresh := p.refresh[group]
	delete(p.refresh, group)
	p.mu.Unlock()
	address := p.url + "?group=" + strconv.Itoa(group)
	if refresh {
		address += "&refresh=1"
	}
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, address, nil)
	if err != nil {
		return provider.Credentials{}, err
	}
	request.Header.Set("Authorization", "Bearer "+p.key)
	response, err := p.client.Do(request)
	if err != nil {
		return provider.Credentials{}, fmt.Errorf("VK Teams: %w", err)
	}
	defer response.Body.Close()
	body, err := io.ReadAll(io.LimitReader(response.Body, 1<<20))
	if err != nil {
		return provider.Credentials{}, err
	}
	if response.StatusCode != http.StatusOK {
		return provider.Credentials{}, fmt.Errorf("VK Teams: %s", strings.TrimSpace(string(body)))
	}
	var lease struct {
		User string   `json:"u"`
		Pass string   `json:"p"`
		URLs []string `json:"urls"`
	}
	if err := json.Unmarshal(body, &lease); err != nil {
		return provider.Credentials{}, errors.New("VK Teams: invalid TURN helper answer")
	}
	credentials := provider.Credentials{User: lease.User, Pass: lease.Pass}
	for _, raw := range lease.URLs {
		address := strings.TrimPrefix(strings.TrimPrefix(strings.SplitN(strings.TrimSpace(raw), "?", 2)[0], "turn:"), "turns:")
		if address != "" {
			credentials.ServerAddrs = append(credentials.ServerAddrs, address)
		}
	}
	if credentials.User == "" || credentials.Pass == "" || len(credentials.ServerAddrs) == 0 {
		return provider.Credentials{}, errors.New("VK Teams: no TURN in the call")
	}
	return credentials, nil
}

func (*rawlineTurn) IsAuthError(err error) bool {
	var e *stun.TurnError
	if !errors.As(err, &e) {
		return false
	}
	switch e.ErrorCodeAttr.Code {
	case stun.CodeUnauthorized, stun.CodeWrongCredentials, stun.CodeStaleNonce:
		return true
	}
	return false
}

func (p *rawlineTurn) HandleAuthError(streamID int) bool { p.DropCredentials(streamID); return true }

// DropCredentials makes the helper start a new call for the group: the relay refused this one.
func (p *rawlineTurn) DropCredentials(streamID int) {
	p.mu.Lock()
	defer p.mu.Unlock()
	p.refresh[p.group(streamID)] = true
}

func (*rawlineTurn) ResetErrors(int)         {}
func (*rawlineTurn) BackoffUntilUnix() int64 { return 0 }
func (*rawlineTurn) Name() string            { return "vk-teams" }
