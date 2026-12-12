package app.tsukaima.device

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import app.tsukaima.domain.device.PhoneAlarm
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/**
 * How [PrefsAlarmBook] arms its alarms again after a restart of the phone and at a start of the app (a force-stop
 * before Android 15 drops them without a reboot), and that books built on different threads do not save over each
 * other's changes. [PrefsAlarmBookTest] keeps the basic add/ring/list behaviour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneAlarmsTest {
    private val ctx: Application = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("device_alarms", Context.MODE_PRIVATE)
    private val armed get() = shadowOf(ctx.getSystemService(AlarmManager::class.java)).scheduledAlarms

    @Before
    fun clear() {
        prefs.edit().clear().commit()
    }

    private fun store(json: String) {
        prefs.edit().putString("alarms", "[$json]").commit()
    }

    @Test
    fun `after a restart a weekly alarm whose time passed is armed and stored for its next day, not rung late`() {
        val past = Instant.now().minus(Duration.ofHours(3)).toEpochMilli()
        store("""{"id":"w","kind":"alarm","label":"Gym","fire_at":$past,"time":"06:30","weekdays":["monday"]}""")
        val before = Instant.now()
        val book = PrefsAlarmBook(ctx)
        book.rescheduleAll()
        val stored = runBlocking { book.list() }.single()
        assertTrue(stored.fireAt > before)
        assertTrue(stored.fireAt <= before.plus(Duration.ofDays(7)).plusSeconds(60))
        val at = stored.fireAt.atZone(ZoneId.systemDefault())
        assertEquals(DayOfWeek.MONDAY, at.dayOfWeek)
        assertEquals(6, at.hour)
        assertEquals(30, at.minute)
        assertEquals(listOf(stored.fireAt.toEpochMilli()), armed.map { it.triggerAtMs })
    }

    @Test
    fun `after a restart a weekly alarm whose time does not parse and has passed is dropped like a one-shot`() {
        val past = Instant.now().minus(Duration.ofHours(3)).toEpochMilli()
        store("""{"id":"w","kind":"alarm","label":"","fire_at":$past,"time":"soon","weekdays":["monday"]}""")
        val book = PrefsAlarmBook(ctx)
        book.rescheduleAll()
        assertEquals(emptyList<PhoneAlarm>(), runBlocking { book.list() })
        assertEquals(0, armed.size)
    }

    @Test
    fun `at an app start the alarms still to come are armed again`() {
        val future = Instant.now().plus(Duration.ofHours(2)).toEpochMilli()
        store("""{"id":"soon","kind":"alarm","label":"Wake","fire_at":$future,"weekdays":[]}""")
        PrefsAlarmBook(ctx).rescheduleAll(afterBoot = false)
        assertEquals(listOf(future), armed.map { it.triggerAtMs })
    }

    @Test
    fun `at an app start a one-shot whose time passed is kept so its ring still finds it`() {
        val past = Instant.now().minusSeconds(1).toEpochMilli()
        store("""{"id":"t","kind":"timer","label":"Tea","fire_at":$past,"weekdays":[]}""")
        val book = PrefsAlarmBook(ctx)
        book.rescheduleAll(afterBoot = false)
        assertEquals(0, armed.size)
        assertNotNull(book.rang("t"))
        assertEquals(emptyList<PhoneAlarm>(), runBlocking { book.list() })
    }

    @Test
    fun `alarms added and rung at the same time by books on different threads are none of them lost`() {
        val soon = Instant.now().plus(Duration.ofHours(1)).toEpochMilli()
        store((0 until 50).joinToString(",") { """{"id":"r$it","kind":"timer","label":"","fire_at":$soon,"weekdays":[]}""" })
        val start = CountDownLatch(1)
        val fireAt = Instant.ofEpochMilli(soon)
        val workers = listOf(
            thread { start.await(); val b = PrefsAlarmBook(ctx); runBlocking { repeat(50) { b.add(PhoneAlarm("a$it", "timer", "", fireAt)) } } },
            thread { start.await(); val b = PrefsAlarmBook(ctx); runBlocking { repeat(50) { b.add(PhoneAlarm("b$it", "timer", "", fireAt)) } } },
            thread { start.await(); val b = PrefsAlarmBook(ctx); repeat(50) { b.rang("r$it") } },
        )
        start.countDown()
        workers.forEach { it.join(30_000) }
        val ids = runBlocking { PrefsAlarmBook(ctx).list() }.map { it.id }.toSet()
        assertEquals((0 until 50).flatMap { listOf("a$it", "b$it") }.toSet(), ids)
    }
}
