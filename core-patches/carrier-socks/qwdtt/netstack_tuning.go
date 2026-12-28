package main

import (
	"reflect"
	"time"
	"unsafe"

	"golang.zx2c4.com/wireguard/tun/netstack"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
)

// stackOf: netstack keeps its stack unexported; nil after a layout change.
func stackOf(network *netstack.Net) *stack.Stack {
	field := reflect.ValueOf(network).Elem().FieldByName("stack")
	if !field.IsValid() || field.Kind() != reflect.Pointer || field.Type() != reflect.TypeOf((*stack.Stack)(nil)) {
		return nil
	}
	return (*stack.Stack)(unsafe.Pointer(field.Pointer()))
}

// tuneNetstack keeps adaptive receive windows and larger TCP buffers for the relay path.
// Keep the stack's default congestion control: forcing CUBIC stalls sustained uploads
// in the gVisor version used by this netstack.
// A layout change of netstack only skips the tuning.
func tuneNetstack(network *netstack.Net) {
	s := stackOf(network)
	if s == nil {
		return
	}
	moderate := tcpip.TCPModerateReceiveBufferOption(true)
	receive := tcpip.TCPReceiveBufferSizeRangeOption{Min: 4 << 10, Default: 1 << 20, Max: 8 << 20}
	// Not more: netstack's own queue holds 1024 packets and a relay some dozens, and what overflows them is lost.
	// With 8 MB one upload over many relays stood still.
	send := tcpip.TCPSendBufferSizeRangeOption{Min: 4 << 10, Default: 1 << 20, Max: 2 << 20}
	// Relays answer unevenly, and reorder.go keeps a young gap back for a while: with netstack's 200 ms one upload was
	// taken for lost some twenty times in 8 s and stood still.
	patience := tcpip.TCPMinRTOOption(600 * time.Millisecond)
	for _, option := range []tcpip.SettableTransportProtocolOption{&moderate, &receive, &send, &patience} {
		_ = s.SetTransportProtocolOption(tcp.ProtocolNumber, option)
	}
}
