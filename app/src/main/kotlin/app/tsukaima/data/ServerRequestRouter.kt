package app.tsukaima.data

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import app.tsukaima.data.gateway.Frame
import app.tsukaima.data.gateway.RpcTransport
import app.tsukaima.domain.chat.ClarifyAnswers

/**
 * Decides, for each server→client request, whether the app's screens see it. The client advertises
 * `server_requests: true`, so the agent waits for an answer to every request it sends us; a dropped one
 * would block it for the request's whole deadline (clarify: 300 s). So only `approval`, `clarify` and the
 * masked prompts ([SECRET_METHODS]: `sudo`, `secret`, `vault.unlock_prompt`, `vault.code`, `vault.save_login`) are
 * forwarded to subscribers (chat and notifications answer them; `""` declines a masked prompt). The vault code and
 * save-login prompts must never be declined with [NOT_SHOWN_CODE]: with the phone as the only client Hermes settles
 * such a decline with a `{"success":false}` refusal JSON, which the browser tool would type in as the one-time code.
 * Everything else is answered here at once:
 *
 * - `clarify` with no askable question: cancelled with `{}` (no `answers` = cancel all), as the TUI does.
 * - Window-owned and Desktop-only bridges (`preview.*`, `theme.*`, `device.*`, `terminal.read`, `window.read`, `tour`,
 *   `setup_beat`): declined with [NOT_SHOWN_CODE], the code by which a client says no window of it shows the session.
 *   On Hermes 0.23 a decline does not settle the request while another attached client (a desktop window) may still
 *   answer it; a [METHOD_NOT_FOUND] would win that race and cancel the Desktop's theme picker or onboarding card. On
 *   Hermes 1.0 the first answer of any kind settles it (staying silent there is a separate, open trade-off).
 * - Anything else (unknown methods): a JSON-RPC "method not found" error.
 *
 * It also records requests the server withdrew (`request.cancel`, `approval.cancelled`) in [closed], shared
 * by chat and notifications so a withdrawn request replayed later is never shown again. Thread-safe.
 */
class ServerRequestRouter(
    private val transport: RpcTransport,
    val closed: RecentIds = RecentIds(),
    private val logger: (String, Throwable?) -> Unit = { _, _ -> },
) {
    /** Server-request id by the approval's `request_id`, for `approval.cancelled` (which names the latter). */
    private val srqByRequestId = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > CAPACITY
    }

    /** Returns true when [req] must be forwarded to subscribers (approvals, questions, masked prompts); otherwise it was answered here. */
    fun route(req: Frame.ServerRequest): Boolean {
        val method = req.method
        val sent = when {
            method == APPROVAL -> {
                req.params.string("request_id")?.let { synchronized(srqByRequestId) { srqByRequestId[it] = req.id } }
                return true
            }
            method == CLARIFY -> {
                if (ClarifyAnswers.questions(req.params).isNotEmpty()) return true
                transport.respond(req.id, JsonObject(emptyMap()))
            }
            method in SECRET_METHODS -> return true
            WINDOW_OWNED_PREFIXES.any(method::startsWith) || method in WINDOW_OWNED ->
                transport.respondError(req.id, NOT_SHOWN_CODE, NOT_SHOWN_MESSAGE)
            else -> transport.respondError(req.id, METHOD_NOT_FOUND, UNSUPPORTED_MESSAGE)
        }
        if (!sent) logger("gateway: answer to '$method' ${req.id} not sent (no live socket)", null)
        return false
    }

    /** Records withdrawn requests from gateway events; every other event is ignored. */
    fun onEvent(ev: Frame.Event) {
        when (ev.type) {
            "request.cancel" -> ev.payload.string("id")?.let(closed::add)
            "approval.cancelled" -> (ev.payload["request_ids"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .mapNotNull { synchronized(srqByRequestId) { srqByRequestId.remove(it) } }
                .forEach { closed.add(it) }
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull?.takeIf { it.isNotBlank() }

    companion object {
        /** `NOT_SHOWN_CODE` in tui_gateway/server_requests.py: "no window of this client shows the session". */
        const val NOT_SHOWN_CODE = 4404

        /** JSON-RPC 2.0 "method not found". */
        const val METHOD_NOT_FOUND = -32601

        const val UNSUPPORTED_MESSAGE = "not supported on mobile"
        const val NOT_SHOWN_MESSAGE = "Tsukaima (mobile) cannot show previews, terminals, windows, tours or Desktop-only cards"

        private const val APPROVAL = "approval"
        private const val CLARIFY = "clarify"
        private const val CAPACITY = 64

        /**
         * Masked one-string prompts: the reply is `{"value": "<string>"}`, `""` = skipped / declined
         * (`vault.save_login`'s value is a JSON string `{"identifier":…,"password":…}`).
         */
        val SECRET_METHODS = setOf("sudo", "secret", "vault.unlock_prompt", "vault.code", "vault.save_login")
        private val WINDOW_OWNED = setOf("terminal.read", "window.read", "tour", "setup_beat")
        private val WINDOW_OWNED_PREFIXES = listOf("preview.", "theme.", "device.")
    }
}
