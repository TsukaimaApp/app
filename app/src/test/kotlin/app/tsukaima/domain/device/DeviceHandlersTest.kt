package app.tsukaima.domain.device

import app.tsukaima.data.api.HermesJson
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Calendar, alarms and contacts: arguments as the Hermes Mobile plugin 2.0.3 defines them for its tools. */
class DeviceHandlersTest {
    private val zone = ZoneId.of("Europe/Warsaw")
    private val now = ZonedDateTime.of(2026, 12, 9, 2, 40, 0, 0, zone) // a Wednesday
    private fun obj(s: String) = HermesJson.parseToJsonElement(s).jsonObject
    private fun request(operation: String, arguments: String) = DeviceRequest("r1", operation, obj(arguments), "l".repeat(32), 1.0)

    private suspend fun refused(block: suspend () -> Unit): String =
        try {
            block()
            fail("not refused")
            ""
        } catch (e: DeviceRefusal) {
            e.message!!
        }

    // ---- calendar ----

    private class Book : CalendarBook {
        var created: List<Any?>? = null
        override suspend fun calendars() = listOf(PhoneCalendar("1", "Personal", true), PhoneCalendar("2", "Holidays", false))
        override suspend fun events(start: Instant, end: Instant, calendarIds: Set<String>) = listOf(
            CalendarEvent("11", "2", "Holiday", Instant.parse("2026-12-10T23:00:00Z"), Instant.parse("2026-12-11T23:00:00Z"), allDay = true),
            CalendarEvent("10", "1", "Dentist", Instant.parse("2026-12-10T09:00:00Z"), Instant.parse("2026-12-10T10:00:00Z"), location = "Main St 1"),
        ).filter { it.calendarId in calendarIds }
        override suspend fun create(calendarId: String, title: String, start: ZonedDateTime, end: ZonedDateTime, notes: String?): String {
            created = listOf(calendarId, title, start.toString(), end.toString(), notes)
            return "77"
        }
    }

    @Test
    fun calendarSharesEveryVisibleCalendarAndReadsEventsInOrder() = runBlocking {
        val handler = CalendarHandler(Book())
        val shared = handler.shared()
        assertEquals(setOf("calendar.read", "calendar.write"), shared.grants)
        assertEquals(listOf("1", "2"), shared.scope["calendar_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(obj("""{"id":"2","title":"Holidays","writable":false}"""), shared.scope["calendars"]!!.jsonArray[1])

        val read = request("calendar.events", """{"start":"2026-12-10T00:00:00+01:00","end":"2026-12-12T00:00:00+01:00"}""")
        val prompt = handler.prompt(read, now)
        assertEquals("Hermes wants your calendar", prompt.title)
        assertEquals(listOf("Personal", "Holidays"), prompt.chips)
        assertEquals(listOf("Events from 10 Dec 2026 to 11 Dec 2026"), prompt.facts)
        assertEquals(setOf("calendar.read"), prompt.keys)
        val events = handler.run(read, now)["events"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Dentist", "Holiday"), events.map { it["title"]!!.jsonPrimitive.content })
        assertEquals("2026-12-10T10:00:00+01:00", events[0]["start"]!!.jsonPrimitive.content)
        assertEquals("Personal", events[0]["calendar"]!!.jsonPrimitive.content)
        assertEquals("Main St 1", events[0]["location"]!!.jsonPrimitive.content)

        // One calendar asked for; a range over 31 days and an unknown calendar are refused.
        val one = handler.run(request("calendar.events", """{"start":"2026-12-10T00:00:00+01:00","end":"2026-12-12T00:00:00+01:00","calendar_ids":["2"]}"""), now)
        assertEquals(1, one["events"]!!.jsonArray.size)
        assertTrue(refused { handler.prompt(request("calendar.events", """{"start":"2026-12-01T00:00:00+01:00","end":"2027-01-05T00:00:00+01:00"}"""), now) }.contains("31 days"))
        assertTrue(refused { handler.prompt(request("calendar.events", """{"start":"2026-12-10T00:00:00+01:00","end":"2026-12-12T00:00:00+01:00","calendar_ids":["9"]}"""), now) }.contains("shared"))
    }

    @Test
    fun calendarAddsAnEventOnlyToAWritableCalendar() = runBlocking {
        val book = Book()
        val handler = CalendarHandler(book)
        val create = request("calendar.create", """{"title":"Lunch with Ada","start":"2026-12-11T12:30:00+01:00","end":"2026-12-11T13:30:00+01:00","notes":"Bring the book"}""")
        val prompt = handler.prompt(create, now)
        assertEquals("Hermes wants to add an event", prompt.title)
        assertEquals(listOf("Personal"), prompt.chips)
        assertEquals(listOf("Lunch with Ada", "Fri 11 Dec 2026, 12:30 to 13:30", "Bring the book"), prompt.facts)
        assertEquals(setOf("calendar.write"), prompt.keys)
        assertEquals(null, book.created) // asking writes nothing
        val answer = handler.run(create, now)
        assertEquals("77", answer["id"]!!.jsonPrimitive.content)
        assertEquals(listOf("1", "Lunch with Ada", "2026-12-11T12:30+01:00[Europe/Warsaw]", "2026-12-11T13:30+01:00[Europe/Warsaw]", "Bring the book"), book.created)
        assertTrue(refused { handler.prompt(request("calendar.create", """{"title":"x","start":"2026-12-11T12:30:00+01:00","end":"2026-12-11T13:30:00+01:00","calendar_id":"2"}"""), now) }.contains("writable"))
        assertTrue(refused { handler.prompt(request("calendar.create", """{"start":"2026-12-11T12:30:00+01:00","end":"2026-12-11T13:30:00+01:00"}"""), now) }.contains("title"))
    }

    // ---- alarms and timers ----

    private class Alarms : AlarmBook {
        val all = mutableListOf<PhoneAlarm>()
        override suspend fun granted() = true
        override suspend fun list() = all.toList()
        override suspend fun add(alarm: PhoneAlarm) { all += alarm }
        override suspend fun cancel(id: String) = all.removeAll { it.id == id }
    }

    @Test
    fun alarmsAreSetListedAndCancelled() = runBlocking {
        val book = Alarms()
        var n = 0
        val handler = AlarmHandler(book) { "a${++n}" }

        val once = request("alarms.create", """{"at":"2026-12-09T06:30:00+01:00","label":"Wake up"}""")
        val prompt = handler.prompt(once, now)
        assertEquals("Hermes wants to set an alarm", prompt.title)
        assertEquals(listOf("Wake up"), prompt.chips)
        assertEquals("Rings Wed 9 Dec 2026, 06:30", prompt.facts.first())
        assertEquals(setOf("alarms.manage"), prompt.keys)
        assertTrue("asking sets nothing", book.all.isEmpty())
        val set = handler.run(once, now)
        assertEquals("2026-12-09T06:30:00+01:00", set["fires_at"]!!.jsonPrimitive.content)
        assertEquals("alarm", set["kind"]!!.jsonPrimitive.content)

        val weekly = request("alarms.create", """{"time":"07:15","weekdays":["monday","friday"]}""")
        assertEquals("Every Monday, Friday at 07:15", handler.prompt(weekly, now).facts.first())
        assertEquals("2026-12-11T07:15:00+01:00", handler.run(weekly, now)["fires_at"]!!.jsonPrimitive.content) // the next Friday

        val timer = request("timers.start", """{"duration_seconds":600,"label":"Tea"}""")
        assertEquals("Hermes wants to start a timer", handler.prompt(timer, now).title)
        assertEquals("Rings in 10 min, at 02:50", handler.prompt(timer, now).facts.first())
        val started = handler.run(timer, now)
        assertEquals("timer", started["kind"]!!.jsonPrimitive.content)

        val listed = handler.run(request("alarms.list", "{}"), now)["alarms"]!!.jsonArray.map { it.jsonObject["label"]!!.jsonPrimitive.content }
        assertEquals(listOf("Tea", "Wake up", "Alarm"), listed) // by the next ring

        val id = started["id"]!!.jsonPrimitive.content
        assertEquals("Hermes wants to cancel a timer", handler.prompt(request("alarms.cancel", """{"id":"$id"}"""), now).title)
        assertEquals("cancelled", handler.run(request("alarms.cancel", """{"id":"$id"}"""), now)["state"]!!.jsonPrimitive.content)
        assertEquals(2, book.all.size)
        assertTrue(refused { handler.prompt(request("alarms.cancel", """{"id":"nope"}"""), now) }.contains("no alarm"))
    }

    @Test
    fun alarmArgumentsThePluginWouldRefuseAreRefusedHereToo() = runBlocking {
        val handler = AlarmHandler(Alarms()) { "a" }
        for (bad in listOf(
            "alarms.create" to """{}""",
            "alarms.create" to """{"at":"2026-12-09T06:30:00+01:00","time":"06:30"}""",
            "alarms.create" to """{"at":"2026-12-09T06:30:00+01:00","weekdays":["monday"]}""",
            "alarms.create" to """{"at":"2026-12-08T06:30:00+01:00"}""", // in the past
            "alarms.create" to """{"time":"6:30"}""",
            "alarms.create" to """{"time":"25:00"}""",
            "alarms.create" to """{"time":"06:30","weekdays":["someday"]}""",
            "timers.start" to """{"duration_seconds":0}""",
            "timers.start" to """{"duration_seconds":90000}""",
            "timers.start" to """{"duration_seconds":true}""",
        )) {
            assertTrue(bad.second, refused { handler.prompt(request(bad.first, bad.second), now) }.isNotBlank())
        }
    }

    @Test
    fun theNextRingOfATimeAlarmIsTodayTomorrowOrItsNextWeekday() {
        assertEquals("2026-12-09T05:30:00Z", AlarmHandler.nextFire(LocalTime.of(6, 30), emptyList(), now).toString()) // later today
        assertEquals("2026-12-10T01:00:00Z", AlarmHandler.nextFire(LocalTime.of(2, 0), emptyList(), now).toString()) // already passed: tomorrow
        assertEquals("2026-12-16T01:00:00Z", AlarmHandler.nextFire(LocalTime.of(2, 0), listOf("wednesday"), now).toString()) // next week
        assertEquals("2026-12-12T08:00:00Z", AlarmHandler.nextFire(LocalTime.of(9, 0), listOf("saturday", "sunday"), now).toString())
    }

    // ---- contacts ----

    @Test
    fun contactsReturnOnlyTheDetailsAskedFor() = runBlocking {
        val book = object : ContactBook {
            var asked: Pair<String, Int>? = null
            override suspend fun granted() = true
            override suspend fun search(query: String, limit: Int): List<PhoneContact> {
                asked = query to limit
                return listOf(PhoneContact("Ada Lovelace", listOf("+48 600 100 200"), listOf("ada@example.org"), "1815-12-10", listOf("12 St James Square London")))
            }
        }
        val handler = ContactHandler(book)
        assertEquals(setOf("contacts.read"), handler.shared().grants)
        assertEquals(4, handler.shared().scope["contact_fields"]!!.jsonArray.size)

        val search = request("contacts.search", """{"query":"Ada","fields":["phone"]}""")
        val prompt = handler.prompt(search, now)
        assertEquals("Hermes wants to look up a contact", prompt.title)
        assertEquals(listOf("“Ada”"), prompt.chips)
        assertEquals(listOf("Up to 5 matches, with name, phone."), prompt.facts)
        val found = handler.run(search, now)["contacts"]!!.jsonArray.single().jsonObject
        assertEquals(setOf("name", "phones"), found.keys)
        assertEquals("Ada" to 5, book.asked)

        val all = handler.run(request("contacts.search", """{"query":"Ada","limit":99}"""), now)["contacts"]!!.jsonArray.single().jsonObject
        assertEquals(setOf("name", "phones", "emails", "birthday", "addresses"), all.keys)
        assertEquals(10, book.asked!!.second)
        assertTrue(refused { handler.prompt(request("contacts.search", """{"query":"  "}"""), now) }.contains("name"))
    }

    @Test
    fun eachHandlerTakesOnlyItsOwnOperations() {
        val alarm = AlarmHandler(Alarms()) { "a" }
        assertTrue(alarm.handles("timers.start") && alarm.handles("alarms.list"))
        assertFalse(alarm.handles("calendar.events"))
        assertFalse(CalendarHandler(Book()).handles("reminders.list"))
    }
}
