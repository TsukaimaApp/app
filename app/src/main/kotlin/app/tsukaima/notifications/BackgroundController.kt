package app.tsukaima.notifications

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import app.tsukaima.data.ConnectionControl

/**
 * Hands the live connection over between foreground and background (amended ruling 1):
 *
 * - [onForeground] (ON_START): back to foreground polling via [ConnectionControl.start], which keeps a
 *   connected socket. It never stops the service; [GatewayService] watches [inForeground] and stops itself.
 * - [onBackground] (ON_STOP): if [shouldHandOff] allows, the running connection switches to background
 *   polling (same socket, no disconnect), the service starts and [onHandOff] notifies open approvals. If the
 *   policy says no, or the service start is refused, the connection stops and [onQuiet] clears approvals.
 * - [onServiceEnded]: the service died while backgrounded: stop and go quiet, unless a newer hand-off
 *   ([generation]) has started since that service instance was started (a stale `onDestroy`).
 * - [reevaluate]: an input of [shouldHandOff] changed (a notification kind switched on or off). While in the
 *   background it stops a running hand-off the policy no longer allows ([stopService], then stop and go quiet), or
 *   hands off a quiet connection it now allows; in the foreground the next [onBackground] decides.
 *
 * All transitions run under one lock with the [inForeground] check, so a quick return to the app can never
 * be followed by a background stop. The policy is read off the lock (see [decide]); every [reevaluate] call bumps a
 * policy epoch first, and a read that began before the latest bump is read again before it is applied, so a decision
 * from inputs that have since changed (a live voice session that just ended, the last notification kind switched
 * off) can never hand off after a newer read said no.
 */
class BackgroundController(
    private val scope: CoroutineScope,
    private val connection: ConnectionControl,
    val inForeground: MutableStateFlow<Boolean>,
    private val shouldHandOff: suspend () -> Boolean,
    private val startService: () -> Boolean,
    private val stopService: () -> Unit,
    private val onHandOff: () -> Unit,
    private val onQuiet: () -> Unit,
) {
    private val lock = Any()

    /** Bumped by each hand-off before it starts the service; a service instance records the latest it saw. */
    @Volatile var generation = 0L
        private set

    /** True from a successful hand-off until the connection is stopped; guarded by [lock]. */
    private var handedOff = false

    /** Bumped by every [reevaluate] call (a policy input changed); guarded by [lock]. */
    private var policyEpoch = 0L

    fun onForeground() {
        synchronized(lock) {
            inForeground.value = true
            handedOff = false // the service stops itself; the connection is the foreground's again
            connection.start()
        }
    }

    /** Decides off the caller's thread (the policy may read the Keystore). */
    fun onBackground(): Job {
        synchronized(lock) { inForeground.value = false }
        return scope.launch {
            decide { handOff ->
                if (inForeground.value) return@decide // the user came back first: nothing to do
                if (handOff && handOffLocked()) return@decide
                goQuietLocked()
            }
        }
    }

    /**
     * Re-applies the policy in the background (see the class doc); a no-op in the foreground. The epoch is bumped
     * here, on the caller's thread right after the input changed, so a policy read already in flight is redone.
     */
    fun reevaluate(): Job {
        synchronized(lock) { policyEpoch++ }
        return scope.launch {
            if (inForeground.value) return@launch
            decide { handOff ->
                if (inForeground.value || handOff == handedOff) return@decide
                if (handOff) {
                    if (!handOffLocked()) goQuietLocked() // startBackground() also restarts a stopped connection
                } else {
                    generation++ // the ending service's onServiceEnded is now stale: this call already went quiet
                    stopService()
                    goQuietLocked()
                }
            }
        }
    }

    /**
     * Reads [shouldHandOff] off the lock (it may read the Keystore), then runs [apply] with the answer under the lock,
     * unless a [reevaluate] bumped the policy epoch meanwhile: then the answer may come from inputs that have changed
     * since, and the policy is read again. Each retry needs a newer input change, so the loop ends.
     */
    private suspend fun decide(apply: (Boolean) -> Unit) {
        while (true) {
            val epoch = synchronized(lock) { policyEpoch }
            val handOff = shouldHandOff()
            synchronized(lock) {
                if (epoch == policyEpoch) return apply(handOff)
            }
        }
    }

    private fun handOffLocked(): Boolean {
        generation++
        connection.startBackground()
        handedOff = startService()
        if (handedOff) onHandOff()
        return handedOff
    }

    private fun goQuietLocked() {
        handedOff = false
        connection.stop()
        onQuiet()
    }

    /** [startedGeneration] is the [generation] the ending service instance was last started for. */
    fun onServiceEnded(startedGeneration: Long) {
        synchronized(lock) {
            if (inForeground.value || startedGeneration != generation) return
            goQuietLocked()
        }
    }
}
