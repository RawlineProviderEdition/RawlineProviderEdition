package mobile

import (
	"context"
	"net"
	"strings"
	"testing"
	"time"
)

func TestWarpRegistrationStopsWhenCancelled(t *testing.T) {
	for _, early := range []bool{true, false} {
		request := &WarpRegisterRequest{TunnelType: "wireguard"}
		dialed := make(chan struct{}, 16)
		// A server that takes the connection and never lets it through.
		dial := func(ctx context.Context, _, _ string) (net.Conn, error) {
			dialed <- struct{}{}
			<-ctx.Done()
			return nil, ctx.Err()
		}
		if early {
			request.Cancel()
		} else {
			go func() {
				<-dialed
				request.Cancel()
			}()
		}
		started := time.Now()
		_, err := warpRegister(context.Background(), request, dial)
		// The API client joins the failures of its hosts as text.
		if err == nil || !strings.Contains(err.Error(), context.Canceled.Error()) {
			t.Fatalf("early=%v: %v", early, err)
		}
		if passed := time.Since(started); passed > 5*time.Second {
			t.Fatalf("early=%v: the registration went on for %v", early, passed)
		}
	}
}

func TestWarpRegistrationRequiresLiveInstance(t *testing.T) {
	for _, current := range []*Instance{nil, {}, {started: true, closed: true}} {
		if _, err := current.WarpRegister(&WarpRegisterRequest{TunnelType: "wireguard"}); err == nil {
			t.Fatal("registration must not fall back to a direct request")
		}
	}
	if _, err := WarpRegisterThrough(nil, &TestRequest{CoreConfig: "{"}, &WarpRegisterRequest{TunnelType: "wireguard"}); err == nil {
		t.Fatal("a server that does not start must not be passed over")
	}
}
