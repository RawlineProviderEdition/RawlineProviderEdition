"""MasterDnsVPN fixes not upstream yet; run inside its checkout, stops when the source has changed.

A retransmitted packet was marked as queued after it had been put in the queue. When the sender took it out in
between, the mark hid that it was sent and it was never retransmitted again: a lost last piece hung the stream."""
import sys
from pathlib import Path


def replace(path, old, new):
    file = Path(path)
    text = file.read_bytes().decode()
    newline = '\r\n' if '\r\n' in text else '\n'
    text = text.replace('\r\n', '\n')
    assert text.count(old) == 1, f'{path}: the patched code has changed'
    file.write_bytes(text.replace(old, new).replace('\n', newline).encode())


replace('internal/arq/arq.go', '''		ok := a.enqueuer.PushTXPacket(
			priority,
			packetType,
			j.sn, 0, 0, j.compressionType, 0, j.data,
		)
		if !ok {
			a.noteDrainQueueFailure(now)
			continue
		}

		a.mu.Lock()
		info, exists := a.sndBuf[j.sn]
		if exists {
			dataFloor := a.currentDataBaseRTO()
			info.LastSentAt = now
			info.Dispatched = false
			info.Retries++
			info.SampleEligible = false
			grownRTO := time.Duration(float64(info.CurrentRTO) * dataRetransmitRTOGrowthFactor)
			maxRTO := a.maxRTO
			if draining && maxRTO > drainRTOCap {
				maxRTO = drainRTOCap
			}
			info.CurrentRTO = clampDuration(grownRTO, dataFloor, maxRTO)
		}
		a.mu.Unlock()
''', '''		// Mark the packet as queued before it is: the sender may take it out at once, and a mark set
		// afterwards would hide that it was sent, so it would never be retransmitted again.
		a.mu.Lock()
		info, exists := a.sndBuf[j.sn]
		if !exists { // acknowledged meanwhile
			a.mu.Unlock()
			continue
		}
		before := *info
		info.LastSentAt = now
		info.Dispatched = false
		info.Retries++
		info.SampleEligible = false
		grownRTO := time.Duration(float64(info.CurrentRTO) * dataRetransmitRTOGrowthFactor)
		maxRTO := a.maxRTO
		if draining && maxRTO > drainRTOCap {
			maxRTO = drainRTOCap
		}
		info.CurrentRTO = clampDuration(grownRTO, a.currentDataBaseRTO(), maxRTO)
		a.mu.Unlock()

		ok := a.enqueuer.PushTXPacket(
			priority,
			packetType,
			j.sn, 0, 0, j.compressionType, 0, j.data,
		)
		if !ok {
			a.mu.Lock()
			if !info.Dispatched {
				info.Dispatched = true
				info.LastSentAt = before.LastSentAt
			}
			info.Retries = before.Retries
			info.SampleEligible = before.SampleEligible
			info.CurrentRTO = before.CurrentRTO
			a.mu.Unlock()
			a.noteDrainQueueFailure(now)
		}
''')
# A waiting reset went out as a ping under another stream's number when a ping of stream 0 was looked at first.
replace('internal/client/dispatcher.go', '''				selectedID = -1
				peekedOK = true
''', '''				selectedID = -1
				selected = nil
				peekedOK = true
''')
Path('internal/arq/retransmit_race_test.go').write_bytes(
    (Path(sys.argv[0]).resolve().parent / 'retransmit_race_test.go').read_bytes().replace(b'\r\n', b'\n'))
