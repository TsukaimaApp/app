package app.tsukaima.domain

import org.junit.Assert.fail

/**
 * One row of a machine's transition table: in [from], [event] moves to [to] and asks for [effects], in order.
 * A refusal is a row whose [to] is its [from] with no effects. Rows mirror the `From --event--> To [effects]` lines
 * of the machine's KDoc (docs/state-machines.md).
 */
data class Row<S, E, F>(val from: S, val event: E, val to: S, val effects: List<F> = emptyList())

/** Runs every row through [next]; fails once, naming every row whose [Step] differs from the row. */
fun <S, E, F> assertTable(next: (S, E) -> Step<S, F>, rows: List<Row<S, E, F>>) {
    val wrong = rows.mapIndexedNotNull { i, row ->
        val got = next(row.from, row.event)
        if (got == Step(row.to, row.effects)) {
            null
        } else {
            "row $i: ${row.from} --${row.event}--> expected ${row.to} ${row.effects}, got ${got.state} ${got.effects}"
        }
    }
    if (wrong.isNotEmpty()) fail(wrong.joinToString("\n", prefix = "transition table mismatch:\n"))
}

/**
 * Fails unless every pair of [states] × [events] has a row (a transition or a declared refusal). Pairs are compared
 * by [stateKind] and [eventKind], so a data-class state such as `Sent(part, frame)` is covered by any row from a
 * `Sent`: pass `{ it::class }` there. Build [states] with a test-local exhaustive `when`, so a new state does not
 * compile until it has rows.
 */
fun <S, E, F> assertCovers(
    states: List<S>,
    events: List<E>,
    rows: List<Row<S, E, F>>,
    stateKind: (S) -> Any? = { it },
    eventKind: (E) -> Any? = { it },
) {
    val listed = rows.map { stateKind(it.from) to eventKind(it.event) }.toSet()
    val missing = states.flatMap { s -> events.map { e -> s to e } }
        .filter { (s, e) -> (stateKind(s) to eventKind(e)) !in listed }
    if (missing.isNotEmpty()) {
        fail(missing.joinToString("\n", prefix = "no row (transition or refusal) for:\n") { (s, e) -> "$s --$e-->" })
    }
}
