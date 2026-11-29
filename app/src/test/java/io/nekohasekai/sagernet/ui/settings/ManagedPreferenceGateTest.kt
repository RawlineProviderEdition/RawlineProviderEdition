package app.rawline.mobile.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ManagedPreferenceGateTest {

    @Test
    fun startsFailClosedInPendingState() {
        val gate = ManagedPreferenceGate()
        assertEquals(ManagedLockState.PENDING, gate.state)
        assertTrue(gate.isLocked)
        assertFalse(gate.isConfirmedManaged)
        assertFalse(gate.isConfirmedUnmanaged)
    }

    @Test
    fun unlocksOnlyWhenConfirmedUnmanagedAndReLocksOnPendingOrManaged() {
        val gate = ManagedPreferenceGate()

        gate.markManaged()
        assertEquals(ManagedLockState.MANAGED, gate.state)
        assertTrue(gate.isLocked)
        assertTrue(gate.isConfirmedManaged)
        assertFalse(gate.isConfirmedUnmanaged)

        gate.markUnmanaged()
        assertEquals(ManagedLockState.UNMANAGED, gate.state)
        assertFalse(gate.isLocked)
        assertFalse(gate.isConfirmedManaged)
        assertTrue(gate.isConfirmedUnmanaged)

        // Resuming a settings screen transitions back to PENDING (fail-closed) until re-checked.
        gate.markPending()
        assertEquals(ManagedLockState.PENDING, gate.state)
        assertTrue(gate.isLocked)
        assertFalse(gate.isConfirmedManaged)
        assertFalse(gate.isConfirmedUnmanaged)
    }
}
