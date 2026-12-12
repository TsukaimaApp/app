package app.tsukaima.data.api

import app.tsukaima.data.prefs.ServerUrl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

/**
 * Origin rules for images in replies (`![alt](url)`). An image under the server's own address loads by itself and
 * gets the bearer; anything else is a third party: loading it on its own would let a prompt-injected reply leak data
 * through the URL, so it waits for a tap and never carries credentials.
 */
object ImageOrigin {
    /**
     * Whether [url] is under the server address [baseUrl] ([ServerUrl.covers]): the same scheme, host and port and,
     * when the address has a path (`https://host/hermes`), a path under it, so another app on the same host (a
     * sibling path) is a third party. Parsed with [HttpUrl], so the host is compared case-insensitively, a default
     * port equals an explicit one (`https://h` = `https://h:443`), and userinfo is not the host
     * (`https://server@evil.example` is evil.example). A root address covers its whole origin, as before paths were
     * kept. Anything unparseable is not the same origin.
     */
    fun sameOrigin(url: String, baseUrl: String): Boolean {
        val target = url.toHttpUrlOrNull() ?: return false
        val own = baseUrl.toHttpUrlOrNull() ?: return false
        return ServerUrl.covers(own, target)
    }

    /** The host [url] would be fetched from, for the "tap to load" caption; null when it is not http(s). */
    fun host(url: String): String? = url.toHttpUrlOrNull()?.host
}

/** An image over [HermesApi.IMAGE_MAX_BYTES]: final, unlike other [IOException]s. */
class ImageTooLargeException(message: String) : IOException(message)
