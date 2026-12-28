package com.presentplus.app.core.common

import org.junit.Assert.assertEquals
import org.junit.Test

class FormattersTest {

    @Test
    fun formatDurationMillis_formatsHoursAndMinutes() {
        assertEquals("1h 30m", Formatters.formatDurationMillis(5_400_000L))
        assertEquals("45m", Formatters.formatDurationMillis(2_700_000L))
        assertEquals("15s", Formatters.formatDurationMillis(15_000L))
    }

    @Test
    fun formatTimerSeconds_formatsMmSsAndHhMmSs() {
        assertEquals("25:00", Formatters.formatTimerSeconds(1500L))
        assertEquals("01:05", Formatters.formatTimerSeconds(65L))
        assertEquals("01:00:00", Formatters.formatTimerSeconds(3600L))
    }

    @Test
    fun formatBytes_formatsReadableUnits() {
        assertEquals("0 B", Formatters.formatBytes(0L))
        assertEquals("1.0 KB", Formatters.formatBytes(1024L))
        assertEquals("1.0 MB", Formatters.formatBytes(1024L * 1024L))
    }
}
