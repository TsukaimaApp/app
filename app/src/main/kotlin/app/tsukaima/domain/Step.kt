package app.tsukaima.domain

/**
 * The result of one transition of an explicit state machine: the [state] it moves to and the [effects] its holder
 * must run, in list order, after publishing [state]. The machine itself stays pure (`object <Name>` with
 * `fun next(state, event, …): Step<State, Effect>`); only the holder does IO, launches jobs or posts.
 *
 * The same state with no effects means the event was ignored or refused in that state. Every refusal is listed in
 * the machine's KDoc table, so "nothing happened" is always a decision and never an accident.
 *
 * See docs/state-machines.md for the convention and the catalogue of machines.
 */
data class Step<S, E>(val state: S, val effects: List<E> = emptyList())
