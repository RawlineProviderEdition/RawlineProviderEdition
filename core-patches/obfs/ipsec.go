package obfs

import (
	"context"
	"errors"
	"net"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/bclswl0827/govpn"
	"github.com/bclswl0827/govpn/protocols/ikev2"
	"github.com/bclswl0827/govpn/protocols/l2tp"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/dialer"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
)

type ipsecOptions struct {
	option.DialerOptions
	option.ServerOptions
	Username string `json:"username,omitempty"`
	Password string `json:"password,omitempty"`
	PSK      string `json:"psk,omitempty"`
	LocalID  string `json:"local_id,omitempty"`
	RemoteID string `json:"remote_id,omitempty"`
	CA       string `json:"ca,omitempty"`
}

func registerIPsec(registry *outbound.Registry) {
	for _, protocol := range []string{"l2tp", "ikev2"} {
		outbound.Register[ipsecOptions](registry, protocol, func(ctx context.Context, _ adapter.Router, _ log.ContextLogger, tag string, options ipsecOptions) (adapter.Outbound, error) {
			return newIPsec(ctx, protocol, tag, options)
		})
	}
}

type ipsecOutbound struct {
	outbound.Adapter
	ctx     context.Context
	cancel  context.CancelFunc
	start   func(context.Context) (*govpn.Session, error)
	mu      sync.Mutex
	session *govpn.Session
}

func newIPsec(ctx context.Context, protocol, tag string, options ipsecOptions) (*ipsecOutbound, error) {
	if options.Server == "" || strings.ContainsAny(options.Server, " /\t\r\n") {
		return nil, errors.New("IPsec server address is required")
	}
	if options.Detour.Tag != "" {
		return nil, errors.New("IPsec must be the first hop; the IKE socket requires a direct underlay")
	}
	networkManager := service.FromContext[adapter.NetworkManager](ctx)
	router := service.FromContext[adapter.DNSRouter](ctx)
	boxContext := ctx
	openUnderlay := func(ctx context.Context, remote *net.UDPAddr) (*net.UDPConn, net.IP, error) {
		control := networkManager.ProtectFunc()
		if control == nil && networkManager.AutoDetectInterface() {
			control = networkManager.AutoDetectInterfaceFunc(nil)
		}
		probe, err := (&net.Dialer{Control: control}).DialContext(ctx, "udp4", remote.String())
		if err != nil {
			return nil, nil, err
		}
		local := probe.LocalAddr().(*net.UDPAddr).IP
		_ = probe.Close()
		listener := net.ListenConfig{}
		if control != nil {
			listener.Control = func(network, _ string, conn syscall.RawConn) error {
				return control(network, remote.String(), conn)
			}
		}
		conn, err := listener.ListenPacket(ctx, "udp4", net.JoinHostPort(local.String(), "0"))
		if err != nil {
			return nil, nil, err
		}
		return conn.(*net.UDPConn), local, nil
	}
	var newStarter func(string) govpn.Starter
	if protocol == "l2tp" {
		if options.PSK == "" || options.Username == "" || options.Password == "" {
			return nil, errors.New("L2TP/IPsec requires a pre-shared key, username and password")
		}
		newStarter = func(server string) govpn.Starter {
			return l2tp.NewClient(l2tp.Config{Server: server, IKEPort: int(options.ServerPort),
				PSK: options.PSK, Username: options.Username, Password: options.Password, OpenUnderlay: openUnderlay})
		}
	} else {
		if (options.PSK == "" && (options.Username == "" || options.Password == "")) ||
			(options.PSK != "" && (options.Username != "" || options.Password != "")) {
			return nil, errors.New("IKEv2 requires either a pre-shared key or EAP username and password")
		}
		if options.RemoteID == "" {
			options.RemoteID = options.Server
		}
		if options.LocalID == "" {
			options.LocalID = options.Username
		}
		if options.LocalID == "" {
			return nil, errors.New("IKEv2 with a pre-shared key requires a local identity")
		}
		newStarter = func(server string) govpn.Starter {
			return ikev2.NewClient(ikev2.Config{Server: server, IKEPort: int(options.ServerPort),
				PSK: options.PSK, Username: options.Username, Password: options.Password,
				LocalID: options.LocalID, RemoteID: options.RemoteID, CA: []byte(options.CA), OpenUnderlay: openUnderlay})
		}
	}
	ctx, cancel := context.WithCancel(ctx)
	return &ipsecOutbound{Adapter: outbound.NewAdapter(protocol, tag, []string{N.NetworkTCP, N.NetworkUDP}, nil),
		ctx: ctx, cancel: cancel, start: func(ctx context.Context) (*govpn.Session, error) {
			server := options.Server
			if net.ParseIP(server) == nil {
				query, err := dialer.NewDNSQueryOptions(boxContext, options.DomainResolver, true)
				if err != nil {
					return nil, err
				}
				query.Strategy = C.DomainStrategyIPv4Only
				addrs, err := router.Lookup(ctx, server, query)
				if err != nil {
					return nil, err
				}
				if len(addrs) == 0 {
					return nil, errors.New("IPsec server has no IPv4 address")
				}
				server = addrs[0].String()
			}
			return newStarter(server).Start(ctx)
		}}, nil
}

func (o *ipsecOutbound) getSession(ctx context.Context) (*govpn.Session, error) {
	o.mu.Lock()
	defer o.mu.Unlock()
	if err := o.ctx.Err(); err != nil {
		return nil, err
	}
	if o.session != nil {
		probe, cancel := context.WithCancel(ctx)
		cancel()
		if errors.Is(o.session.Wait(probe), context.Canceled) {
			return o.session, nil
		}
		_ = o.session.Close()
		o.session = nil
	}
	dialCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	stop := context.AfterFunc(o.ctx, cancel)
	defer stop()
	session, err := o.start(dialCtx)
	if err != nil {
		return nil, err
	}
	o.session = session
	return session, nil
}

func (o *ipsecOutbound) Close() error {
	o.cancel()
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.session == nil {
		return nil
	}
	return o.session.Close()
}

func (o *ipsecOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	session, err := o.getSession(ctx)
	if err != nil {
		return nil, err
	}
	if destination.IsFqdn() {
		router := service.FromContext[adapter.DNSRouter](o.ctx)
		addrs, err := router.Lookup(ctx, destination.Fqdn, adapter.DNSQueryOptions{Strategy: C.DomainStrategyIPv4Only})
		if err != nil || len(addrs) == 0 {
			if err == nil {
				err = errors.New("IPsec destination has no IPv4 address")
			}
			return nil, err
		}
		destination = M.SocksaddrFrom(addrs[0], destination.Port)
	}
	return session.DialContext(ctx, network, destination.String())
}

func (o *ipsecOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	conn, err := o.DialContext(ctx, N.NetworkUDP, destination)
	if err != nil {
		return nil, err
	}
	return bufio.NewUnbindPacketConn(conn), nil
}
