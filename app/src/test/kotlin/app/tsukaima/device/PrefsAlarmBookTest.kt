package app.tsukaima.device

import android.app.Application
import android.content.Context
import app.tsukaima.domain.device.PhoneAlarm
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * [PrefsAlarmBook] keeps Hermes' alarms and timers in the app's preferences: after a ring a weekly alarm moves to its
 * next day and a one-shot one is gone, and after a restart of the phone the past one-shot alarms are dropped. Fire
 * times come from `Instant.now()`, so they are checked against the clock, not fixed instants.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PrefsAlarmBookTest {
    private val ctx: Application = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("device_alarms", Context.MODE_PRIVATE)

    @Before
    fun clear() {
        prefs.edit().clear().commit()
    }

    private fun oneShot(id: String, fireAt: Instant) = PhoneAlarm(id = id, kind = "timer", label = "Tea", fireAt = fireAt)

    @Test
    fun `an added alarm is listed as it was given`() = runTest {
        val book = PrefsAlarmBook(ctx)
        val alarm = PhoneAlarm("a", "alarm", "Wake", Instant.now().plusSeconds(3600).truncatedToMillis(), "06:30", listOf("monday"))
        book.add(alarm)
        assertEquals(listOf(alarm), PrefsAlarmBook(ctx).list())
    }

    @Test
    fun `a one-shot alarm that rang is returned and then gone`() = runTest {
        val book = PrefsAlarmBook(ctx)
        val alarm = oneShot("t1", Instant.now().plusSeconds(60).truncatedToMillis())
        book.add(alarm)
        assertEquals(alarm, book.rang("t1"))
        assertEquals(emptyList<PhoneAlarm>(), book.list())
    }

    @Test
    fun `a weekly alarm that rang stays listed for its next day`() = runTest {
        val book = PrefsAlarmBook(ctx)
        book.add(PhoneAlarm("w", "alarm", "Gym", Instant.now().minusSeconds(5).truncatedToMillis(), "06:30", listOf("monday")))
        val before = Instant.now()
        book.rang("w")
        val next = book.list().single()
        assertEquals("w", next.id)
        assertTrue(next.fireAt > before)
        assertTrue(next.fireAt <= before.plus(Duration.ofDays(7)).plusSeconds(60))
        val at = next.fireAt.atZone(ZoneId.systemDefault())
        assertEquals(DayOfWeek.MONDAY, at.dayOfWeek)
        assertEquals(6, at.hour)
        assertEquals(30, at.minute)
    }

    @Test
    fun `an unknown id rings nothing`() {
        assertNull(PrefsAlarmBook(ctx).rang("nope"))
    }

    @Test
    fun `garbled stored alarms read as none`() = runTest {
        prefs.edit().putString("alarms", "not json").commit()
        assertEquals(emptyList<PhoneAlarm>(), PrefsAlarmBook(ctx).list())
    }

    @Test
    fun `after a restart past one-shot alarms are dropped and the rest are kept`() = runTest {
        val past = Instant.now().minusSeconds(3600).toEpochMilli()
        val future = Instant.now().plusSeconds(3600).toEpochMilli()
        prefs.edit().putString(
            "alarms",
            """[{"id":"old","kind":"timer","label":"","fire_at":$past,"weekdays":[]},""" +
                """{"id":"weekly","kind":"alarm","label":"","fire_at":$past,"time":"06:30","weekdays":["monday"]},""" +
                """{"id":"soon","kind":"alarm","label":"","fire_at":$future,"weekdays":[]}]""",
        ).commit()
        val book = PrefsAlarmBook(ctx)
        book.rescheduleAll()
        assertEquals(listOf("weekly", "soon"), book.list().map { it.id })
    }

    private fun Instant.truncatedToMillis(): Instant = Instant.ofEpochMilli(toEpochMilli())
}
