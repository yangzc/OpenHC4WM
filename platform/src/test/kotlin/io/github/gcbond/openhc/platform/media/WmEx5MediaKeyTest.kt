package io.github.gcbond.openhc.platform.media

import io.github.gcbond.openhc.core.hisight.HiSightInput.Key.Action.DOWN
import io.github.gcbond.openhc.core.hisight.HiSightInput.Key.Action.UP
import io.github.gcbond.openhc.platform.media.MediaKeyForwarder.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WmEx5MediaKeyTest {
    private var now = 1_000L
    private val keys = MediaKeyForwarder { now }.apply { ready = true }

    private fun event(source: Source, time: Long, down: Boolean = false, code: Int = 87,
                      start: Long = 42, repeat: Int = 0) =
        keys.onKey(code, down, repeat, time, start, deviceId = 7, scanCode = 5, source = source)

    @Test fun releasesGenerateOneCompletePressForEachSupportedKey() {
        for (code in listOf(88, 87, 85, 126, 127)) {
            val result = event(Source.WM_FACTORY, 55, code = code)
            assertEquals(listOf(DOWN to code, UP to code), result.keys.map { it.action to it.keyCode })
            assertTrue(event(Source.SESSION, 55, code = code).keys.isEmpty())
        }
        assertFalse(event(Source.WM_FACTORY, 56, code = 86).handled)
        assertFalse(event(Source.WM_FACTORY, 56, down = true).handled)
    }

    @Test fun factoryAndWindowDeliverOnePressInAnyOrder() {
        for (order in listOf("DFU", "DUF", "FDU", "UFD", "FUD")) {
            val sent = order.flatMap { action ->
                when (action) {
                    'D' -> event(Source.WINDOW, 42, down = true)
                    'U' -> event(Source.SESSION, 55)
                    else -> event(Source.WM_FACTORY, 55)
                }.keys
            }
            assertEquals(listOf(DOWN, UP), sent.map { it.action }, order)
            keys.ready = false
            keys.ready = true
        }
    }

    @Test fun rapidPressesWithReusedDownTimeAndDistinctTimesAllWork() {
        repeat(12) {
            assertEquals(2, event(Source.WM_FACTORY, 55L + it).keys.size)
            assertTrue(event(Source.WM_FACTORY, 55L + it).keys.isEmpty())
        }
    }

    @Test fun zeroTimestampsExpireFromFirstArrival() {
        assertEquals(2, event(Source.WM_FACTORY, 0, start = 0).keys.size)
        now += 190
        assertTrue(event(Source.WM_FACTORY, 0, start = 0).keys.isEmpty())
        now += 10
        assertEquals(2, event(Source.WM_FACTORY, 0, start = 0).keys.size)
    }

    @Test fun aLongHoldFromTwoSourcesSendsOneDownAndOneUp() {
        assertEquals(listOf(DOWN), event(Source.WINDOW, 42, down = true).keys.map { it.action })
        now += 1_000
        assertTrue(event(Source.SESSION, 42, down = true).keys.isEmpty())
        assertTrue(event(Source.WINDOW, 950, down = true, repeat = 2).keys.isEmpty())
        assertEquals(listOf(UP), event(Source.WM_FACTORY, 990).keys.map { it.action })
        assertTrue(event(Source.SESSION, 990).keys.isEmpty())
    }

    @Test fun disconnectedFactoryEventsDoNotReachTheNextSession() {
        keys.ready = false
        assertFalse(event(Source.WM_FACTORY, 55).handled)
        keys.ready = true
        assertEquals(2, event(Source.WM_FACTORY, 55).keys.size)
    }
}
