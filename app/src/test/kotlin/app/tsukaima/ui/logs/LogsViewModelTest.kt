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

@OptIn(ExperimentalCoroutinesApi::class)
class LogsViewModelTest {
    private class FakeSource : LogsSource {
        val calls = mutableListOf<Triple<String, Int, String?>>()
        var result: Result<LogsDto> = Result.success(LogsDto("gateway", listOf("a\n", "b\n")))
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun logs(file: String, lines: Int, level: String?): Result<LogsDto> {
            calls += Triple(file, lines, level)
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
    fun logsErrorShowsDetail() = runTest {
        val src = FakeSource().apply { result = Result.failure(ApiException.fromResponse(400, """{"detail":"Unknown log file: 'x'"}""")) }
        val vm = vm(src)
        advanceUntilIdle()
        assertEquals("Couldn't load logs: Unknown log file: 'x'", vm.state.value.error)

        src.result = Result.failure(ApiException.fromResponse(502, "Bad Gateway"))
        vm.setLevel(LEVEL_WARN)
        advanceUntilIdle()
        assertEquals("Couldn't load logs: HTTP 502: Bad Gateway", vm.state.value.error)
    }

    @Test
    fun switchingFileRefetches() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        advanceUntilIdle()
        assertEquals(Triple("gateway", 300, null), src.calls.single())
        assertEquals("a\nb", vm.state.value.text)
        vm.setFile("agent")
        advanceUntilIdle()
        assertEquals(Triple("agent", 300, null), src.calls.last())
        assertEquals("agent", vm.state.value.file)
        assertEquals(2, src.calls.size)
    }

    @Test
    fun warnLevelMapsToWARNING() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        advanceUntilIdle()
        vm.setLevel("WARNING")
        advanceUntilIdle()
        assertEquals("WARNING", src.calls.last().third)
        vm.setLevel(null)
        advanceUntilIdle()
        assertNull(src.calls.last().third)
    }

    @Test
    fun `switching the level drops the old filter's lines even when the new fetch fails`() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        advanceUntilIdle()
        assertEquals(listOf("a\n", "b\n"), vm.state.value.lines)
        src.result = Result.failure(ApiException(502, "Bad Gateway"))
        vm.setLevel(LEVEL_WARN)
        advanceUntilIdle()
        assertEquals(LEVEL_WARN, vm.state.value.level)
        assertEquals(emptyList<String>(), vm.state.value.lines)
        assertTrue(vm.state.value.error != null)
    }

    @Test
    fun refreshSkippedWhileInFlight() = runTest {
        val src = FakeSource().apply { gate = CompletableDeferred() }
        val vm = vm(src)
        advanceUntilIdle()
        vm.refresh()
        vm.refresh()
        advanceUntilIdle()
        assertEquals(1, src.calls.size)
        assertTrue(vm.state.value.loading)
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals(false, vm.state.value.loading)
        vm.refresh()
        advanceUntilIdle()
        assertEquals(2, src.calls.size)
    }

    @Test
    fun errorKeepsPreviousLines() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        advanceUntilIdle()
        src.result = Result.failure(ApiException(400, "Unknown log file: bogus"))
        vm.refresh()
        advanceUntilIdle()
        assertEquals(listOf("a\n", "b\n"), vm.state.value.lines)
        assertEquals("Couldn't load logs: Unknown log file: bogus", vm.state.value.error)
        src.result = Result.success(LogsDto("gateway", listOf("c\n")))
        vm.refresh()
        advanceUntilIdle()
        assertNull(vm.state.value.error)
        assertEquals("c", vm.state.value.text)
    }

    /**
     * What [LogsContent] does with [logsPlaceholder]: `answered` latches once a fetch for the shown file and level is
     * back (not loading), and starts over when the file or level changes.
     */
    private class Pane(private val vm: LogsViewModel) {
        private var filter: Pair<String, String?>? = null
        private var answered = false

        fun caption(): String? {
            val s = vm.state.value
            if (s.file to s.level != filter) {
                filter = s.file to s.level
                answered = false
            }
            val shown = logsPlaceholder(s, answered)
            if (!s.loading) answered = true
            return shown
        }
    }

    @Test
    fun `an empty log says Loading until the first answer, then No log lines yet, also while a poll runs`() = runTest {
        val src = FakeSource().apply {
            result = Result.success(LogsDto("gateway", emptyList()))
            gate = CompletableDeferred()
        }
        val vm = vm(src)
        val pane = Pane(vm)
        runCurrent()
        assertEquals("Loading…", pane.caption())

        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("No log lines yet.", pane.caption())

        // The 5 s poll sets loading again underneath: a quiet log must not blink back to Loading.
        src.gate = CompletableDeferred()
        vm.refresh()
        runCurrent()
        assertTrue(vm.state.value.loading)
        assertEquals("No log lines yet.", pane.caption())
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("No log lines yet.", pane.caption())
    }

    @Test
    fun `a new level or file is Loading again until its own answer`() = runTest {
        val src = FakeSource().apply { result = Result.success(LogsDto("gateway", emptyList())) }
        val vm = vm(src)
        val pane = Pane(vm)
        advanceUntilIdle()
        assertEquals("No log lines yet.", pane.caption())

        src.gate = CompletableDeferred()
        vm.setLevel(LEVEL_WARN)
        assertEquals("Loading…", pane.caption())
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("No log lines yet.", pane.caption())

        src.gate = CompletableDeferred()
        vm.setFile("agent")
        assertEquals("Loading…", pane.caption())
        src.gate!!.complete(Unit)
        advanceUntilIdle()
        assertEquals("No log lines yet.", pane.caption())
    }

    @Test
    fun `lines or a failure show no placeholder`() = runTest {
        val src = FakeSource()
        val vm = vm(src)
        val pane = Pane(vm)
        advanceUntilIdle()
        assertNull(pane.caption())

        // A refresh in flight keeps the lines, so still no placeholder.
        src.gate = CompletableDeferred()
        vm.refresh()
        runCurrent()
        assertNull(pane.caption())
        src.gate!!.complete(Unit)
        advanceUntilIdle()

        // A failed fetch with no lines: the error caption says why, the pane adds neither Loading nor No lines.
        src.result = Result.failure(ApiException(502, "Bad Gateway"))
        vm.setLevel(LEVEL_WARN)
        advanceUntilIdle()
        assertFalse(vm.state.value.loading)
        assertTrue(vm.state.value.lines.isEmpty())
        assertNull(pane.caption())
    }

    @Test
    fun `the placeholder copy is exactly the decided text`() {
        assertEquals("Loading…", logsPlaceholder(LogsUiState(loading = true), answered = false))
        assertEquals("No log lines yet.", logsPlaceholder(LogsUiState(), answered = false))
        assertEquals("No log lines yet.", logsPlaceholder(LogsUiState(loading = true), answered = true))
        assertNull(logsPlaceholder(LogsUiState(lines = listOf("a\n")), answered = false))
        assertNull(logsPlaceholder(LogsUiState(error = "Couldn't load logs"), answered = true))
    }
}
