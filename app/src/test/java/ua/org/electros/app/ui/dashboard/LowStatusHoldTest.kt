package ua.org.electros.app.ui.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LowStatusHoldTest {
    private val hold = LowStatusHold(holdMs = 20_000L)

    @Test fun `sag stays shown for the hold after voltage recovers`() {
        assertEquals(AutoCurrentStatus.Low(187), hold.apply(AutoCurrentStatus.Low(187), 0L))
        assertEquals(AutoCurrentStatus.Low(187), hold.apply(AutoCurrentStatus.Ok, 10_000L))
        assertEquals(AutoCurrentStatus.Low(187), hold.apply(AutoCurrentStatus.Waiting(193), 19_999L))
    }

    @Test fun `ok shows once the hold runs out`() {
        hold.apply(AutoCurrentStatus.Low(187), 0L)
        assertEquals(AutoCurrentStatus.Ok, hold.apply(AutoCurrentStatus.Ok, 20_000L))
        assertNull(hold.heldUntil())
    }

    @Test fun `a new low reading restarts the hold with its voltage`() {
        hold.apply(AutoCurrentStatus.Low(187), 0L)
        hold.apply(AutoCurrentStatus.Low(185), 15_000L)
        assertEquals(AutoCurrentStatus.Low(185), hold.apply(AutoCurrentStatus.Ok, 30_000L))
        assertEquals(35_000L, hold.heldUntil())
    }

    @Test fun `off and no data are shown at once and end the hold`() {
        hold.apply(AutoCurrentStatus.Low(187), 0L)
        assertEquals(AutoCurrentStatus.Off, hold.apply(AutoCurrentStatus.Off, 1_000L))
        assertEquals(AutoCurrentStatus.Ok, hold.apply(AutoCurrentStatus.Ok, 2_000L))
        hold.apply(AutoCurrentStatus.Low(187), 3_000L)
        assertEquals(AutoCurrentStatus.NoData, hold.apply(AutoCurrentStatus.NoData, 4_000L))
    }

    @Test fun `nothing is held without a sag`() {
        assertEquals(AutoCurrentStatus.Ok, hold.apply(AutoCurrentStatus.Ok, 0L))
        assertNull(hold.heldUntil())
    }
}
