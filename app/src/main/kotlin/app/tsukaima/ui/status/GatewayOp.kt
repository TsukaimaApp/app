package app.tsukaima.ui.status

import app.tsukaima.data.api.StatusDto
import app.tsukaima.domain.Step

/** Which gateway button ran; [verb] goes into the "Couldn’t … the gateway" toast. */
internal enum class GatewayKind(val verb: String) { Start("start"), Stop("stop"), Restart("restart") }

/** Where the Status screen's gateway action stands. Anything but [Idle] is the screen's `busy`. */
internal sealed interface GatewayOpState {
    /** No action runs; the gateway buttons take taps. */
    data object Idle : GatewayOpState

    /** The [kind] request is on its way (a Restart first reads the status for the gateway's pid). */
    data class Calling(val kind: GatewayKind) : GatewayOpState

    /**
     * The server took the [kind] request and the status is polled until the gateway gets there. [polls] counts the
     * polls done, [beforePid] is the gateway's `gateway_pid` read at tap time (Restart only; null when unknown), and
     * [sawDown] is true once a reachable poll showed the gateway not `running`.
     */
    data class Polling(
        val kind: GatewayKind,
        val polls: Int,
        val beforePid: Long?,
        val sawDown: Boolean,
    ) : GatewayOpState
}

/** What happened to the gateway action. */
internal sealed interface GatewayOpEvent {
    /** A gateway button was tapped (Restart and Stop after their confirm dialog). */
    data class Tapped(val kind: GatewayKind) : GatewayOpEvent

    /** The request came back: [ok] when the server took it. [beforePid] is the pid read before it (Restart only). */
    data class Answered(val ok: Boolean, val beforePid: Long?) : GatewayOpEvent

    /**
     * A status poll finished. [status] is the status the app holds after it: the fresh one when [reachable], the
     * cached one otherwise, which says nothing new about the gateway.
     */
    data class Polled(val status: StatusDto?, val reachable: Boolean) : GatewayOpEvent

    /** The action's job ended without settling (cancelled with the screen, or it threw). */
    data object Abandoned : GatewayOpEvent
}

/** What [StatusViewModel] must do for the action. */
internal sealed interface GatewayOpEffect {
    /** Send the [kind] request (a Restart refreshes the status first and takes its pid); reports [GatewayOpEvent.Answered]. */
    data class Call(val kind: GatewayKind) : GatewayOpEffect

    /** Wait a poll interval, refresh the status and report [GatewayOpEvent.Polled]. */
    data object Poll : GatewayOpEffect
}

/**
 * A gateway action runs one at a time and stays busy until the polled status shows the gateway got where it was
 * sent, or until `maxPolls` polls. Start is done at `running`, Stop at `stopped`. A Restart reads `running` before
 * and after, so it is done only when a poll saw the gateway down and a later one sees it `running`, or when it is
 * `running` under a `gateway_pid` other than the one read at tap time (both known). The `gateway_updated_at`
 * heartbeat no longer counts: it moves while the old gateway still runs, which settled a Restart before the gateway
 * went down (sm-b26), and a null one never settled it at all (sm-b27). An unreachable poll keeps the cached status,
 * so it never counts as down.
 *
 * State machine: GatewayOp (docs/state-machines.md#gatewayop)
 *
 *     Idle --Tapped(kind)--> Calling(kind) [Call(kind)]
 *     Calling(kind) --Answered(ok, beforePid)--> Polling(kind, 0, beforePid, no down) [Poll]
 *     Calling --Answered(refused)--> Idle
 *     Calling --Abandoned--> Idle
 *     Polling(Start) --Polled(`running`)--> Idle
 *     Polling(Stop) --Polled(`stopped`)--> Idle
 *     Polling(Restart, down seen) --Polled(`running`)--> Idle
 *     Polling(Restart) --Polled(`running`, pid known and not beforePid, beforePid known)--> Idle
 *     Polling --Polled(not done), polls + 1 reaches maxPolls--> Idle
 *     Polling --Polled(not done)--> Polling(polls + 1, down seen if reachable and not `running`) [Poll]
 *     Polling --Abandoned--> Idle
 *     Refused: Tapped in Calling and Polling (the duplicate tap); Answered outside Calling; Polled outside Polling;
 *       Abandoned in Idle.
 *     Threading: the holder, [StatusViewModel], runs in viewModelScope on Main, single-threaded; fields unguarded.
 *
 * Running out of polls is silent, as before: the action's toast is only for a refused request. `maxPolls` is at
 * least 1.
 */
internal object GatewayOp {
    fun next(state: GatewayOpState, event: GatewayOpEvent, maxPolls: Int): Step<GatewayOpState, GatewayOpEffect> =
        when (state) {
            GatewayOpState.Idle -> when (event) {
                is GatewayOpEvent.Tapped -> Step(GatewayOpState.Calling(event.kind), listOf(GatewayOpEffect.Call(event.kind)))
                else -> Step(state)
            }
            is GatewayOpState.Calling -> when (event) {
                is GatewayOpEvent.Answered -> if (event.ok) {
                    Step(
                        GatewayOpState.Polling(state.kind, polls = 0, beforePid = event.beforePid, sawDown = false),
                        listOf(GatewayOpEffect.Poll),
                    )
                } else {
                    Step(GatewayOpState.Idle)
                }
                GatewayOpEvent.Abandoned -> Step(GatewayOpState.Idle)
                else -> Step(state)
            }
            is GatewayOpState.Polling -> when (event) {
                is GatewayOpEvent.Polled -> polled(state, event, maxPolls)
                GatewayOpEvent.Abandoned -> Step(GatewayOpState.Idle)
                else -> Step(state)
            }
        }

    private fun polled(
        state: GatewayOpState.Polling,
        event: GatewayOpEvent.Polled,
        maxPolls: Int,
    ): Step<GatewayOpState, GatewayOpEffect> {
        val gateway = event.status?.gatewayState
        val polls = state.polls + 1
        val sawDown = state.sawDown || (event.reachable && event.status != null && gateway != RUNNING)
        val done = when (state.kind) {
            GatewayKind.Start -> gateway == RUNNING
            GatewayKind.Stop -> gateway == STOPPED
            GatewayKind.Restart -> gateway == RUNNING && (sawDown || newPid(state.beforePid, event.status?.gatewayPid))
        }
        return when {
            done || polls >= maxPolls -> Step(GatewayOpState.Idle)
            else -> Step(state.copy(polls = polls, sawDown = sawDown), listOf(GatewayOpEffect.Poll))
        }
    }

    /** A different gateway process; a pid unknown on either side proves nothing. */
    private fun newPid(before: Long?, now: Long?): Boolean = before != null && now != null && before != now

    private const val RUNNING = "running"
    private const val STOPPED = "stopped"
}
