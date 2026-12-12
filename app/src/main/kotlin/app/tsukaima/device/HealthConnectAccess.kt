package app.tsukaima.device

import android.content.Context
import androidx.core.content.edit
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Volume
import app.tsukaima.domain.device.Capability
import app.tsukaima.domain.device.HealthAccess
import app.tsukaima.domain.device.HealthBucket
import app.tsukaima.domain.device.HealthLogEntry
import app.tsukaima.domain.device.HealthMetric
import app.tsukaima.domain.device.HealthSample
import app.tsukaima.domain.device.HealthSource
import app.tsukaima.domain.device.HealthStat
import app.tsukaima.domain.device.SleepNight
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import kotlin.reflect.KClass

/**
 * Health Connect behind [HealthAccess]. Totals and averages come from Health Connect's own aggregation, which counts
 * data once when several apps recorded it (a phone and a watch both counting steps).
 */
class HealthConnectAccess(private val context: Context) : HealthAccess {
    private val client: HealthConnectClient by lazy { HealthConnectClient.getOrCreate(context) }

    /** Whether Health Connect is on this phone and usable (it is part of Android from 14; an app before). */
    fun available(): Boolean = HealthConnectClient.getSdkStatus(context) == HealthConnectClient.SDK_AVAILABLE

    override suspend fun granted(): Pair<Set<HealthMetric>, Set<HealthMetric>> {
        if (!available()) return emptySet<HealthMetric>() to emptySet()
        val granted = client.permissionController.getGrantedPermissions()
        val read = HealthMetric.entries.filter { HealthPermission.getReadPermission(record(it)) in granted }.toSet()
        val write = HealthMetric.entries.filter { it.writable && HealthPermission.getWritePermission(record(it)) in granted }.toSet()
        return read to write
    }

    override val source: HealthSource = object : HealthSource {
        override suspend fun totals(metric: HealthMetric, buckets: List<HealthBucket>): List<Double?> = buckets.map { bucket ->
            val result = aggregate(bucket, setOf(total(metric)))
            when (metric) {
                HealthMetric.Steps -> result[StepsRecord.COUNT_TOTAL]?.toDouble()
                HealthMetric.Distance -> result[DistanceRecord.DISTANCE_TOTAL]?.inKilometers
                HealthMetric.ActiveEnergy -> result[ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL]?.inKilocalories
                HealthMetric.ExerciseMinutes -> result[ExerciseSessionRecord.EXERCISE_DURATION_TOTAL]?.let { it.toMillis() / 60_000.0 }
                HealthMetric.Water -> result[HydrationRecord.VOLUME_TOTAL]?.inMilliliters
                else -> null
            }
        }

        override suspend fun stats(metric: HealthMetric, buckets: List<HealthBucket>): List<HealthStat?> = buckets.map { bucket ->
            when (metric) {
                HealthMetric.HeartRate -> aggregate(bucket, setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX)).let { r ->
                    stat(r[HeartRateRecord.BPM_AVG]?.toDouble(), r[HeartRateRecord.BPM_MIN]?.toDouble(), r[HeartRateRecord.BPM_MAX]?.toDouble())
                }
                HealthMetric.RestingHeartRate -> aggregate(bucket, setOf(RestingHeartRateRecord.BPM_AVG, RestingHeartRateRecord.BPM_MIN, RestingHeartRateRecord.BPM_MAX)).let { r ->
                    stat(r[RestingHeartRateRecord.BPM_AVG]?.toDouble(), r[RestingHeartRateRecord.BPM_MIN]?.toDouble(), r[RestingHeartRateRecord.BPM_MAX]?.toDouble())
                }
                HealthMetric.Weight -> aggregate(bucket, setOf(WeightRecord.WEIGHT_AVG, WeightRecord.WEIGHT_MIN, WeightRecord.WEIGHT_MAX)).let { r ->
                    stat(r[WeightRecord.WEIGHT_AVG]?.inKilograms, r[WeightRecord.WEIGHT_MIN]?.inKilograms, r[WeightRecord.WEIGHT_MAX]?.inKilograms)
                }
                // Body fat has no aggregation in Health Connect: its few readings are read as they are.
                HealthMetric.BodyFat -> read(BodyFatRecord::class, bucket.start.toInstant(), bucket.end.toInstant()).map { it.percentage.value }
                    .takeIf { it.isNotEmpty() }?.let { HealthStat(it.average(), it.min(), it.max()) }
                else -> null
            }
        }

        override suspend fun latest(metric: HealthMetric, start: Instant, end: Instant): HealthSample? = when (metric) {
            HealthMetric.Weight -> read(WeightRecord::class, start, end, newestFirst = true, limit = 1).firstOrNull()?.let { HealthSample(it.weight.inKilograms, it.time) }
            HealthMetric.BodyFat -> read(BodyFatRecord::class, start, end, newestFirst = true, limit = 1).firstOrNull()?.let { HealthSample(it.percentage.value, it.time) }
            HealthMetric.RestingHeartRate -> read(RestingHeartRateRecord::class, start, end, newestFirst = true, limit = 1).firstOrNull()
                ?.let { HealthSample(it.beatsPerMinute.toDouble(), it.time) }
            HealthMetric.HeartRate -> read(HeartRateRecord::class, start, end, newestFirst = true, limit = 1).firstOrNull()
                ?.let { record -> record.samples.maxByOrNull { it.time }?.let { HealthSample(it.beatsPerMinute.toDouble(), it.time) } }
            else -> null
        }

        override suspend fun nights(start: Instant, end: Instant): List<SleepNight> =
            read(SleepSessionRecord::class, start, end).filter { it.endTime >= start && it.endTime < end }.map { session ->
                val stages = session.stages.groupBy { stageName(it.stage) }
                    .mapValues { (_, list) -> list.sumOf { Duration.between(it.startTime, it.endTime).toMillis() } / 3_600_000.0 }
                    .filterKeys { it != null }.mapKeys { it.key!! }
                val whole = Duration.between(session.startTime, session.endTime).toMillis() / 3_600_000.0
                SleepNight(session.startTime, session.endTime, asleepHours = (whole - (stages["awake"] ?: 0.0)).coerceAtLeast(0.0), stages = stages)
            }

        override suspend fun log(entries: List<HealthLogEntry>, at: ZonedDateTime) {
            val time = at.toInstant()
            val offset = at.offset
            val records: List<Record> = entries.map { entry ->
                when (entry.metric) {
                    HealthMetric.Weight -> WeightRecord(time = time, zoneOffset = offset, weight = Mass.kilograms(entry.value), metadata = Metadata.manualEntry())
                    HealthMetric.BodyFat -> BodyFatRecord(time = time, zoneOffset = offset, percentage = Percentage(entry.value), metadata = Metadata.manualEntry())
                    HealthMetric.Water -> HydrationRecord(
                        startTime = time.minusSeconds(60), startZoneOffset = offset, endTime = time, endZoneOffset = offset,
                        volume = Volume.milliliters(entry.value), metadata = Metadata.manualEntry(),
                    )
                    else -> throw IllegalArgumentException("${entry.metric.wire} cannot be logged")
                }
            }
            client.insertRecords(records)
        }
    }

    private suspend fun aggregate(bucket: HealthBucket, metrics: Set<AggregateMetric<*>>): AggregationResult =
        client.aggregate(AggregateRequest(metrics, TimeRangeFilter.between(bucket.start.toInstant(), bucket.end.toInstant())))

    private suspend fun <T : Record> read(type: KClass<T>, start: Instant, end: Instant, newestFirst: Boolean = false, limit: Int = 1000): List<T> =
        client.readRecords(ReadRecordsRequest(type, TimeRangeFilter.between(start, end), ascendingOrder = !newestFirst, pageSize = limit)).records

    private fun stat(average: Double?, minimum: Double?, maximum: Double?): HealthStat? =
        if (average == null || minimum == null || maximum == null) null else HealthStat(average, minimum, maximum)

    private fun total(metric: HealthMetric): AggregateMetric<*> = when (metric) {
        HealthMetric.Steps -> StepsRecord.COUNT_TOTAL
        HealthMetric.Distance -> DistanceRecord.DISTANCE_TOTAL
        HealthMetric.ActiveEnergy -> ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL
        HealthMetric.ExerciseMinutes -> ExerciseSessionRecord.EXERCISE_DURATION_TOTAL
        HealthMetric.Water -> HydrationRecord.VOLUME_TOTAL
        else -> throw IllegalArgumentException("${metric.wire} has no total")
    }

    private fun stageName(stage: Int): String? = when (stage) {
        SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
        SleepSessionRecord.STAGE_TYPE_REM -> "rem"
        SleepSessionRecord.STAGE_TYPE_LIGHT, SleepSessionRecord.STAGE_TYPE_SLEEPING -> "core"
        SleepSessionRecord.STAGE_TYPE_AWAKE, SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED, SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> "awake"
        else -> null
    }

    companion object {
        /** The Health Connect record behind each category. */
        fun record(metric: HealthMetric): KClass<out Record> = when (metric) {
            HealthMetric.Steps -> StepsRecord::class
            HealthMetric.Distance -> DistanceRecord::class
            HealthMetric.ActiveEnergy -> ActiveCaloriesBurnedRecord::class
            HealthMetric.ExerciseMinutes -> ExerciseSessionRecord::class
            HealthMetric.Water -> HydrationRecord::class
            HealthMetric.HeartRate -> HeartRateRecord::class
            HealthMetric.RestingHeartRate -> RestingHeartRateRecord::class
            HealthMetric.Weight -> WeightRecord::class
            HealthMetric.BodyFat -> BodyFatRecord::class
            HealthMetric.Sleep -> SleepSessionRecord::class
        }

        /** Every Health Connect permission the Health switch asks for: read for each category, write for the loggable ones. */
        fun permissions(): Set<String> =
            HealthMetric.entries.map { HealthPermission.getReadPermission(record(it)) }.toSet() +
                HealthMetric.entries.filter { it.writable }.map { HealthPermission.getWritePermission(record(it)) }
    }
}

/** [DeviceStore] in the app's private preferences. */
class PrefsDeviceStore(context: Context) : DeviceStore {
    private val prefs = context.getSharedPreferences("device_access", Context.MODE_PRIVATE)

    override fun load(): DeviceState {
        val id = prefs.getString("device_id", null)
        val token = prefs.getString("token", null)
        if (id == null || token == null) {
            val fresh = DeviceState(deviceId = "tsukaima-" + random(8), token = random(24))
            save(fresh)
            return fresh
        }
        // "health": the switch of the first Health-only build.
        val legacy = if (prefs.getBoolean("health", false)) setOf(Capability.Health.name) else emptySet()
        val enabled = (prefs.getStringSet("enabled", null) ?: legacy).mapNotNull { name -> Capability.entries.firstOrNull { it.name == name } }.toSet()
        return DeviceState(id, token, enabled, prefs.getStringSet("always", emptySet()).orEmpty().toSet())
    }

    override fun save(state: DeviceState) {
        prefs.edit {
            putString("device_id", state.deviceId).putString("token", state.token)
                .remove("health").putStringSet("enabled", state.enabled.map { it.name }.toSet()).putStringSet("always", state.always)
        }
    }

    private fun random(bytes: Int): String = ByteArray(bytes).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
}
