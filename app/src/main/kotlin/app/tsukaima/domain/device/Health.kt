package app.tsukaima.domain.device

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.math.round

/**
 * The Health categories of the Hermes Mobile plugin (`HEALTH_METRICS` in its `device/bridge.py`) this app can serve
 * from Health Connect. [wire] is the plugin's name. [kind] decides the answer's shape: a [Kind.Summed] category has a
 * total per bucket, a [Kind.Sampled] one an average, minimum, maximum and latest value, and sleep its own. [writable]:
 * the plugin lets the agent log it and this app can (`HEALTH_WRITE_METRICS`); [unit] is the fixed unit of answers and
 * of logged values.
 */
enum class HealthMetric(val wire: String, val label: String, val kind: Kind, val unit: String, val writable: Boolean = false) {
    Steps("steps", "Steps", Kind.Summed, "count"),
    Distance("walking_running_distance", "Distance", Kind.Summed, "km"),
    ActiveEnergy("active_energy", "Active energy", Kind.Summed, "kcal"),
    ExerciseMinutes("exercise_minutes", "Exercise", Kind.Summed, "min"),
    Water("water", "Water", Kind.Summed, "mL", writable = true),
    HeartRate("heart_rate", "Heart rate", Kind.Sampled, "bpm"),
    RestingHeartRate("resting_heart_rate", "Resting heart rate", Kind.Sampled, "bpm"),
    Weight("weight", "Weight", Kind.Sampled, "kg", writable = true),
    BodyFat("body_fat", "Body fat", Kind.Sampled, "%", writable = true),
    Sleep("sleep", "Sleep", Kind.Sleep, "h");

    enum class Kind { Summed, Sampled, Sleep }

    companion object {
        fun ofWire(name: String): HealthMetric? = entries.firstOrNull { it.wire == name }
    }
}

/** One slice of a summary's range, in the phone's time zone; [end] is exclusive. */
data class HealthBucket(val start: ZonedDateTime, val end: ZonedDateTime)

data class HealthStat(val average: Double, val minimum: Double, val maximum: Double)

data class HealthSample(val value: Double, val at: Instant)

/** One sleep session: [asleepHours] without the time awake; [stages] are hours by `core`, `deep`, `rem`, `awake`. */
data class SleepNight(val start: Instant, val end: Instant, val asleepHours: Double, val stages: Map<String, Double> = emptyMap())

data class HealthLogEntry(val metric: HealthMetric, val value: Double)

/** Where health data comes from and goes to: Health Connect on the phone, a fake in tests. Every call may throw. */
interface HealthSource {
    /** The total of summed [metric] in each of [buckets]; null where there is no readable data (never zero). */
    suspend fun totals(metric: HealthMetric, buckets: List<HealthBucket>): List<Double?>

    /** Average, minimum and maximum of sampled [metric] in each of [buckets]; null where there is no data. */
    suspend fun stats(metric: HealthMetric, buckets: List<HealthBucket>): List<HealthStat?>

    /** The newest sample of [metric] in the range, or null. */
    suspend fun latest(metric: HealthMetric, start: Instant, end: Instant): HealthSample?

    /** The sleep sessions that ended in the range, oldest first. */
    suspend fun nights(start: Instant, end: Instant): List<SleepNight>

    /** Saves [entries] as new samples at [at]. Nothing existing changes. */
    suspend fun log(entries: List<HealthLogEntry>, at: ZonedDateTime)
}

/** A request the phone refuses to run, with the reason the agent reads. */
class DeviceRefusal(message: String) : Exception(message)

/** `health.summary` arguments, validated: what to read and how to slice it. */
data class HealthQuery(val start: ZonedDateTime, val end: ZonedDateTime, val metrics: List<HealthMetric>, val interval: String) {
    /** The slices, stepping by [interval] from [start]; the last one is cut at [end]. */
    val buckets: List<HealthBucket>
        get() = buildList {
            var from = start
            while (from < end) {
                val to = minOf(step(from), end)
                add(HealthBucket(from, to))
                from = to
            }
        }

    private fun step(from: ZonedDateTime): ZonedDateTime = when (interval) {
        "hour" -> from.plusHours(1)
        "week" -> from.plusWeeks(1)
        "month" -> from.plusMonths(1)
        else -> from.plusDays(1)
    }

    companion object {
        /** The plugin's own limits (`mobile_health_summary`): hour up to 4 days, day up to 92, else two years. */
        private val LIMIT_DAYS = mapOf("hour" to 4L, "day" to 92L, "week" to 731L, "month" to 731L)

        /**
         * Reads the arguments of a `health.summary` request. [shared] are the categories the user lets Hermes read:
         * with no `metrics` all of them are read, and a category outside them is left out (the plugin's rule:
         * "Unshared categories are omitted").
         * @throws DeviceRefusal on a missing or malformed range, or one longer than the interval allows.
         */
        fun parse(arguments: JsonObject, shared: Set<HealthMetric>, zone: ZoneId): HealthQuery {
            val start = time(arguments, "start", zone) ?: throw DeviceRefusal("start is missing or not an ISO 8601 date and time")
            val end = time(arguments, "end", zone) ?: throw DeviceRefusal("end is missing or not an ISO 8601 date and time")
            if (end <= start) throw DeviceRefusal("end must be after start")
            val days = Duration.between(start, end).toDays()
            val interval = arguments.string("interval") ?: if (days <= 92) "day" else "week"
            val limit = LIMIT_DAYS[interval] ?: throw DeviceRefusal("interval must be hour, day, week or month")
            if (Duration.between(start, end) > Duration.ofDays(limit)) throw DeviceRefusal("interval $interval allows a range of at most $limit days")
            val asked = (arguments["metrics"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val metrics = if (asked == null) shared.sortedBy { it.ordinal } else asked.mapNotNull(HealthMetric::ofWire).filter { it in shared }.distinct()
            return HealthQuery(start, end, metrics, interval)
        }

        internal fun time(arguments: JsonObject, key: String, zone: ZoneId): ZonedDateTime? {
            val text = arguments.string(key) ?: return null
            return try {
                OffsetDateTime.parse(text).atZoneSameInstant(zone)
            } catch (e: DateTimeParseException) {
                null
            }
        }
    }
}

/** Builds the answers of the health operations in the shape the plugin's tool descriptions promise the agent. */
object HealthAnswers {
    private val ISO: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    /**
     * The `health.summary` answer: `{interval, time_zone, buckets: [{start, end}], metrics: {<category>: …}}`. A
     * summed category gives `unit`, `total` and `series` (one total per bucket); a sampled one `unit`, `average`,
     * `minimum`, `maximum`, `latest {value, date}` and `series` (one average per bucket); sleep gives `asleep_hours`,
     * `series` (hours asleep per bucket, by the night's end) and `nights`. Null means no readable data, never zero.
     */
    suspend fun summary(query: HealthQuery, source: HealthSource): JsonObject {
        val buckets = query.buckets
        return buildJsonObject {
            put("interval", query.interval)
            put("time_zone", query.start.zone.id)
            put("buckets", buildJsonArray {
                buckets.forEach { add(buildJsonObject { put("start", ISO.format(it.start)); put("end", ISO.format(it.end)) }) }
            })
            put("metrics", buildJsonObject {
                for (metric in query.metrics) put(metric.wire, one(metric, query, buckets, source))
            })
        }
    }

    private suspend fun one(metric: HealthMetric, query: HealthQuery, buckets: List<HealthBucket>, source: HealthSource): JsonObject =
        when (metric.kind) {
            HealthMetric.Kind.Summed -> {
                val series = source.totals(metric, buckets)
                buildJsonObject {
                    put("unit", metric.unit)
                    put("total", number(series.filterNotNull().takeIf { it.isNotEmpty() }?.sum()))
                    put("series", JsonArray(series.map(::number)))
                }
            }
            HealthMetric.Kind.Sampled -> {
                val series = source.stats(metric, buckets)
                val all = series.filterNotNull()
                val latest = source.latest(metric, query.start.toInstant(), query.end.toInstant())
                buildJsonObject {
                    put("unit", metric.unit)
                    // The average of the buckets' averages: each day counts once, however often it was measured.
                    put("average", number(all.takeIf { it.isNotEmpty() }?.map { it.average }?.average()))
                    put("minimum", number(all.minOfOrNull { it.minimum }))
                    put("maximum", number(all.maxOfOrNull { it.maximum }))
                    put("latest", latest?.let {
                        buildJsonObject { put("value", number(it.value)); put("date", ISO.format(it.at.atZone(query.start.zone))) }
                    } ?: JsonNull)
                    put("series", JsonArray(series.map { number(it?.average) }))
                }
            }
            HealthMetric.Kind.Sleep -> {
                val nights = source.nights(query.start.toInstant(), query.end.toInstant())
                val series = buckets.map { bucket ->
                    nights.filter { it.end >= bucket.start.toInstant() && it.end < bucket.end.toInstant() }.takeIf { it.isNotEmpty() }?.sumOf { it.asleepHours }
                }
                buildJsonObject {
                    put("unit", metric.unit)
                    put("asleep_hours", number(nights.takeIf { it.isNotEmpty() }?.sumOf { it.asleepHours }))
                    put("series", JsonArray(series.map(::number)))
                    put("nights", buildJsonArray {
                        nights.forEach { night ->
                            add(buildJsonObject {
                                put("start", ISO.format(night.start.atZone(query.start.zone)))
                                put("end", ISO.format(night.end.atZone(query.start.zone)))
                                put("asleep_hours", number(night.asleepHours))
                                if (night.stages.isNotEmpty()) put("stages", JsonObject(night.stages.mapValues { number(it.value) }))
                            })
                        }
                    })
                }
            }
        }

    /**
     * Runs a `health.log` request: every entry must be a category in [writable] with a positive value, at most 20,
     * dated now ([now]) or up to a year back. The answer lists what was saved.
     * @throws DeviceRefusal when the request asks for anything else; nothing is saved then.
     */
    suspend fun log(arguments: JsonObject, writable: Set<HealthMetric>, source: HealthSource, now: ZonedDateTime): JsonObject {
        val entries = parseLog(arguments, writable)
        val at = logTime(arguments, now)
        source.log(entries, at)
        return buildJsonObject {
            put("date", ISO.format(at))
            put("logged", buildJsonArray {
                entries.forEach { add(buildJsonObject { put("metric", it.metric.wire); put("value", number(it.value)); put("unit", it.metric.unit) }) }
            })
        }
    }

    fun parseLog(arguments: JsonObject, writable: Set<HealthMetric>): List<HealthLogEntry> {
        val raw = arguments["entries"] as? JsonArray ?: throw DeviceRefusal("entries is missing")
        if (raw.isEmpty() || raw.size > 20) throw DeviceRefusal("entries must hold 1 to 20 items")
        return raw.map { item ->
            val entry = item as? JsonObject ?: throw DeviceRefusal("an entry is not an object")
            val name = entry.string("metric").orEmpty()
            val metric = HealthMetric.ofWire(name)?.takeIf { it.writable && it in writable }
                ?: throw DeviceRefusal("$name is not a category this phone lets Hermes log")
            val value = (entry["value"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it > 0 && it.isFinite() }
                ?: throw DeviceRefusal("the value of $name must be a number above zero")
            HealthLogEntry(metric, value)
        }
    }

    fun logTime(arguments: JsonObject, now: ZonedDateTime): ZonedDateTime {
        if (arguments["date"] == null || arguments["date"] is JsonNull) return now
        val at = HealthQuery.time(arguments, "date", now.zone) ?: throw DeviceRefusal("date is not an ISO 8601 date and time with a time zone")
        if (at > now.plusMinutes(5)) throw DeviceRefusal("date is in the future")
        if (at < now.minusYears(1)) throw DeviceRefusal("date is more than a year ago")
        return at
    }

    /** Two decimals at most; a whole number without a fraction (8123, not 8123.0). */
    private fun number(value: Double?): JsonElement {
        if (value == null || !value.isFinite()) return JsonNull
        val rounded = round(value * 100) / 100
        return if (rounded == rounded.toLong().toDouble()) JsonPrimitive(rounded.toLong()) else JsonPrimitive(rounded)
    }
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.contentOrNull
