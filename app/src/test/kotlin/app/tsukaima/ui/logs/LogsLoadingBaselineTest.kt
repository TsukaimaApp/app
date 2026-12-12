package app.tsukaima.ui.logs

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import app.tsukaima.data.api.ApiException
import app.tsukaima.data.api.LogsDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Baseline for the Logs screen's loading and empty encoding ([LogsViewModel], [LogsUiState]), pinned before the
 * 'Loading…' and 'No log lines yet.' captions (D8, from r1-states-12) are added.
 *
 * Today the screen cannot tell "fetching" from "the log is empty": both are `lines` empty with no `error`. Only
 * [LogsUiState.loading] differs, and LogsScreen never reads it. In detail:
 *
 * - before the first fetch answers, the state is [LogsUiState] with `loading = true` and nothing else set;
 * - a fetch that answers with no lines leaves exactly the default [LogsUiState] (`loading` false again);
 * - a failed first fetch has no lines and the error text, and is not loading;
 * - a periodic [LogsViewModel.refresh] keeps the lines on screen while it runs (`loading` true underneath);
 * - a filter change empties the lines at once and is loading until the new fetch answers, and a new filter with no
 *   lines ends in the same state as an empty log under that filter.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LogsLoadingBaselineTest {
    private class FakeSource : LogsSource {
        var calls = 0
        var result: Result<LogsDto> = Result.success(LogsDto("gateway", emptyList()))

        /** While set, a fetch waits here: the request is in flight. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun logs(file: String, lines: Int, level: String?): Result<LogsDto> {
            calls++
            gate?.await()
            return result
        }
    }

    private val created = mutableListOf<LogsViewModel>()

    @Before fun setUp() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() {
        runBlocking { created.forEach { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() } }
        Dispatchers.resetMain()
    }

    private fun vm(src: LogsSource) = LogsViewModel(src).also { created += it }

    @Test
    fun `before the first fetch answers the state is the default one with only loading set`() = runTest {
        val src = FakeSource().apply { gate = CompletableDeferred() }
        val vm = vm(src)
        runCurrent()
        assertEquals(1, src.calls)
        assertEquals(LogsUiState(loading = true), vm.state.value)
        assertEquals("", vm.state.value.text)
        // Let the fetch finish: tearDown's cancelAndJoin cannot resume a fetch parked on the gate once runTest ends.
        src.gate!!.complete(Unit)
        advanceUntilIdle()
    }

    @Test
    fun `a first fetch with no lines leaves exactly the default state, the same lines and error as while loading`() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        advanceUntilIdle()
        assertEquals(LogsUiState(), vm.state.value)
        assertEquals("", vm.state.value.text)
        // Empty and still loading differ only in the flag the screen does not read.
        val whileLoading = LogsUiState(loading = true)
        assertEquals(whileLoading.lines, vm.state.value.lines)
        assertEquals(whileLoading.error, vm.state.value.error)
    }

    @Test
    fun `a failed first fetch has no lines and the error, and is not loading`() = runTest {
        val src = FakeSource().apply { result = Result.failure(ApiException(502, "Bad Gateway")) }
        val vm = vm(src)
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue(s.lines.isEmpty())
        assertEquals("Couldn't load logs: Bad Gateway", s.error)
        assertFalse(s.loading)
    }

    @Test
    fun `a periodic refresh keeps the shown lines while it is in flight`() = runTest {
        val src = FakeSource().apply { result = Result.success(LogsDto("gateway", listOf("a\n", "b\n"))) }
        val vm = vm(src)
        advanceUntilIdle()
        src.gate = CompletableDeferred()
        vm.refresh()
        runCurrent()
        assertTrue(vm.state.value.loading)
        assertEquals(listOf("a\n", "b\n"), vm.state.value.lines)
        assertNull(vm.state.value.error)

        src.result = Result.success(LogsDto("gateway", emptyList()))
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        // A poll that answers with no lines empties the screen: an empty log replaces the old lines.
        assertEquals(LogsUiState(), vm.state.value)
    }

    @Test
    fun `a filter change empties the lines at once and is loading until the new fetch answers`() = runTest {
        val src = FakeSource().apply { result = Result.success(LogsDto("gateway", listOf("a\n"))) }
        val vm = vm(src)
        advanceUntilIdle()
        src.gate = CompletableDeferred()
        vm.setLevel(LEVEL_WARN)
        // Synchronous: the lines go and loading is set before the new fetch even runs.
        assertEquals(LogsUiState(level = LEVEL_WARN, loading = true), vm.state.value)

        src.result = Result.success(LogsDto("gateway", emptyList()))
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(LogsUiState(level = LEVEL_WARN), vm.state.value)
    }

    @Test
    fun `switching the file to one with no lines looks like the file before it loaded`() = runTest {
        val src = FakeSource().apply { result = Result.success(LogsDto("gateway", listOf("a\n"))) }
        val vm = vm(src)
        advanceUntilIdle()
        src.gate = CompletableDeferred()
        vm.setFile("agent")
        runCurrent()
        val loading = vm.state.value
        assertEquals(LogsUiState(file = "agent", loading = true), loading)

        src.result = Result.success(LogsDto("agent", emptyList()))
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        val empty = vm.state.value
        assertEquals(LogsUiState(file = "agent"), empty)
        assertEquals(loading.lines, empty.lines)
        assertEquals(loading.error, empty.error)
        assertEquals(loading.text, empty.text)
    }
}
