package app.tsukaima.domain.device

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One group of things Hermes may ask the phone for; each has its own switch in Settings → Phone access. */
enum class Capability(val label: String) {
    Health("Health"),
    Calendar("Calendar"),
    Location("Location"),
    Alarms("Alarms and timers"),
    Contacts("Contacts"),
}

/**
 * What a capability shares with Hermes right now: the plugin [grants] (`calendar.read`), the [scope] keys it fills in
 * the registration (`calendar_ids`, `health_metrics`, …) and a line for Settings. No grants: nothing is shared (the
 * phone's own permission is missing, or there is nothing to share).
 */
data class Shared(val grants: Set<String> = emptySet(), val scope: Map<String, JsonElement> = emptyMap(), val summary: String = "")

/** One capability's side of phone access: what it shares, what it asks the user, and how it answers. */
interface DeviceHandler {
    val capability: Capability

    fun handles(operation: String): Boolean

    suspend fun shared(): Shared

    /** The card for [request]. @throws DeviceRefusal when the phone cannot serve it at all (answered unasked). */
    suspend fun prompt(request: DeviceRequest, now: ZonedDateTime): DevicePrompt

    /** Runs [request] and returns the answer's `data`. @throws DeviceRefusal with the reason the agent reads. */
    suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject
}

private val ISO: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME
private val DAY_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE d MMM yyyy, HH:mm", Locale.ENGLISH)
private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.contentOrNull

// ---- Health ---------------------------------------------------------------------------------------------------

/** Health Connect as the handler sees it. */
interface HealthAccess {
    /** The categories Health Connect lets this app read and write right now (the user can change them there). */
    suspend fun granted(): Pair<Set<HealthMetric>, Set<HealthMetric>>
    val source: HealthSource
}

class HealthHandler(private val access: HealthAccess) : DeviceHandler {
    override val capability = Capability.Health
    override fun handles(operation: String) = operation.startsWith("health.")

    override suspend fun shared(): Shared {
        val (read, write) = access.granted()
        return Shared(
            grants = setOfNotNull("health.read".takeIf { read.isNotEmpty() }, "health.write".takeIf { write.isNotEmpty() }),
            scope = mapOf(
                "health_metrics" to JsonArray(read.sortedBy { it.ordinal }.map { JsonPrimitive(it.wire) }),
                "health_write_metrics" to JsonArray(write.sortedBy { it.ordinal }.map { JsonPrimitive(it.wire) }),
            ),
            summary = (read.map { it.label } + write.map { "log ${it.label.lowercase(Locale.ENGLISH)}" }).joinToString(", "),
        )
    }

    override suspend fun prompt(request: DeviceRequest, now: ZonedDateTime): DevicePrompt {
        val (read, write) = access.granted()
        return DevicePrompts.of(request, read, write, now.zone, now)
    }

    override suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject {
        val (read, write) = access.granted()
        return when (request.operation) {
            DevicePrompts.HEALTH_SUMMARY -> HealthAnswers.summary(HealthQuery.parse(request.arguments, read, now.zone), access.source)
            DevicePrompts.HEALTH_LOG -> HealthAnswers.log(request.arguments, write, access.source, now)
            else -> throw DeviceRefusal("this phone app does not offer ${request.operation}")
        }
    }
}

// ---- Calendar -------------------------------------------------------------------------------------------------

data class PhoneCalendar(val id: String, val title: String, val writable: Boolean)

data class CalendarEvent(
    val id: String,
    val calendarId: String,
    val title: String,
    val start: Instant,
    val end: Instant,
    val allDay: Boolean = false,
    val location: String? = null,
    val notes: String? = null,
)

/** The phone's calendars. Every call may throw; without the permission [calendars] is empty. */
interface CalendarBook {
    suspend fun calendars(): List<PhoneCalendar>
    suspend fun events(start: Instant, end: Instant, calendarIds: Set<String>): List<CalendarEvent>

    /** Creates one event and returns its id. */
    suspend fun create(calendarId: String, title: String, start: ZonedDateTime, end: ZonedDateTime, notes: String?): String
}

class CalendarHandler(private val book: CalendarBook) : DeviceHandler {
    override val capability = Capability.Calendar
    override fun handles(operation: String) = operation.startsWith("calendar.")

    override suspend fun shared(): Shared {
        val calendars = book.calendars().take(128)
        if (calendars.isEmpty()) return Shared()
        return Shared(
            grants = setOfNotNull("calendar.read", "calendar.write".takeIf { calendars.any { it.writable } }),
            scope = mapOf(
                "calendar_ids" to JsonArray(calendars.map { JsonPrimitive(it.id) }),
                "calendars" to JsonArray(calendars.map { c ->
                    buildJsonObject { put("id", c.id); put("title", c.title.take(300)); put("writable", c.writable) }
                }),
            ),
            summary = "${calendars.size} ${if (calendars.size == 1) "calendar" else "calendars"}",
        )
    }

    private class Read(val start: ZonedDateTime, val end: ZonedDateTime, val calendars: List<PhoneCalendar>)
    private class Create(val calendar: PhoneCalendar, val title: String, val start: ZonedDateTime, val end: ZonedDateTime, val notes: String?)

    private suspend fun read(request: DeviceRequest, now: ZonedDateTime): Read {
        val start = HealthQuery.time(request.arguments, "start", now.zone) ?: throw DeviceRefusal("start is missing or not an ISO 8601 date and time")
        val end = HealthQuery.time(request.arguments, "end", now.zone) ?: throw DeviceRefusal("end is missing or not an ISO 8601 date and time")
        if (end <= start) throw DeviceRefusal("end must be after start")
        if (Duration.between(start, end) > Duration.ofDays(31)) throw DeviceRefusal("the range may cover at most 31 days")
        val all = book.calendars()
        val asked = (request.arguments["calendar_ids"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        val calendars = if (asked == null) all else all.filter { it.id in asked }
        if (calendars.isEmpty()) throw DeviceRefusal("none of these calendars is shared with Hermes on this phone")
        return Read(start, end, calendars)
    }

    private suspend fun create(request: DeviceRequest, now: ZonedDateTime): Create {
        val title = request.arguments.text("title")?.trim()?.takeIf { it.isNotEmpty() } ?: throw DeviceRefusal("title is missing")
        val start = HealthQuery.time(request.arguments, "start", now.zone) ?: throw DeviceRefusal("start is missing or not an ISO 8601 date and time")
        val end = HealthQuery.time(request.arguments, "end", now.zone) ?: throw DeviceRefusal("end is missing or not an ISO 8601 date and time")
        if (end < start) throw DeviceRefusal("end must not be before start")
        val writable = book.calendars().filter { it.writable }
        val id = request.arguments.text("calendar_id")
        val calendar = (if (id == null) writable.firstOrNull() else writable.firstOrNull { it.id == id })
            ?: throw DeviceRefusal(if (id == null) "this phone has no calendar Hermes may write to" else "calendar $id is not a writable shared calendar")
        return Create(calendar, title.take(500), start, end, request.arguments.text("notes")?.take(4000))
    }

    override suspend fun prompt(request: DeviceRequest, now: ZonedDateTime): DevicePrompt = when (request.operation) {
        "calendar.events" -> read(request, now).let { r ->
            val last = r.end.minusNanos(1)
            DevicePrompt(
                request, "Hermes wants your calendar", "Calendar · read", chips = r.calendars.map { it.title }.take(6),
                facts = listOf("Events from ${DAY.format(r.start)}" + if (r.start.toLocalDate() == last.toLocalDate()) "" else " to ${DAY.format(last)}"),
                keys = setOf("calendar.read"), capability = capability,
            )
        }
        "calendar.create" -> create(request, now).let { c ->
            DevicePrompt(
                request, "Hermes wants to add an event", "Calendar · write", chips = listOf(c.calendar.title),
                facts = listOfNotNull(c.title, "${DAY_TIME.format(c.start)} to ${if (c.start.toLocalDate() == c.end.toLocalDate()) DateTimeFormatter.ofPattern("HH:mm").format(c.end) else DAY_TIME.format(c.end)}", c.notes?.take(160)),
                keys = setOf("calendar.write"), capability = capability,
            )
        }
        else -> throw DeviceRefusal("this phone app does not offer ${request.operation}")
    }

    override suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject = when (request.operation) {
        "calendar.events" -> read(request, now).let { r ->
            val titles = r.calendars.associate { it.id to it.title }
            val events = book.events(r.start.toInstant(), r.end.toInstant(), titles.keys).sortedBy { it.start }.take(50)
            buildJsonObject {
                put("time_zone", now.zone.id)
                put("events", buildJsonArray {
                    events.forEach { e ->
                        add(buildJsonObject {
                            put("id", e.id)
                            put("title", e.title)
                            put("start", ISO.format(e.start.atZone(now.zone)))
                            put("end", ISO.format(e.end.atZone(now.zone)))
                            put("all_day", e.allDay)
                            put("calendar_id", e.calendarId)
                            put("calendar", titles[e.calendarId].orEmpty())
                            e.location?.takeIf { it.isNotBlank() }?.let { put("location", it) }
                            e.notes?.takeIf { it.isNotBlank() }?.let { put("notes", it.take(500)) }
                        })
                    }
                })
            }
        }
        "calendar.create" -> create(request, now).let { c ->
            val id = book.create(c.calendar.id, c.title, c.start, c.end, c.notes)
            buildJsonObject {
                put("id", id)
                put("title", c.title)
                put("start", ISO.format(c.start))
                put("end", ISO.format(c.end))
                put("calendar_id", c.calendar.id)
                put("calendar", c.calendar.title)
            }
        }
        else -> throw DeviceRefusal("this phone app does not offer ${request.operation}")
    }
}

// ---- Location -------------------------------------------------------------------------------------------------

data class LocationFix(val latitude: Double, val longitude: Double, val accuracyMeters: Double?, val at: Instant, val altitudeMeters: Double? = null)

interface Locator {
    /** Whether Android lets the app read the location. */
    suspend fun granted(): Boolean

    /** The phone's position now, or null when none could be had in time. */
    suspend fun current(): LocationFix?
}

class LocationHandler(private val locator: Locator) : DeviceHandler {
    override val capability = Capability.Location
    override fun handles(operation: String) = operation == "location.current"

    override suspend fun shared(): Shared = if (locator.granted()) Shared(setOf("location.read"), summary = "Current position") else Shared()

    override suspend fun prompt(request: DeviceRequest, now: ZonedDateTime) = DevicePrompt(
        request, "Hermes wants your location", "Location · read", chips = listOf("Current position"),
        facts = listOf("Sent to Hermes: where this phone is right now, and how accurate that is."),
        keys = setOf("location.read"), capability = capability,
    )

    override suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject {
        val fix = locator.current() ?: throw DeviceRefusal("the phone could not get its position in time")
        return buildJsonObject {
            put("latitude", fix.latitude)
            put("longitude", fix.longitude)
            fix.accuracyMeters?.let { put("accuracy_m", Math.round(it * 10) / 10.0) }
            fix.altitudeMeters?.let { put("altitude_m", Math.round(it * 10) / 10.0) }
            put("timestamp", ISO.format(fix.at.atZone(now.zone)))
        }
    }
}

// ---- Alarms and timers ----------------------------------------------------------------------------------------

/**
 * An alarm or timer Hermes set on this phone. [fireAt] is the next time it rings; a weekly alarm ([weekdays] not
 * empty, at [time]) rings again after that.
 */
data class PhoneAlarm(
    val id: String,
    val kind: String,
    val label: String,
    val fireAt: Instant,
    val time: String? = null,
    val weekdays: List<String> = emptyList(),
)

/** The alarms the app itself keeps and rings (Android's Clock app has no way in for another app's alarms). */
interface AlarmBook {
    /** Whether the phone lets the app ring at an exact time and show the alarm. */
    suspend fun granted(): Boolean
    suspend fun list(): List<PhoneAlarm>
    suspend fun add(alarm: PhoneAlarm)

    /** Removes the alarm; false when there is none with that id. */
    suspend fun cancel(id: String): Boolean
}

class AlarmHandler(private val book: AlarmBook, private val newId: () -> String) : DeviceHandler {
    override val capability = Capability.Alarms
    override fun handles(operation: String) = operation.startsWith("alarms.") || operation == "timers.start"

    override suspend fun shared(): Shared = if (book.granted()) Shared(setOf("alarms.manage"), summary = "Set, list and cancel") else Shared()

    private fun label(request: DeviceRequest, fallback: String): String =
        (request.arguments.text("label")?.trim()?.takeIf { it.isNotEmpty() } ?: fallback).take(100)

    /** The alarm a create or timer request asks for; its id is new each time. */
    internal fun plan(request: DeviceRequest, now: ZonedDateTime): PhoneAlarm = when (request.operation) {
        "timers.start" -> {
            val seconds = (request.arguments["duration_seconds"] as? JsonPrimitive)?.takeIf { !it.isString && it.booleanOrNull == null }?.doubleOrNull
                ?.takeIf { it in 1.0..86400.0 } ?: throw DeviceRefusal("a timer needs duration_seconds between 1 and 86400")
            PhoneAlarm(newId(), "timer", label(request, "Timer"), now.toInstant().plusMillis((seconds * 1000).toLong()))
        }
        "alarms.create" -> {
            val at = request.arguments.text("at")
            val time = request.arguments.text("time")
            if ((at == null) == (time == null)) throw DeviceRefusal("an alarm needs either at (a date and time) or time (HH:MM), not both")
            val days = (request.arguments["weekdays"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.lowercase(Locale.ENGLISH) }.orEmpty()
            if (at != null) {
                if (days.isNotEmpty()) throw DeviceRefusal("weekdays repeats an alarm set with time, not at")
                val whenAt = HealthQuery.time(request.arguments, "at", now.zone) ?: throw DeviceRefusal("at is not an ISO 8601 date and time with a time zone")
                if (whenAt <= now) throw DeviceRefusal("at is in the past")
                PhoneAlarm(newId(), "alarm", label(request, "Alarm"), whenAt.toInstant())
            } else {
                val clock = runCatching { LocalTime.parse(time) }.getOrNull()?.takeIf { time!!.length == 5 } ?: throw DeviceRefusal("time is a 24-hour HH:MM time on the phone's clock")
                if (days.any { d -> DayOfWeek.entries.none { it.name.lowercase(Locale.ENGLISH) == d } }) throw DeviceRefusal("weekdays lists days such as monday or saturday")
                PhoneAlarm(newId(), "alarm", label(request, "Alarm"), nextFire(clock, days, now), time, days.distinct())
            }
        }
        else -> throw DeviceRefusal("this phone app does not offer ${request.operation}")
    }

    override suspend fun prompt(request: DeviceRequest, now: ZonedDateTime): DevicePrompt = when (request.operation) {
        "alarms.list" -> DevicePrompt(
            request, "Hermes wants its alarms", "Alarms · read", chips = listOf("Alarms and timers"),
            facts = listOf("The alarms and timers Hermes set on this phone. The Clock app's own alarms are not included."),
            keys = setOf("alarms.read"), capability = capability,
        )
        "alarms.cancel" -> {
            val id = request.arguments.text("id")?.trim()?.takeIf { it.isNotEmpty() } ?: throw DeviceRefusal("cancelling needs the id of an alarm or timer")
            val alarm = book.list().firstOrNull { it.id == id } ?: throw DeviceRefusal("there is no alarm or timer with id $id on this phone")
            DevicePrompt(
                request, "Hermes wants to cancel an ${if (alarm.kind == "timer") "timer" else "alarm"}".replace("an timer", "a timer"), "Alarms · cancel",
                chips = listOf(alarm.label), facts = listOf(describe(alarm, now)), keys = setOf("alarms.manage"), capability = capability,
            )
        }
        else -> plan(request, now).let { alarm ->
            DevicePrompt(
                request, if (alarm.kind == "timer") "Hermes wants to start a timer" else "Hermes wants to set an alarm", "Alarms · set",
                chips = listOf(alarm.label), facts = listOf(describe(alarm, now), "It rings on this phone as a Tsukaima notification with the alarm sound."),
                keys = setOf("alarms.manage"), capability = capability,
            )
        }
    }

    override suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject = when (request.operation) {
        "alarms.list" -> buildJsonObject {
            put("time_zone", now.zone.id)
            put("alarms", JsonArray(book.list().sortedBy { it.fireAt }.map { json(it, now) }))
        }
        "alarms.cancel" -> {
            val id = request.arguments.text("id")?.trim().orEmpty()
            if (!book.cancel(id)) throw DeviceRefusal("there is no alarm or timer with id $id on this phone")
            buildJsonObject { put("id", id); put("state", "cancelled") }
        }
        else -> plan(request, now).let { alarm ->
            book.add(alarm)
            json(alarm, now)
        }
    }

    private fun json(alarm: PhoneAlarm, now: ZonedDateTime): JsonObject = buildJsonObject {
        put("id", alarm.id)
        put("kind", alarm.kind)
        put("label", alarm.label)
        put("state", "scheduled")
        put("fires_at", ISO.format(alarm.fireAt.atZone(now.zone)))
        alarm.time?.let { put("time", it) }
        if (alarm.weekdays.isNotEmpty()) put("weekdays", JsonArray(alarm.weekdays.map(::JsonPrimitive)))
    }

    private fun describe(alarm: PhoneAlarm, now: ZonedDateTime): String = when {
        alarm.kind == "timer" -> "Rings in ${span(Duration.between(now.toInstant(), alarm.fireAt))}, at ${DateTimeFormatter.ofPattern("HH:mm").format(alarm.fireAt.atZone(now.zone))}"
        alarm.weekdays.isNotEmpty() -> "Every ${alarm.weekdays.joinToString(", ") { it.replaceFirstChar(Char::uppercase) }} at ${alarm.time}"
        else -> "Rings ${DAY_TIME.format(alarm.fireAt.atZone(now.zone))}"
    }

    private fun span(d: Duration): String {
        val s = d.seconds.coerceAtLeast(0)
        return listOfNotNull("${s / 3600} h".takeIf { s >= 3600 }, "${s % 3600 / 60} min".takeIf { s % 3600 >= 60 }, "${s % 60} s".takeIf { s < 3600 && s % 60 > 0 })
            .joinToString(" ").ifEmpty { "0 s" }
    }

    companion object {
        /** The next time a [time] alarm rings after [now]: today or tomorrow, or the next of its [weekdays]. */
        fun nextFire(time: LocalTime, weekdays: List<String>, now: ZonedDateTime): Instant {
            var day = now.toLocalDate()
            repeat(8) {
                val at = day.atTime(time).atZone(now.zone)
                val dayOk = weekdays.isEmpty() || day.dayOfWeek.name.lowercase(Locale.ENGLISH) in weekdays
                if (dayOk && at > now) return at.toInstant()
                day = day.plusDays(1)
            }
            return now.plusDays(1).toInstant()
        }
    }
}

// ---- Contacts -------------------------------------------------------------------------------------------------

data class PhoneContact(
    val name: String,
    val phones: List<String> = emptyList(),
    val emails: List<String> = emptyList(),
    val birthday: String? = null,
    val addresses: List<String> = emptyList(),
)

interface ContactBook {
    suspend fun granted(): Boolean

    /** Up to [limit] contacts matching [query] by name, phone number or email address. */
    suspend fun search(query: String, limit: Int): List<PhoneContact>
}

class ContactHandler(private val book: ContactBook) : DeviceHandler {
    override val capability = Capability.Contacts
    override fun handles(operation: String) = operation == "contacts.search"

    override suspend fun shared(): Shared =
        if (book.granted()) Shared(setOf("contacts.read"), mapOf("contact_fields" to JsonArray(FIELDS.map(::JsonPrimitive))), "Search by name, number or email")
        else Shared()

    private class Search(val query: String, val limit: Int, val fields: List<String>)

    private fun search(request: DeviceRequest): Search {
        val query = request.arguments.text("query")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 200 }
            ?: throw DeviceRefusal("a contacts search needs a name, email address or phone number")
        val limit = (request.arguments["limit"] as? JsonPrimitive)?.doubleOrNull?.toInt()?.coerceIn(1, 10) ?: 5
        val asked = (request.arguments["fields"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        return Search(query, limit, asked?.filter { it in FIELDS } ?: FIELDS)
    }

    override suspend fun prompt(request: DeviceRequest, now: ZonedDateTime): DevicePrompt = search(request).let { s ->
        DevicePrompt(
            request, "Hermes wants to look up a contact", "Contacts · read", chips = listOf("“${s.query}”"),
            facts = listOf("Up to ${s.limit} ${if (s.limit == 1) "match" else "matches"}, with name" + s.fields.joinToString("") { ", $it" } + "."),
            keys = setOf("contacts.read"), capability = capability,
        )
    }

    override suspend fun run(request: DeviceRequest, now: ZonedDateTime): JsonObject = search(request).let { s ->
        val found = book.search(s.query, s.limit).take(s.limit)
        buildJsonObject {
            put("contacts", buildJsonArray {
                found.forEach { c ->
                    add(buildJsonObject {
                        put("name", c.name)
                        if ("phone" in s.fields) put("phones", JsonArray(c.phones.map(::JsonPrimitive)))
                        if ("email" in s.fields) put("emails", JsonArray(c.emails.map(::JsonPrimitive)))
                        if ("birthday" in s.fields) c.birthday?.let { put("birthday", it) }
                        if ("address" in s.fields) put("addresses", JsonArray(c.addresses.map(::JsonPrimitive)))
                    })
                }
            })
            put("total", found.size)
        }
    }

    private companion object {
        val FIELDS = listOf("phone", "email", "birthday", "address")
    }
}
