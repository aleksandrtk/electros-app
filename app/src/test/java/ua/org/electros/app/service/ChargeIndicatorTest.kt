package ua.org.electros.app.service

import org.junit.Assert.assertEquals
import org.junit.Test
import ua.org.electros.app.R
import ua.org.electros.app.data.local.entity.SessionStatus

class ChargeIndicatorTest {

    @Test
    fun `outage stays red on routine updates`() {
        assertEquals(ChargeIndicator.OUTAGE, ChargeIndicator.forOngoing(false, SessionStatus.OUTAGE_DETECTED))
    }

    @Test
    fun `charging wins over any status`() {
        assertEquals(ChargeIndicator.CHARGING, ChargeIndicator.forOngoing(true, SessionStatus.OUTAGE_DETECTED))
    }

    @Test
    fun `no energy flowing without outage is idle`() {
        SessionStatus.entries.filter { it != SessionStatus.OUTAGE_DETECTED }.forEach {
            assertEquals(ChargeIndicator.IDLE, ChargeIndicator.forOngoing(false, it))
        }
    }

    @Test
    fun `outage uses the same bolt as charging`() {
        assertEquals(ChargeIndicator.CHARGING.icon, ChargeIndicator.OUTAGE.icon)
        assertEquals(R.drawable.ic_nav_bolt, ChargeIndicator.OUTAGE.icon)
    }
}
