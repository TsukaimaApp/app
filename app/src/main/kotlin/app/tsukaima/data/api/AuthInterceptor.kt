package app.tsukaima.data.api

import app.tsukaima.data.prefs.CredentialStore
import app.tsukaima.data.prefs.ServerUrl
import app.tsukaima.data.prefs.Settings
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Adds the bearer token and, on a 401, re-runs the password login once (single-flight) and retries.
 *
 * Credentials are bound to the server address they were saved for ([CredentialStore.origin]). The bearer is
 * attached, and a re-login attempted, only for requests under that address ([ServerUrl.covers]: the same
 * `scheme://host:port` and, when the address has a path such as `https://host/hermes`, a path under it); any other
 * request, a sibling path on the same host included, goes out without a bearer and its 401 is returned as-is. A
 * re-login also requires the configured server to be exactly that address, path included (so the username matches)
 * and, over cleartext http, a [cleartextReplayAllowed] host.
 *
 * Known limit: this is an application interceptor, so it sees only the request as the app made it. A redirect that
 * Hermes answers with, to a sibling path on the same host, is followed by OkHttp with the headers already added here
 * (the `Authorization` or `Cookie` header) on the general client; only the image client refuses redirects.
 *
 * OkHttp interceptors are blocking, so [login] is a plain blocking function executed on the OkHttp
 * thread; it is called with the stored origin as `url`. Requests tagged [NoAuth] are passed through untouched;
 * requests tagged [NoReLogin] get the bearer but their 401 is returned as-is.
 */
class AuthInterceptor(
    private val creds: CredentialStore,
    private val settings: () -> Settings,
    private val cleartextReplayAllowed: (HttpUrl) -> Boolean = TrustedHost::allowsCleartext,
    private val login: (url: String, username: String, password: String) -> String,
) : Interceptor {
    private val lock = ReentrantLock()

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.tag(NoAuth::class.java) != null) return chain.proceed(request)

        // One read: a token saved for another origin can never be paired with this one.
        val stored = creds.originAndToken()
        val origin = stored.origin?.toHttpUrlOrNull()
        if (origin == null || !ServerUrl.covers(origin, request.url)) return chain.proceed(request)

        val usedToken = stored.accessToken
        val first = chain.proceed(request.withBearer(usedToken))
        if (first.code != 401) keepRotatedCookies(first, usedToken)
        if (first.code != 401 || request.tag(NoReLogin::class.java) != null) return first
        val configured = settings().serverUrl.toHttpUrlOrNull()
        // The server is mid-switch (another host, port or path): no replay.
        if (configured == null || !sameAddress(configured, origin)) return first
        first.close()

        val token = refreshToken(usedToken, origin)
        val retry = chain.proceed(request.withBearer(token))
        if (retry.code == 401) {
            retry.close()
            throw AuthException()
        }
        keepRotatedCookies(retry, token)
        return retry
    }

    /**
     * Folds cookies the server rotated on [response] into the stored [COOKIE_CREDENTIAL] that [sentToken] was.
     *
     * A Hermes 1.0 gateway's Webapp refreshes an expired session cookie server-side from the refresh cookie and sends
     * the new pair back as `Set-Cookie` (Hermes `gated_auth_middleware`, `_serve_refreshed`). Replaying the login's
     * cookies unchanged would make every request after the access cookie's 12 h lifetime another refresh, each with
     * an audit-log record, so the new values replace the stored ones. Only names already in the credential are
     * updated, and deletions (an empty value or `Max-Age=0`) are ignored: a dead session shows up as a 401 and goes
     * through the re-login. The write happens under the re-login lock and only while the stored credential is still
     * the one sent, so a re-login, a sign-out or another request's rotation that got there first is never undone.
     */
    private fun keepRotatedCookies(response: Response, sentToken: String?) {
        if (sentToken == null || !sentToken.startsWith(COOKIE_CREDENTIAL)) return
        val rotated = response.headers("Set-Cookie").mapNotNull { header ->
            val pair = header.substringBefore(';').trim()
            val value = pair.substringAfter('=', "").trim().removeSurrounding("\"")
            val deleted = header.split(';').drop(1).any { it.trim().equals("Max-Age=0", ignoreCase = true) }
            pair.takeIf { '=' in it && value.isNotEmpty() && !deleted }
        }.associateBy { it.substringBefore('=').trim() }
        if (rotated.isEmpty()) return
        val sent = sentToken.removePrefix(COOKIE_CREDENTIAL).split(';').map { it.trim() }.filter { it.isNotEmpty() }
        val merged = sent.map { pair -> rotated[pair.substringBefore('=').trim()] ?: pair }
        if (merged == sent) return
        lock.withLock {
            val stored = creds.originAndToken()
            if (stored.accessToken != sentToken) return
            val password = creds.password()
            // A sign-out or sign-in that raced the reads above must win: never write the old credentials back.
            if (creds.originAndToken() != stored) return
            creds.save(password, COOKIE_CREDENTIAL + merged.joinToString("; "), stored.origin)
        }
    }

    /** Credentials state at the time a re-login last failed with an auth error; null when none is latched. */
    private var failedLogin: Pair<String?, String?>? = null

    /**
     * Returns a token newer than [staleToken]: either one a concurrent caller just stored, or a fresh login
     * against [origin]. After an auth-level login failure, later callers fail fast until the stored token or
     * password changes, so a wrong password cannot fan out into a burst of logins that trips the rate limit.
     */
    private fun refreshToken(staleToken: String?, origin: HttpUrl): String = lock.withLock {
        val current = creds.accessToken()
        if (current != null && current != staleToken) return@withLock current
        val password = creds.password() ?: throw AuthException("No stored credentials")
        if (!cleartextReplayAllowed(origin)) {
            throw AuthException("Sign in again — automatic login is disabled over unencrypted http")
        }
        if (failedLogin == current to password) throw AuthException("Re-login previously failed; credentials unchanged")
        val storedOrigin = creds.origin() ?: throw AuthException("No stored credentials")
        val fresh = try {
            login(storedOrigin, settings().username, password)
        } catch (e: AuthException) {
            failedLogin = current to password
            throw e
        }
        failedLogin = null
        // A sign-out that raced the login must win: never write the old credentials back.
        if (creds.password() != password || creds.origin() != storedOrigin) throw AuthException("Signed out")
        creds.save(password, fresh, storedOrigin)
        fresh
    }

    /** [a] and [b] are the same server address, path included: each covers the other. */
    private fun sameAddress(a: HttpUrl, b: HttpUrl) = ServerUrl.covers(a, b) && ServerUrl.covers(b, a)

    /**
     * The stored credential on the request: a bearer token, or the sign-in cookies themselves ([COOKIE_CREDENTIAL])
     * for a server that takes no bearer made from a cookie (Hermes 1.0's Webapp address, see [HermesApi.loginBlocking]).
     */
    private fun Request.withBearer(token: String?): Request = when {
        token == null -> this
        token.startsWith(COOKIE_CREDENTIAL) -> newBuilder().header("Cookie", token.removePrefix(COOKIE_CREDENTIAL)).build()
        else -> newBuilder().header("Authorization", "Bearer $token").build()
    }

    companion object {
        /** Prefix of a stored credential that is a `Cookie` header value, not a bearer token. */
        const val COOKIE_CREDENTIAL = "cookie:"
    }
}
