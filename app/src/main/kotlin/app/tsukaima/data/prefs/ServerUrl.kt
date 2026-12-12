package app.tsukaima.data.prefs

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object ServerUrl {
    private val schemePrefix = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

    /**
     * Reduces user input to `scheme://host[:port][/path]`: prepends `http://` when no scheme is given, lowercases
     * the host, drops userinfo, query, fragment and default ports. A path is kept (Hermes behind a reverse proxy at a
     * sub-path such as `https://host/hermes`, D20): built from its non-empty segments in their encoded form, case
     * kept, so `/hermes/` and `/hermes//` become `/hermes`, and a root (`/`, `//`) becomes no path at all, exactly the
     * `scheme://host[:port]` a root address has always been. Never a trailing slash: every REST, media, ticket and
     * socket URL is built on top of it. Idempotent. Returns null if the input is not a valid http(s) URL with a
     * non-empty host.
     */
    fun normalize(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (schemePrefix.containsMatchIn(trimmed)) trimmed else "http://$trimmed"
        val url = withScheme.toHttpUrlOrNull() ?: return null
        if (url.host.isEmpty()) return null
        val host = if (':' in url.host) "[${url.host}]" else url.host
        val port = if (url.port == HttpUrl.defaultPort(url.scheme)) "" else ":${url.port}"
        val path = url.encodedPathSegments.filter { it.isNotEmpty() }.joinToString("") { "/$it" }
        return "${url.scheme}://$host$port$path"
    }

    /**
     * Whether [target] lies under the server address [base], the scope the stored credential is sent to (the
     * bearer and cookies in `AuthInterceptor`, a reply's image in `ImageOrigin`): the same scheme, host and port
     * (compared as parsed, so host case and an explicit default port do not matter, and userinfo is not the host),
     * and [target]'s path starting with [base]'s, segment by segment and case-sensitively ([HttpUrl.pathSegments],
     * so `..` is resolved first and a trailing empty segment of [base] is ignored). Base `/hermes` covers `/hermes`
     * and `/hermes/api/x`, not `/hermes-evil`, `/hermesx/api` or `/Hermes`; a root base covers every path.
     */
    fun covers(base: HttpUrl, target: HttpUrl): Boolean {
        if (target.scheme != base.scheme || target.host != base.host || target.port != base.port) return false
        val prefix = base.pathSegments.dropLastWhile { it.isEmpty() }
        val path = target.pathSegments
        return path.size >= prefix.size && path.subList(0, prefix.size) == prefix
    }
}
