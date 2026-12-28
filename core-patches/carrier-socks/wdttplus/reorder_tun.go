package main

import (
	"sync"

	"golang.zx2c4.com/wireguard/tun"
)

// reorderTUN does the same for a userspace WireGuard whose packets came over many relays.
type reorderTUN struct {
	tun.Device
	reorder *tcpReorder
	once    sync.Once
	err     error
}

func newReorderTUN(device tun.Device) tun.Device {
	return &reorderTUN{Device: device, reorder: newTCPReorder(func(p []byte) error {
		_, err := device.Write([][]byte{p}, 0)
		return err
	})}
}

func (t *reorderTUN) Write(packets [][]byte, offset int) (int, error) {
	for i, packet := range packets {
		if err := t.reorder.write(packet[offset:]); err != nil {
			return i, err
		}
	}
	return len(packets), nil
}

func (t *reorderTUN) Close() error {
	t.once.Do(func() {
		t.err = t.Device.Close() // first: it frees a delivery that waits for the reader and holds the lock
		t.reorder.close()
	})
	return t.err
}
