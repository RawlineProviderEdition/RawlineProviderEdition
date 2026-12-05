package obfs

import (
	"context"
	"io"
	"net"
	"syscall"
	"testing"
	"time"

	"github.com/bclswl0827/govpn"
	"github.com/bclswl0827/govpn/protocols/ikev2"
	"github.com/bclswl0827/govpn/protocols/l2tp"
	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/control"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
)

type testIPsecNetwork struct {
	adapter.NetworkManager
	protected int
}

func (n *testIPsecNetwork) ProtectFunc() control.Func {
	return func(_, _ string, _ syscall.RawConn) error {
		n.protected++
		return nil
	}
}

func TestIPsecOutboundRoundTrip(t *testing.T) {
	for _, protocol := range []string{"l2tp", "ikev2"} {
		t.Run(protocol, func(t *testing.T) {
			underlay, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
			if err != nil {
				t.Fatal(err)
			}
			port := underlay.LocalAddr().(*net.UDPAddr).Port
			_ = underlay.Close()
			options := ipsecOptions{ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: uint16(port)}, PSK: "test-key"}
			var server govpn.Starter
			if protocol == "l2tp" {
				options.Username, options.Password = "alice", "test-password"
				server, err = l2tp.NewServer(l2tp.ServerConfig{
					ListenIP: options.Server, IKEPort: port, PSK: options.PSK,
					Users: map[string]string{options.Username: options.Password}, Pool: "10.60.0.0/24",
				})
			} else {
				options.LocalID, options.RemoteID = "alice", "vpn.example"
				server, err = ikev2.NewServer(ikev2.ServerConfig{
					ListenIP: options.Server, IKEPort: port, Identity: options.RemoteID,
					Users: map[string]string{options.LocalID: options.PSK}, Pool: "10.60.0.0/24",
				})
			}
			if err != nil {
				t.Fatal(err)
			}
			network := &testIPsecNetwork{}
			ctx, cancel := context.WithTimeout(service.ContextWith[adapter.NetworkManager](context.Background(), network), 10*time.Second)
			defer cancel()
			session, err := server.Start(ctx)
			if err != nil {
				t.Fatal(err)
			}
			defer session.Close()
			listener, err := session.Listen("tcp4", "10.60.0.1:8080")
			if err != nil {
				t.Fatal(err)
			}
			defer listener.Close()
			go func() {
				conn, err := listener.Accept()
				if err == nil {
					defer conn.Close()
					_, _ = conn.Write([]byte("ok"))
				}
			}()
			out, err := newIPsec(ctx, protocol, "test", options)
			if err != nil {
				t.Fatal(err)
			}
			defer out.Close()
			conn, err := out.DialContext(ctx, "tcp", M.ParseSocksaddr("10.60.0.1:8080"))
			if err != nil {
				t.Fatal(err)
			}
			defer conn.Close()
			deadline, _ := ctx.Deadline()
			_ = conn.SetReadDeadline(deadline)
			reply := make([]byte, 2)
			if _, err := io.ReadFull(conn, reply); err != nil || string(reply) != "ok" {
				t.Fatalf("reply = %q, err = %v", reply, err)
			}
			if network.protected != 2 {
				t.Fatalf("protected %d IKE sockets, want 2", network.protected)
			}
		})
	}
}
