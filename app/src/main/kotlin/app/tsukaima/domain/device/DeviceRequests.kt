package app.tsukaima.domain.device

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * A request the Hermes Mobile plugin hands a paired phone (`POST …/devices/{id}/pending`): the agent called one of
 * its `mobile_*` tools. [lease] must ride with the answer and lapses 35 s after the claim (the request then waits to
 * be claimed again); [expiresAt] (Unix seconds) is when an unanswered request is given up.
 */
data class DeviceRequest(val id: String, val operation: String, val arguments: JsonObject, val lease: String, val expiresAt: Double) {
    companion object {
        fun parse(entry: JsonObject): DeviceRequest? {
            val id = entry.string("id") ?: return null
            val operation = entry.string("operation") ?: return null
            val lease = entry.string("lease") ?: return null
            val expires = (entry["expires_at"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull ?: return null
            return DeviceRequest(id, operation, entry["arguments"] as? JsonObject ?: JsonObject(emptyMap()), lease, expires)
        }
    }
}

/** The user's answer on a phone access card. */
enum class DeviceChoice { Once, Session, Always, Deny }

/**
 * What the user sees before the phone answers [request], and what an "Always" or "This session" answer covers.
 * [title] and [tool] are the card's header and label, [chips] the categories asked for, [facts] the plain lines
 * under them, [keys] the grants the request needs (`health.read:steps`, `health.write:weight`).
 */
data class DevicePrompt(
    val request: DeviceRequest,
    val title: String,
    val tool: String,
    val chips: List<String>,
    val facts: List<String>,
    val keys: Set<String>,
    val capability: Capability = Capability.Health,
)

/**
 * What the user allowed beyond a single request: [always] is kept on the phone until taken back in Settings,
 * [session] lasts while the app stays open.
 */
data class DeviceGrants(val always: Set<String> = emptySet(), val session: Set<String> = emptySet()) {
    /** Whether every one of [keys] was allowed before: such a request is answered without asking. */
    fun cover(keys: Set<String>): Boolean = keys.isNotEmpty() && keys.all { it in always || it in session }

    fun with(choice: DeviceChoice, keys: Set<String>): DeviceGrants = when (choice) {
        DeviceChoice.Always -> copy(always = always + keys)
        DeviceChoice.Session -> copy(session = session + keys)
        else -> this
    }
}

/** Builds the phone access card of a request. */
object DevicePrompts {
    const val HEALTH_SUMMARY = "health.summary"
    const val HEALTH_LOG = "health.log"

    private val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)
    private val DAY_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH)

    /**
     * The card for [request]. [read] and [write] are the health categories the user shares in Settings.
     * @throws DeviceRefusal when the phone cannot serve the request at all (an operation this app does not have,
     * arguments it cannot read, no shared category asked for): it is answered `unavailable` or `failed` unasked.
     */
    fun of(request: DeviceRequest, read: Set<HealthMetric>, write: Set<HealthMetric>, zone: ZoneId, now: ZonedDateTime): DevicePrompt =
        when (request.operation) {
            HEALTH_SUMMARY -> {
                val query = HealthQuery.parse(request.arguments, read, zone)
                if (query.metrics.isEmpty()) throw DeviceRefusal("none of the requested health categories is shared with Hermes on this phone")
                DevicePrompt(
                    request = request,
                    title = "Hermes wants your health data",
                    tool = "Health Connect · read",
                    chips = query.metrics.map { it.label },
                    facts = listOf("Period: ${period(query)}", "Source: Health Connect on this phone"),
                    keys = query.metrics.map { "health.read:${it.wire}" }.toSet(),
                )
            }
            HEALTH_LOG -> {
                val entries = HealthAnswers.parseLog(request.arguments, write)
                val at = HealthAnswers.logTime(request.arguments, now)
                DevicePrompt(
                    request = request,
                    title = "Hermes wants to log health data",
                    tool = "Health Connect · write",
                    chips = entries.map { "${it.metric.label} ${amount(it.value)} ${it.metric.unit}" },
                    facts = listOf(
                        "When: ${DAY_TIME.format(at)}",
                        "Hermes adds ${entries.size} ${if (entries.size == 1) "entry" else "entries"} to Health Connect. It cannot change or delete entries.",
                    ),
                    keys = entries.map { "health.write:${it.metric.wire}" }.toSet(),
                )
            }
            else -> throw DeviceRefusal("this phone app does not offer ${request.operation}")
        }

    /** "1 Dec 2026 to 8 Dec 2026, by day": the last day shown is the last one read (the range's end is exclusive). */
    private fun period(query: HealthQuery): String {
        val last = query.end.minusNanos(1)
        val days = if (query.start.toLocalDate() == last.toLocalDate()) DAY.format(query.start) else "${DAY.format(query.start)} to ${DAY.format(last)}"
        val whole = Duration.between(query.start, query.end) <= Duration.ofDays(1) && query.interval == "day"
        return if (whole) days else "$days, by ${query.interval}"
    }

    private fun amount(value: Double): String = if (value == value.toLong().toDouble()) value.toLong().toString() else value.toString()

    /** "Health: read steps" for a grant key, as Settings lists what is always allowed. */
    fun grantLabel(key: String): String {
        val (scope, wire) = key.substringBefore(':') to key.substringAfter(':')
        val metric = HealthMetric.ofWire(wire)?.label?.lowercase(Locale.ENGLISH) ?: wire
        return when (scope) {
            "health.read" -> "Health: read $metric"
            "health.write" -> "Health: log $metric"
            "calendar.read" -> "Calendar: read events"
            "calendar.write" -> "Calendar: add events"
            "location.read" -> "Location: current position"
            "alarms.read" -> "Alarms: list those Hermes set"
            "alarms.manage" -> "Alarms: set and cancel"
            "contacts.read" -> "Contacts: look up"
            else -> key
        }
    }
}
