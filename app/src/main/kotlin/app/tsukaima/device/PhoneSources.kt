package app.tsukaima.device

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.CalendarContract
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import app.tsukaima.domain.device.CalendarBook
import app.tsukaima.domain.device.CalendarEvent
import app.tsukaima.domain.device.ContactBook
import app.tsukaima.domain.device.LocationFix
import app.tsukaima.domain.device.Locator
import app.tsukaima.domain.device.PhoneCalendar
import app.tsukaima.domain.device.PhoneContact
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZonedDateTime
import kotlin.coroutines.resume

private fun Context.has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

/** The phone's calendars through the calendar provider. Shares every visible calendar; writable ones take events. */
class ProviderCalendarBook(private val context: Context) : CalendarBook {
    override suspend fun calendars(): List<PhoneCalendar> = withContext(Dispatchers.IO) {
        if (!context.has(Manifest.permission.READ_CALENDAR)) return@withContext emptyList()
        val canWrite = context.has(Manifest.permission.WRITE_CALENDAR)
        val columns = arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL)
        buildList {
            context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, columns, "${CalendarContract.Calendars.VISIBLE} = 1", null, null)?.use { c ->
                while (c.moveToNext()) {
                    val writable = canWrite && c.getInt(2) >= CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR
                    add(PhoneCalendar(c.getLong(0).toString(), c.getString(1) ?: "Calendar", writable))
                }
            }
        }
    }

    override suspend fun events(start: Instant, end: Instant, calendarIds: Set<String>): List<CalendarEvent> = withContext(Dispatchers.IO) {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().let {
            ContentUris.appendId(it, start.toEpochMilli())
            ContentUris.appendId(it, end.toEpochMilli())
            it.build()
        }
        val columns = arrayOf(
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.CALENDAR_ID, CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN, CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.DESCRIPTION,
        )
        buildList {
            context.contentResolver.query(uri, columns, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                while (c.moveToNext()) {
                    val calendar = c.getLong(1).toString()
                    if (calendar !in calendarIds) continue
                    add(
                        CalendarEvent(
                            id = c.getLong(0).toString(), calendarId = calendar, title = c.getString(2).orEmpty().ifBlank { "(no title)" },
                            start = Instant.ofEpochMilli(c.getLong(3)), end = Instant.ofEpochMilli(c.getLong(4)), allDay = c.getInt(5) == 1,
                            location = c.getString(6), notes = c.getString(7),
                        ),
                    )
                }
            }
        }
    }

    override suspend fun create(calendarId: String, title: String, start: ZonedDateTime, end: ZonedDateTime, notes: String?): String =
        withContext(Dispatchers.IO) {
            val values = ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, calendarId.toLong())
                put(CalendarContract.Events.TITLE, title)
                put(CalendarContract.Events.DTSTART, start.toInstant().toEpochMilli())
                put(CalendarContract.Events.DTEND, end.toInstant().toEpochMilli())
                put(CalendarContract.Events.EVENT_TIMEZONE, start.zone.id)
                notes?.let { put(CalendarContract.Events.DESCRIPTION, it) }
            }
            val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) ?: throw IllegalStateException("the calendar did not take the event")
            ContentUris.parseId(uri).toString()
        }
}

/**
 * The phone's position from Android's own location service (no Google Play services): a fresh fix where the phone
 * can give one within [TIMEOUT_MS], else the last one it knows if that is recent.
 */
class SystemLocator(private val context: Context) : Locator {
    override suspend fun granted(): Boolean =
        context.has(Manifest.permission.ACCESS_FINE_LOCATION) || context.has(Manifest.permission.ACCESS_COARSE_LOCATION)

    // The permission is checked first ([granted]), in a form lint does not follow; a SecurityException is caught too.
    // FUSED_PROVIDER is the inlined string "fused", used only from API 31 (S); lint flags it before the takeIf.
    @android.annotation.SuppressLint("MissingPermission", "InlinedApi")
    override suspend fun current(): LocationFix? {
        if (!granted()) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = listOfNotNull(
            LocationManager.FUSED_PROVIDER.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.S },
            LocationManager.GPS_PROVIDER.takeIf { context.has(Manifest.permission.ACCESS_FINE_LOCATION) },
            LocationManager.NETWORK_PROVIDER,
        ).filter { runCatching { manager.isProviderEnabled(it) }.getOrDefault(false) }
        val fresh = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            providers.firstNotNullOfOrNull { provider -> withTimeoutOrNull(TIMEOUT_MS) { fresh(manager, provider) } }
        } else {
            null
        }
        val last = fresh ?: providers.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }?.takeIf { System.currentTimeMillis() - it.time < LAST_KNOWN_MAX_AGE_MS }
        return last?.let {
            LocationFix(it.latitude, it.longitude, it.accuracy.toDouble().takeIf { _ -> it.hasAccuracy() }, Instant.ofEpochMilli(it.time), it.altitude.takeIf { _ -> it.hasAltitude() })
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun fresh(manager: LocationManager, provider: String): Location? = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        try {
            manager.getCurrentLocation(provider, signal, context.mainExecutor) { location -> if (continuation.isActive) continuation.resume(location) }
        } catch (e: SecurityException) {
            if (continuation.isActive) continuation.resume(null)
        } catch (e: IllegalArgumentException) {
            if (continuation.isActive) continuation.resume(null)
        }
    }

    private companion object {
        const val TIMEOUT_MS = 12_000L
        const val LAST_KNOWN_MAX_AGE_MS = 10 * 60_000L
    }
}

/** The phone's contacts through the contacts provider: matched by name, by phone number and by email address. */
class ProviderContactBook(private val context: Context) : ContactBook {
    override suspend fun granted(): Boolean = context.has(Manifest.permission.READ_CONTACTS)

    override suspend fun search(query: String, limit: Int): List<PhoneContact> = withContext(Dispatchers.IO) {
        if (!granted()) return@withContext emptyList()
        val resolver = context.contentResolver
        val ids = LinkedHashMap<Long, String>()
        fun collect(uri: Uri, idColumn: String, nameColumn: String) {
            if (ids.size >= limit) return
            runCatching {
                resolver.query(uri, arrayOf(idColumn, nameColumn), null, null, null)?.use { c ->
                    while (c.moveToNext() && ids.size < limit) ids.putIfAbsent(c.getLong(0), c.getString(1).orEmpty())
                }
            }
        }
        collect(Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(query)), ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
        if (query.any(Char::isDigit)) {
            collect(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(query)), ContactsContract.PhoneLookup.CONTACT_ID, ContactsContract.PhoneLookup.DISPLAY_NAME)
        }
        if ('@' in query) {
            collect(
                Uri.withAppendedPath(ContactsContract.CommonDataKinds.Email.CONTENT_FILTER_URI, Uri.encode(query)),
                ContactsContract.CommonDataKinds.Email.CONTACT_ID, ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY,
            )
        }
        ids.map { (id, name) -> details(id, name) }
    }

    private fun details(contactId: Long, name: String): PhoneContact {
        val phones = mutableListOf<String>()
        val emails = mutableListOf<String>()
        val addresses = mutableListOf<String>()
        var birthday: String? = null
        val columns = arrayOf(ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1, ContactsContract.Data.DATA2)
        context.contentResolver.query(ContactsContract.Data.CONTENT_URI, columns, "${ContactsContract.Data.CONTACT_ID} = ?", arrayOf(contactId.toString()), null)?.use { c ->
            while (c.moveToNext()) {
                val value = c.getString(1)?.trim().orEmpty()
                if (value.isEmpty()) continue
                when (c.getString(0)) {
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE -> if (value !in phones) phones += value
                    ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE -> if (value !in emails) emails += value
                    ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE -> if (value !in addresses) addresses += value.replace('\n', ' ')
                    ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE ->
                        if (c.getInt(2) == ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY) birthday = value
                }
            }
        }
        return PhoneContact(name, phones.take(8), emails.take(8), birthday, addresses.take(4))
    }
}
