package client

import (
	"testing"

	Enums "cottendns-go/internal/enums"
	"cottendns-go/internal/mlq"
	VpnProto "cottendns-go/internal/vpnproto"
)

func TestPingLeavesResetToTheOrphanQueue(t *testing.T) {
	control := &Stream_client{txQueue: mlq.New[*clientStreamTXPacket](8)}
	control.txQueue.Push(0, 1, &clientStreamTXPacket{PacketType: Enums.PACKET_PING})
	c := &Client{orphanQueue: mlq.New[VpnProto.Packet](8)}
	c.orphanQueue.Push(0, 2, VpnProto.Packet{PacketType: Enums.PACKET_STREAM_RST, StreamID: 7})
	cursor := int32(0) // stream 0 is looked at first, the resets after it
	selected, item, stream, id := c.selectNextDispatchStream([]dispatchEntry{{id: -1}, {stream: control}}, &cursor)
	if id != -1 || stream != 7 || item == nil || item.PacketType != Enums.PACKET_STREAM_RST {
		t.Fatalf("picked id %d, stream %d, packet %+v", id, stream, item)
	}
	if selected != nil {
		t.Fatal("the sender would take stream 0's ping for the reset of stream 7")
	}
}
