package app.tsukaima.device

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import app.tsukaima.R
import app.tsukaima.data.api.HermesJson
import app.tsukaima.domain.device.AlarmBook
import app.tsukaima.domain.device.AlarmHandler
import app.tsukaima.domain.device.DeviceRefusal
import app.tsukaima.domain.device.PhoneAlarm
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * The alarms and timers Hermes set on this phone. Android gives an app no way into the Clock app's alarms, so these
 * are the app's own: kept in its preferences, scheduled with [AlarmManager.setAlarmClock] (exact, through Doze, with
 * the status bar's alarm icon) and rung by [AlarmReceiver] as a notification on a channel with the alarm sound.
 */
class PrefsAlarmBook(private val context: Context) : AlarmBook {
    private val prefs = context.getSharedPreferences("device_alarms", Context.MODE_PRIVATE)
    private val manager: AlarmManager? get() = context.getSystemService(AlarmManager::class.java)

    override suspend fun granted(): Boolean {
        val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager?.canScheduleExactAlarms() == true
        return exact && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    override suspend fun list(): List<PhoneAlarm> = load()

    /**
     * Saves and schedules [alarm]. When Android refuses to schedule it (on Android 12/12L the user can take the
     * exact-alarm permission away; from 13 on USE_EXACT_ALARM cannot be revoked) the alarm is taken off the list again
     * and [DeviceRefusal] is thrown, so Hermes is told it was not set rather than keeping one that would never ring.
     */
    override suspend fun add(alarm: PhoneAlarm) {
        save(load() + alarm)
        if (!schedule(alarm)) {
            save(load().filterNot { it.id == alarm.id })
            throw DeviceRefusal("alarms and reminders are not allowed for Tsukaima")
        }
    }

    override suspend fun cancel(id: String): Boolean {
        val all = load()
        val alarm = all.firstOrNull { it.id == id } ?: return false
        save(all - alarm)
        manager?.cancel(fireIntent(id))
        NotificationManagerCompat.from(context).cancel(id.hashCode())
        return true
    }

    /** After a ring: a weekly alarm is scheduled for its next day, any other is gone. Returns the alarm that rang. */
    fun rang(id: String): PhoneAlarm? {
        val all = load()
        val alarm = all.firstOrNull { it.id == id } ?: return null
        val time = alarm.time?.let { runCatching { LocalTime.parse(it) }.getOrNull() }
        if (alarm.weekdays.isNotEmpty() && time != null) {
            val next = alarm.copy(fireAt = AlarmHandler.nextFire(time, alarm.weekdays, Instant.now().atZone(ZoneId.systemDefault())))
            save(all - alarm + next)
            if (!schedule(next)) Log.w("Tsukaima", "Weekly alarm could not be scheduled again: exact alarms not allowed")
        } else {
            save(all - alarm)
        }
        return alarm
    }

    /** After a restart of the phone, which drops every scheduled alarm: the ones still to come are scheduled again. */
    fun rescheduleAll() {
        val now = Instant.now()
        val (due, coming) = load().partition { it.fireAt <= now && it.weekdays.isEmpty() }
        if (due.isNotEmpty()) save(coming)
        val refused = coming.count { !schedule(it) }
        if (refused > 0) Log.w("Tsukaima", "$refused alarm(s) could not be scheduled after restart: exact alarms not allowed")
    }

    /**
     * Hands [alarm] to [AlarmManager.setAlarmClock]. False when Android refused it (the exact-alarm permission was
     * taken away): the alarm stays listed but will not ring. True as well when there is no AlarmManager at all.
     */
    private fun schedule(alarm: PhoneAlarm): Boolean {
        val m = manager ?: return true
        val show = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        return try {
            m.setAlarmClock(AlarmManager.AlarmClockInfo(alarm.fireAt.toEpochMilli(), show), fireIntent(alarm.id))
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun fireIntent(id: String): PendingIntent = PendingIntent.getBroadcast(
        context, id.hashCode(),
        Intent(context, AlarmReceiver::class.java).setAction(AlarmReceiver.ACTION_FIRE).putExtra(AlarmReceiver.EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun load(): List<PhoneAlarm> = runCatching {
        HermesJson.parseToJsonElement(prefs.getString("alarms", "[]") ?: "[]").jsonArray.mapNotNull { element ->
            val o = element.jsonObject
            fun text(key: String) = (o[key] as? JsonPrimitive)?.contentOrNull
            PhoneAlarm(
                id = text("id") ?: return@mapNotNull null, kind = text("kind") ?: "alarm", label = text("label").orEmpty(),
                fireAt = Instant.ofEpochMilli((o["fire_at"] as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null),
                time = text("time"), weekdays = (o["weekdays"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
            )
        }
    }.getOrDefault(emptyList())

    private fun save(alarms: List<PhoneAlarm>) {
        val json = JsonArray(alarms.map { a ->
            buildJsonObject {
                put("id", a.id); put("kind", a.kind); put("label", a.label); put("fire_at", a.fireAt.toEpochMilli())
                a.time?.let { put("time", it) }
                put("weekdays", JsonArray(a.weekdays.map(::JsonPrimitive)))
            } as JsonObject
        })
        prefs.edit { putString("alarms", json.toString()) }
    }
}

/** Rings an alarm or timer of [PrefsAlarmBook], stops one, and schedules them again after the phone restarted. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val book = PrefsAlarmBook(context.applicationContext)
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> book.rescheduleAll()
            ACTION_STOP -> NotificationManagerCompat.from(context).cancel(intent.getStringExtra(EXTRA_ID).orEmpty().hashCode())
            ACTION_FIRE -> {
                val id = intent.getStringExtra(EXTRA_ID) ?: return
                val alarm = book.rang(id) ?: return
                ring(context, alarm)
            }
        }
    }

    private fun ring(context: Context, alarm: PhoneAlarm) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "Alarms and timers", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Alarms and timers Hermes set on this phone"
                setSound(sound, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
                setBypassDnd(true)
            },
        )
        val stop = PendingIntent.getBroadcast(
            context, alarm.id.hashCode() + 1, Intent(context, AlarmReceiver::class.java).setAction(ACTION_STOP).putExtra(EXTRA_ID, alarm.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.let { PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_tsukaima)
            .setContentTitle(alarm.label.ifBlank { if (alarm.kind == "timer") "Timer" else "Alarm" })
            .setContentText(if (alarm.kind == "timer") "Timer finished" else "Alarm")
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(open)
            .setDeleteIntent(stop)
            .addAction(0, "Stop", stop)
            .build()
        // Keeps sounding until it is stopped, as an alarm does.
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        runCatching { manager.notify(alarm.id.hashCode(), notification) }
    }

    companion object {
        const val ACTION_FIRE = "app.tsukaima.device.ALARM_FIRE"
        const val ACTION_STOP = "app.tsukaima.device.ALARM_STOP"
        const val EXTRA_ID = "id"
        private const val CHANNEL = "phone_alarms"
    }
}
