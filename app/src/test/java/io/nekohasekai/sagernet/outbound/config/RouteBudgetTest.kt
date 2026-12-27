package app.rawline.mobile.outbound.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RouteBudgetTest {
    private fun prefix(text: String) = requireNotNull(Cidrs.parse(text))

    @Test fun countsTheRoutesOfTheRealSubtraction() {
        val random = Random(7)
        val budget = Cidrs.RouteBudget(Int.MAX_VALUE)
        var routes = listOf("0.0.0.0/0")
        // Longest last would hide a covered prefix, so the wide ones come first.
        val holes = List(150) { "${random.nextInt(1, 224)}.${random.nextInt(256)}.${random.nextInt(256)}.0/${random.nextInt(12, 25)}" }
            .sortedBy { it.substringAfter('/').toInt() }
        for (hole in holes) {
            routes = Cidrs.subtract(routes, hole)
            assertTrue(budget.add(prefix(hole)))
            assertEquals(hole, routes.size, budget.routes)
        }
    }

    @Test fun refusesWhatDoesNotFitAndKeepsTheRest() {
        val budget = Cidrs.RouteBudget(40)
        assertTrue(budget.add(prefix("1.1.1.1/32")))
        assertEquals(32, budget.routes)
        assertFalse(budget.add(prefix("200.1.1.1/32")))
        assertEquals(32, budget.routes)
        assertTrue(budget.add(prefix("1.1.1.1/32")))
        assertTrue(budget.add(prefix("1.1.1.0/32")))
        assertEquals(31, budget.routes)
        assertFalse(budget.add(prefix("2001:db8::1/128")))
    }
}
