package main

import (
	"encoding/binary"
	"sync"
	"time"
)

// Packets of one TCP connection come over many relays, each with a delay of its own, and so out of order. The stack
// behind this bridge takes that for loss: as a receiver it cannot tell the sender that nothing was lost (no DSACK), as
// a sender it cuts its window. tcpReorder puts the segments back in order and keeps the "something is missing" of
// the other side to itself, for reorderHold and reorderAckHold at most, counted from when the gap first showed; what is still missing then is lost indeed.

var (
	reorderHold = 80 * time.Millisecond
	// reorderHold is only the start: the wait follows the delays seen, between these.
	reorderHoldLeast = 30 * time.Millisecond
	reorderHoldMost  = 300 * time.Millisecond
	// The gaps of the other side are kept for less: our sender stands still meanwhile.
	reorderAckHold = 80 * time.Millisecond
	// A gap that stayed open is a loss, and so are its neighbours: they are not waited for one by one.
	reorderLossRun = true
)

const (
	reorderFlowPackets = 1024
	reorderAllPackets  = 4096
	reorderFlowIdle    = time.Minute
)

type tcpFlowKey [12]byte

type heldSegment struct {
	seq, end uint32
	at       time.Time
	packet   []byte
}

type tcpFlow struct {
	seen     time.Time
	next     uint32 // the first sequence number not passed on yet
	held     []heldSegment
	deadline time.Time // when to stop waiting for next
	// What was given up last, to learn from it when it comes after all.
	lostFrom, lostTo uint32
	lostAt           time.Time

	acked       uint32 // the highest acknowledgement passed on
	ackKnown    bool   // a connection that starts with a bare SYN has none yet
	gapSince    time.Time
	gap         uint32 // the acknowledgement at which the other side misses something
	lossEnd     uint32 // up to here the gaps are losses, and the sender needs the whole list to mend them at once
	losing      bool
	latestAck   []byte
	ackDeadline time.Time
	timer       *time.Timer
}

type tcpReorder struct {
	mu      sync.Mutex
	deliver func([]byte) error
	flows   map[tcpFlowKey]*tcpFlow
	held    int
	swept   time.Time
	late    time.Duration // how long gaps lately took to close, falling slowly
	closed  bool
}

func newTCPReorder(deliver func([]byte) error) *tcpReorder {
	return &tcpReorder{deliver: deliver, flows: map[tcpFlowKey]*tcpFlow{}}
}

// wait is how long a gap may stay open: half as much again as late packets need.
func (r *tcpReorder) wait() time.Duration {
	if r.late == 0 {
		return reorderHold
	}
	return min(max(r.late+r.late/2, reorderHoldLeast), reorderHoldMost)
}

func (r *tcpReorder) closedAfter(took time.Duration) {
	if took < 0 || took > reorderHoldMost {
		return // sent again, not late
	}
	r.late = max(took, r.late-r.late/64, time.Millisecond)
}

// heldSince is when the first segment behind the gap came.
func (f *tcpFlow) heldSince() time.Time {
	since := f.held[0].at
	for _, segment := range f.held[1:] {
		if segment.at.Before(since) {
			since = segment.at
		}
	}
	return since
}

func seqBefore(a, b uint32) bool { return int32(a-b) < 0 }

// write passes packet on now, later or, for an acknowledgement a newer one replaces, never. It keeps no reference to it.
func (r *tcpReorder) write(packet []byte) error {
	header, ok := tcpHeaderOf(packet)
	if !ok {
		return r.deliver(packet)
	}
	tcp := packet[header:]
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed {
		return nil
	}
	now := time.Now()
	r.sweep(now)
	var key tcpFlowKey
	copy(key[:8], packet[12:20])
	copy(key[8:], tcp[:4])
	seq, flags := binary.BigEndian.Uint32(tcp[4:]), tcp[13]
	const fin, syn, rst, ack = 1, 2, 4, 16
	payload := len(tcp) - int(tcp[12]>>4)*4
	end := seq + uint32(payload)
	if flags&fin != 0 {
		end++
	}
	flow := r.flows[key]
	if flags&(syn|rst) != 0 || flow == nil {
		if flow != nil {
			r.release(flow, true)
			r.drop(key, flow)
		}
		if flags&rst == 0 {
			if flags&syn != 0 {
				end++
			}
			flow = &tcpFlow{seen: now, next: end}
			if flags&ack != 0 {
				flow.acked, flow.ackKnown = binary.BigEndian.Uint32(tcp[8:]), true
			}
			r.flows[key] = flow
		}
		return r.deliver(packet)
	}
	flow.seen = now
	if flags&ack != 0 && !r.acknowledge(key, flow, packet, tcp, payload == 0 && flags&fin == 0, now) {
		return nil
	}
	if end == seq || !seqBefore(flow.next, seq) {
		advanced := seqBefore(flow.next, end)
		if advanced {
			if len(flow.held) > 0 && !seqBefore(end, flow.held[0].seq) {
				r.closedAfter(now.Sub(flow.heldSince()))
			}
			flow.next = end
		} else if end != seq && !flow.lostAt.IsZero() && !seqBefore(seq, flow.lostFrom) && !seqBefore(flow.lostTo, end) {
			r.closedAfter(now.Sub(flow.lostAt))
		}
		err := r.deliver(packet)
		r.release(flow, false)
		if len(flow.held) == 0 {
			flow.deadline = time.Time{}
		} else if advanced {
			flow.deadline = flow.heldSince().Add(r.wait()) // another gap
		}
		r.arm(key, flow, now)
		return err
	}
	at := len(flow.held)
	for at > 0 && seqBefore(seq, flow.held[at-1].seq) {
		at--
	}
	flow.held = append(flow.held, heldSegment{})
	copy(flow.held[at+1:], flow.held[at:])
	flow.held[at] = heldSegment{seq, end, now, append([]byte(nil), packet...)}
	r.held++
	if flow.deadline.IsZero() {
		flow.deadline = now.Add(r.wait())
	}
	if len(flow.held) >= reorderFlowPackets || r.held >= reorderAllPackets {
		r.release(flow, true)
	}
	r.arm(key, flow, now)
	return nil
}

// acknowledge reports whether the packet goes on. The other side's list of what it has (SACK) names a gap; it is taken
// out while the gap is young, and an acknowledgement that says nothing else waits for a better one.
func (r *tcpReorder) acknowledge(key tcpFlowKey, flow *tcpFlow, packet, tcp []byte, pure bool, now time.Time) bool {
	number := binary.BigEndian.Uint32(tcp[8:])
	sack := sackOption(tcp)
	news := !flow.ackKnown || seqBefore(flow.acked, number)
	if news {
		flow.acked, flow.ackKnown = number, true
		flow.latestAck = nil
		flow.ackDeadline = time.Time{}
	} else if number != flow.acked {
		return !pure // an old one that came late
	}
	if sack == nil {
		flow.gapSince = time.Time{}
		return true
	}
	if reorderLossRun && flow.losing && seqBefore(number, flow.lossEnd) {
		return true
	}
	flow.losing = false
	// Every new place it stops at is waited for anew.
	if flow.gapSince.IsZero() || flow.gap != number {
		flow.gap, flow.gapSince = number, now
	}
	if now.Sub(flow.gapSince) >= reorderAckHold {
		flow.lose(number, sack)
		return true
	}
	if pure {
		flow.latestAck = append(flow.latestAck[:0], packet...)
		flow.ackDeadline = flow.gapSince.Add(reorderAckHold)
		r.arm(key, flow, now)
		if !news {
			return false
		}
	}
	// The number itself is news and goes on without the list.
	removeSACK(packet, tcp, sack)
	return true
}

// lose notes that a gap stayed open: waiting anew at each of its holes would take the whole wait per lost packet.
func (f *tcpFlow) lose(number uint32, sack []byte) {
	f.losing, f.lossEnd = true, number
	for blocks := sack[2:]; len(blocks) >= 8; blocks = blocks[8:] {
		if end := binary.BigEndian.Uint32(blocks[4:]); seqBefore(f.lossEnd, end) {
			f.lossEnd = end
		}
	}
}

// release passes on what is in order now, or all that is held.
func (r *tcpReorder) release(flow *tcpFlow, all bool) {
	n := 0
	for _, segment := range flow.held {
		if !all && seqBefore(flow.next, segment.seq) {
			break
		}
		if seqBefore(flow.next, segment.end) {
			flow.next = segment.end
		}
		_ = r.deliver(segment.packet)
		n++
	}
	if n == 0 {
		return
	}
	r.held -= n
	rest := copy(flow.held, flow.held[n:])
	clear(flow.held[rest:])
	flow.held = flow.held[:rest]
	if rest == 0 {
		flow.held = nil
		flow.deadline = time.Time{}
	}
}

func (r *tcpReorder) arm(key tcpFlowKey, flow *tcpFlow, now time.Time) {
	next := flow.deadline
	if next.IsZero() || !flow.ackDeadline.IsZero() && flow.ackDeadline.Before(next) {
		next = flow.ackDeadline
	}
	if next.IsZero() {
		if flow.timer != nil {
			flow.timer.Stop()
		}
		return
	}
	if flow.timer == nil {
		flow.timer = time.AfterFunc(next.Sub(now), func() { r.expire(key, flow) })
	} else {
		flow.timer.Reset(next.Sub(now))
	}
}

func (r *tcpReorder) expire(key tcpFlowKey, flow *tcpFlow) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed || r.flows[key] != flow {
		return
	}
	now := time.Now()
	if !flow.deadline.IsZero() && !now.Before(flow.deadline) {
		// The first gap is given up; a later one gets its own time.
		for len(flow.held) > 0 {
			since := flow.heldSince()
			if flow.deadline = since.Add(r.wait()); now.Before(flow.deadline) {
				break
			}
			flow.lostFrom, flow.lostTo, flow.lostAt = flow.next, flow.held[0].seq, since
			flow.next = flow.held[0].seq
			r.release(flow, false)
		}
	}
	if !flow.ackDeadline.IsZero() && !now.Before(flow.ackDeadline) {
		flow.ackDeadline = time.Time{}
		if flow.latestAck != nil {
			if header, ok := tcpHeaderOf(flow.latestAck); ok {
				if sack := sackOption(flow.latestAck[header:]); sack != nil {
					flow.lose(flow.acked, sack)
				}
			}
			_ = r.deliver(flow.latestAck)
			flow.latestAck = nil
		}
	}
	r.arm(key, flow, now)
}

func (r *tcpReorder) drop(key tcpFlowKey, flow *tcpFlow) {
	if flow.timer != nil {
		flow.timer.Stop()
	}
	r.held -= len(flow.held)
	delete(r.flows, key)
}

func (r *tcpReorder) sweep(now time.Time) {
	if now.Sub(r.swept) < reorderFlowIdle/4 {
		return
	}
	r.swept = now
	for key, flow := range r.flows {
		if now.Sub(flow.seen) > reorderFlowIdle {
			r.drop(key, flow)
		}
	}
}

func (r *tcpReorder) close() {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.closed = true
	for key, flow := range r.flows {
		r.drop(key, flow)
	}
}

// tcpHeaderOf finds the TCP header of a whole IPv4 packet.
func tcpHeaderOf(packet []byte) (int, bool) {
	if len(packet) < 40 || packet[0]>>4 != 4 || packet[9] != 6 || binary.BigEndian.Uint16(packet[6:])&0x3fff != 0 {
		return 0, false
	}
	header := int(packet[0]&15) * 4
	if header < 20 || int(binary.BigEndian.Uint16(packet[2:])) != len(packet) || len(packet) < header+20 {
		return 0, false
	}
	options := int(packet[header+12]>>4) * 4
	return header, options >= 20 && len(packet) >= header+options
}

func sackOption(tcp []byte) []byte {
	options := tcp[20 : int(tcp[12]>>4)*4]
	for len(options) > 1 && options[0] != 0 {
		if options[0] == 1 {
			options = options[1:]
			continue
		}
		size := int(options[1])
		if size < 2 || size > len(options) {
			return nil
		}
		if options[0] == 5 {
			return options[:size]
		}
		options = options[size:]
	}
	return nil
}

func removeSACK(packet, tcp, option []byte) {
	for i := range option {
		option[i] = 1
	}
	tcp[16], tcp[17] = 0, 0
	sum := uint32(6) + uint32(len(tcp))
	for i := 12; i < 20; i += 2 {
		sum += uint32(binary.BigEndian.Uint16(packet[i:]))
	}
	for i := 0; i+1 < len(tcp); i += 2 {
		sum += uint32(binary.BigEndian.Uint16(tcp[i:]))
	}
	if len(tcp)%2 == 1 {
		sum += uint32(tcp[len(tcp)-1]) << 8
	}
	for sum > 0xffff {
		sum = sum>>16 + sum&0xffff
	}
	binary.BigEndian.PutUint16(tcp[16:], ^uint16(sum))
}
