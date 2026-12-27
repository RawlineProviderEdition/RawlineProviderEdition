package mobile

import (
	"context"
	"net"
	"sync"

	"github.com/sagernet/sing-box/adapter"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
)

// warpStop ends a registration; the zero value is ready, and Cancel also works before the registration starts.
type warpStop struct {
	access    sync.Mutex
	cancelled bool
	cancel    context.CancelFunc
}

// Cancel ends the registration that runs with this request, or refuses the one that is about to.
func (r *WarpRegisterRequest) Cancel() {
	r.stop.access.Lock()
	defer r.stop.access.Unlock()
	r.stop.cancelled = true
	if r.stop.cancel != nil {
		r.stop.cancel()
	}
}

func (r *WarpRegisterRequest) cancellable(parent context.Context) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithCancel(parent)
	r.stop.access.Lock()
	defer r.stop.access.Unlock()
	r.stop.cancel = cancel
	if r.stop.cancelled {
		cancel()
	}
	return ctx, cancel
}

// The app UID bypasses Android's TUN; use the same outbound as FetchThroughProxy.
func (i *Instance) WarpRegister(request *WarpRegisterRequest) (*WarpIdentity, error) {
	if i == nil || !i.running() || i.outbounds == nil {
		return nil, E.New("instance is not running")
	}
	outbound, ok := i.outbounds.Outbound("proxy")
	if !ok {
		outbound = i.outbounds.Default()
	}
	if outbound == nil {
		return nil, E.New("no proxy outbound")
	}
	return warpRegister(i.handle.Context(), request, dialThrough(outbound))
}

// WarpRegisterThrough registers through a server that is not connected: test holds its test config and outbound tag.
func WarpRegisterThrough(platform PlatformInterface, test *TestRequest, request *WarpRegisterRequest) (*WarpIdentity, error) {
	if test == nil || request == nil {
		return nil, E.New("nil request")
	}
	env, err := prepareTestEnv(nil, false, platform, test)
	if err != nil {
		return nil, err
	}
	defer env.close()
	if len(env.tags) == 0 {
		return nil, E.New("the server has no outbound")
	}
	outbound, loaded := env.box.Outbound().Outbound(env.tags[0])
	if !loaded {
		return nil, E.New("outbound not found: ", env.tags[0])
	}
	return warpRegister(context.Background(), request, dialThrough(outbound))
}

func dialThrough(outbound adapter.Outbound) func(context.Context, string, string) (net.Conn, error) {
	return func(ctx context.Context, network, address string) (net.Conn, error) {
		return outbound.DialContext(ctx, network, M.ParseSocksaddr(address))
	}
}
