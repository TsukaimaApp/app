package app.tsukaima.ui.drawer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import app.tsukaima.data.SessionsSource
import app.tsukaima.data.api.SessionDto
import app.tsukaima.data.prefs.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DrawerViewModelTest {
    private class FakeSessions(var list: List<SessionDto>) : SessionsSource {
        val calls = mutableListOf<String>()
        var failLoads = false
        override suspend fun sessions(): Result<List<SessionDto>> {
            calls += "sessions"
            return if (failLoads) Result.failure(java.io.IOException("down")) else Result.success(list)
        }
        override suspend fun rename(id: String, title: String): Result<Unit> {
            calls += "rename:$id:$title"
            return Result.success(Unit)
        }
        override suspend fun archive(id: String, archived: Boolean): Result<Unit> {
            calls += "archive:$id:$archived"
            return Result.success(Unit)
        }
        override suspend fun delete(id: String): Result<Unit> {
            calls += "delete:$id"
            return Result.success(Unit)
        }
        var hits: List<SessionDto> = emptyList()
        var failSearch = false
        override suspend fun search(query: String): Result<List<SessionDto>> {
            calls += "search:$query"
            return if (failSearch) Result.failure(java.io.IOException("down")) else Result.success(hits)
        }
    }

    private val sessions = listOf(
        SessionDto(id = "a", title = "Fix the cron job", preview = "backup failing", profileName = "default"),
        SessionDto(id = "b", title = "Summarize server logs", profile = "ops"),
        SessionDto(id = "c", title = "Paper triage", preview = "arXiv LIST", profileName = "research"),
        SessionDto(id = "d", title = "Old migration notes", profile = "ops", archived = true),
        SessionDto(id = "e", title = "Untitled", archived = true),
        SessionDto(id = "f", title = "Dataset licence check"),
        SessionDto(id = "cron_j1_20261020_150205", title = "backup · Oct 20 15:02", source = "cron", profileName = "default"),
        SessionDto(id = "cron_j1_20261019_150205", title = "backup · Oct 19 15:02", source = "cron", archived = true),
    )

    private val settings = MutableStateFlow<Settings?>(Settings(serverUrl = "http://hermes:9119", onboarded = true))

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun vm(list: List<SessionDto> = sessions) = DrawerViewModel(FakeSessions(list), settings)

    @Test
    fun cronRunsAreListedApartAndCollapsedByDefault() = runTest {
        val vm = vm()
        val state = vm.state.value
        assertFalse(state.showCron)
        assertEquals(listOf("cron_j1_20261020_150205"), state.cron.map { it.id })
        assertEquals(1, state.cronCount) // the archived run counts under Archived, not here
        assertTrue(state.grouped.values.flatten().none { it.isCron })
        assertTrue(state.archived.any { it.isCron })

        vm.setShowCron(true)
        assertTrue(vm.state.value.showCron)
        vm.setQuery("Oct 20")
        assertEquals(listOf("cron_j1_20261020_150205"), vm.state.value.cron.map { it.id })
        vm.setQuery("nothing-here")
        assertTrue(vm.state.value.cron.isEmpty())
        assertEquals("the count ignores the query", 1, vm.state.value.cronCount)
    }

    @Test
    fun groupsByProfileExcludingArchived() = runTest {
        val state = vm().state.value
        assertFalse(state.loading)
        assertEquals(
            mapOf(
                "default" to listOf("a", "f"),
                "ops" to listOf("b"),
                "research" to listOf("c"),
            ),
            state.grouped.mapValues { (_, v) -> v.map { it.id } },
        )
        // The default profile always leads; the rest keep server order.
        assertEquals(listOf("default", "ops", "research"), state.grouped.keys.toList())
    }

    @Test
    fun searchFailureIsShownAndClearedByTheNextQuery() = runTest {
        val fake = FakeSessions(sessions).apply { failSearch = true }
        val vm = DrawerViewModel(fake, settings)
        advanceUntilIdle()
        vm.setQuery("cron")
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue("not stuck on Searching…", s.searchFailed)
        assertFalse(s.searching)
        assertNull(s.searchResults)

        fake.failSearch = false
        fake.hits = sessions.take(1)
        vm.setQuery("cron job")
        assertFalse(vm.state.value.searchFailed)
        advanceUntilIdle()
        assertEquals(listOf("a"), vm.state.value.searchResults?.map { it.id })
    }

    @Test
    fun queryFiltersTitleAndPreviewCaseInsensitive() = runTest {
        val vm = vm()
        vm.setQuery("CRON")
        assertEquals(listOf("a"), vm.state.value.grouped.values.flatten().map { it.id })
        vm.setQuery("arxiv")
        assertEquals(listOf("c"), vm.state.value.grouped.values.flatten().map { it.id })
        vm.setQuery("  ")
        assertEquals(4, vm.state.value.grouped.values.flatten().size)
    }

    @Test
    fun archivedCountMatches() = runTest {
        val vm = vm()
        assertEquals("two archived chats plus one archived cron run", 3, vm.state.value.archivedCount)
        vm.setShowArchived(true)
        assertEquals(listOf("d", "e", "cron_j1_20261019_150205"), vm.state.value.archived.map { it.id })
    }

    @Test
    fun ageLabelFormats() {
        val now = 1_800_000_000_000L
        val nowSec = now / 1000.0
        assertEquals("1m", ageLabel(nowSec - 90, now))
        assertEquals("1h", ageLabel(nowSec - 3700, now))
        assertEquals("2d", ageLabel(nowSec - 2 * 86_400, now))
        assertEquals("now", ageLabel(nowSec - 20, now))
        assertEquals("", ageLabel(null, now))
    }

    @Test
    fun mutationsRefreshAfterwards() = runTest {
        val fake = FakeSessions(sessions)
        val vm = DrawerViewModel(fake, settings)
        fake.calls.clear()
        vm.rename("a", "New title")
        vm.archive("b", true)
        vm.delete("c")
        assertEquals(
            listOf("rename:a:New title", "sessions", "archive:b:true", "sessions", "delete:c", "sessions"),
            fake.calls,
        )
    }

    @Test
    fun aMutationThatEndsAfterAServerSwitchLoadsNothingAfterwards() = runTest {
        val renamed = CompletableDeferred<Result<Unit>>()
        val fake = FakeSessions(sessions)
        val source = object : SessionsSource by fake {
            override suspend fun rename(id: String, title: String): Result<Unit> = renamed.await()
        }
        val vm = DrawerViewModel(source, settings)
        vm.rename("a", "New title")
        settings.value = settings.value!!.copy(serverUrl = "http://other:9119")
        advanceUntilIdle()
        fake.calls.clear()

        renamed.complete(Result.success(Unit))
        advanceUntilIdle()
        assertEquals("the new server's load already ran; no second one", emptyList<String>(), fake.calls)
    }

    @Test
    fun aMutationsReloadIsSupersededByANewerRefresh() = runTest {
        var gate: CompletableDeferred<Unit>? = null
        val fake = FakeSessions(sessions)
        val source = object : SessionsSource by fake {
            override suspend fun sessionsPage(chats: Int): Result<app.tsukaima.data.api.DrawerSessions> {
                val list = fake.list // what the server held when asked
                gate?.await()
                return Result.success(app.tsukaima.data.api.DrawerSessions(list, more = false))
            }
        }
        val vm = DrawerViewModel(source, settings)
        val stale = CompletableDeferred<Unit>()
        gate = stale
        fake.list = sessions.take(1)
        vm.rename("a", "New title") // its reload now waits on the stale answer
        gate = null
        fake.list = sessions.take(2)
        vm.refresh()
        assertEquals(listOf("a", "b"), vm.state.value.sessions.map { it.id })

        stale.complete(Unit)
        advanceUntilIdle()
        assertEquals("the older load never lands over the newer one", listOf("a", "b"), vm.state.value.sessions.map { it.id })
    }

    @Test
    fun deletingOpenSessionReportsNavigation() = runTest {
        val vm = vm()
        val removed = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.openSessionRemoved.collect { removed += it } }
        vm.select("a")
        vm.delete("b") // not the open one
        vm.archive("c", archived = false) // unarchiving never removes
        assertEquals(emptyList<String>(), removed)
        vm.delete("a")
        assertEquals(listOf("a"), removed)
        vm.select("f")
        vm.archive("f", archived = true)
        assertEquals(listOf("a", "f"), removed)
    }

    @Test
    fun repeatedLoadFailuresToastOnce() = runTest {
        val fake = FakeSessions(sessions).apply { failLoads = true }
        var reachable = true
        val vm = DrawerViewModel(fake, settings, isReachable = { reachable })
        val toasts = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.errors.collect { toasts += it } }
        // The init load failed before collection started; the Channel buffered its one toast.
        vm.refresh()
        vm.refresh()
        assertEquals(listOf("Couldn't load sessions"), toasts)

        fake.failLoads = false
        vm.refresh() // success resets
        fake.failLoads = true
        vm.refresh()
        vm.refresh()
        assertEquals(2, toasts.size)

        // Never while Hermes is unreachable: the status line already says so.
        fake.failLoads = false
        vm.refresh()
        reachable = false
        fake.failLoads = true
        vm.refresh()
        assertEquals(2, toasts.size)

        // Mutation failures always toast.
        val failing = object : SessionsSource by fake {
            override suspend fun delete(id: String): Result<Unit> = Result.failure(java.io.IOException("x"))
        }
        val vm2 = DrawerViewModel(failing, settings, isReachable = { false })
        val toasts2 = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm2.errors.collect { toasts2 += it } }
        vm2.delete("a")
        vm2.delete("a")
        assertEquals(listOf("Couldn't delete the session", "Couldn't delete the session"), toasts2)
    }

    // ---- v0.5.0: server search and live refresh ---------------------------------------------------------------

    @Test
    fun searchIsDebouncedAndNeedsTwoCharacters() = runTest {
        val repo = FakeSessions(sessions).apply { hits = listOf(SessionDto(id = "z", snippet = ">>>cron<<< failed")) }
        val vm = DrawerViewModel(repo, settings)
        vm.setQuery("c")
        advanceTimeBy(1_000)
        assertFalse(vm.state.value.searchActive)
        assertFalse(repo.calls.any { it.startsWith("search") })

        vm.setQuery("cr")
        vm.setQuery("cro")
        advanceTimeBy(299)
        assertFalse("still inside the 300 ms debounce", repo.calls.any { it.startsWith("search") })
        vm.setQuery("cron")
        advanceTimeBy(301)
        assertEquals(listOf("search:cron"), repo.calls.filter { it.startsWith("search") })
        val s = vm.state.value
        assertTrue(s.searchActive)
        assertEquals(listOf("z"), s.searchResults?.map { it.id })
        assertEquals("cron failed", s.searchResults!!.single().searchTitle)

        vm.setQuery("")
        assertFalse(vm.state.value.searchActive)
        assertNull(vm.state.value.searchResults)
        advanceTimeBy(1_000)
        assertEquals(1, repo.calls.count { it.startsWith("search") })
    }

    @Test
    fun sessionsChangedRefreshesOnlyWhileVisible() = runTest {
        val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val repo = FakeSessions(sessions)
        val vm = DrawerViewModel(repo, settings, changes = changes)
        val loads = { repo.calls.count { it == "sessions" } }
        val initial = loads()

        changes.emit(Unit)
        advanceTimeBy(2_000)
        assertEquals("hidden: ignored", initial, loads())

        vm.setVisible(true)
        changes.emit(Unit)
        advanceTimeBy(500)
        changes.emit(Unit)
        advanceTimeBy(999)
        assertEquals("debounced", initial, loads())
        advanceTimeBy(2)
        assertEquals("one refresh for the burst", initial + 1, loads())

        changes.emit(Unit)
        vm.setVisible(false) // closed before the debounce fired
        advanceTimeBy(2_000)
        assertEquals(initial + 1, loads())
    }

    @Test
    fun deleteReportsTheDeletedIdOnlyOnSuccess() = runTest {
        val deleted = mutableListOf<String>()
        val vm = DrawerViewModel(FakeSessions(sessions), settings, onDeleted = { deleted += it })
        vm.delete("b")
        val failing = object : SessionsSource by FakeSessions(sessions) {
            override suspend fun delete(id: String): Result<Unit> = Result.failure(java.io.IOException("x"))
        }
        DrawerViewModel(failing, settings, onDeleted = { deleted += it }).delete("c")
        assertEquals(listOf("b"), deleted)
    }

    @Test
    fun pinnedChatsLeadInTheirOwnSectionAndPinGoesToTheServer() = runTest {
        val fake = FakeSessions(sessions.map { if (it.id == "c") it.copy(pinned = true) else it } + SessionDto(id = "g", title = "pinned but archived", pinned = true, archived = true))
        val pins = mutableListOf<String>()
        val source = object : SessionsSource by fake {
            override suspend fun pin(id: String, pinned: Boolean): Result<Unit> {
                pins += "$id:$pinned"
                return Result.success(Unit)
            }
        }
        val vm = DrawerViewModel(source, settings)
        assertEquals(listOf("c"), vm.state.value.pinned.map { it.id })
        assertTrue("not listed twice", vm.state.value.grouped.values.flatten().none { it.id == "c" })
        vm.pin("a", true)
        vm.pin("c", false)
        assertEquals(listOf("a:true", "c:false"), pins)
    }

    @Test
    fun showOlderChatsAsksForOneMorePageAndKeepsThatLengthOnRefresh() = runTest {
        val asked = mutableListOf<Int>()
        val source = object : SessionsSource by FakeSessions(sessions) {
            override suspend fun sessionsPage(chats: Int): Result<app.tsukaima.data.api.DrawerSessions> {
                asked += chats
                return Result.success(app.tsukaima.data.api.DrawerSessions(sessions, more = chats < 200))
            }
        }
        val vm = DrawerViewModel(source, settings)
        assertEquals(listOf(PAGE), asked)
        assertTrue(vm.state.value.hasMore)
        vm.loadMore()
        assertEquals(listOf(PAGE, 2 * PAGE), asked)
        assertFalse(vm.state.value.hasMore)
        assertFalse(vm.state.value.loadingMore)
        vm.loadMore()
        vm.refresh()
        assertEquals("nothing more to ask for; a refresh re-reads the same length", listOf(PAGE, 2 * PAGE, 2 * PAGE), asked)
    }

    @Test
    fun aFailedShowOlderChatsGivesItsPageBackSoRefreshesAskForTheOldLength() = runTest {
        val asked = mutableListOf<Int>()
        var fail = false
        val source = object : SessionsSource by FakeSessions(sessions) {
            override suspend fun sessionsPage(chats: Int): Result<app.tsukaima.data.api.DrawerSessions> {
                asked += chats
                return if (fail) Result.failure(java.io.IOException("down")) else Result.success(app.tsukaima.data.api.DrawerSessions(sessions, more = true))
            }
        }
        val vm = DrawerViewModel(source, settings)
        fail = true
        vm.loadMore()
        assertFalse(vm.state.value.loadingMore)
        assertTrue("the button stays for another try", vm.state.value.hasMore)
        vm.refresh()
        assertEquals(listOf(PAGE, 2 * PAGE, PAGE), asked)

        fail = false
        vm.loadMore()
        assertEquals("the retry asks for one page more, not two", listOf(PAGE, 2 * PAGE, PAGE, 2 * PAGE), asked)
    }

    @Test
    fun aServerSwitchDropsTheOldServersQueryHitsAndPendingSearch() = runTest {
        val repo = FakeSessions(sessions).apply { hits = sessions.take(1) }
        val vm = DrawerViewModel(repo, settings)
        vm.setQuery("cron")
        advanceUntilIdle()
        assertEquals(listOf("a"), vm.state.value.searchResults?.map { it.id })

        vm.setQuery("backup") // still inside the debounce when the server changes
        settings.value = settings.value!!.copy(serverUrl = "http://other:9119")
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals("", s.query)
        assertNull(s.searchResults)
        assertFalse(s.searching)
        assertFalse("the old query never reaches the new server", repo.calls.contains("search:backup"))
    }

    @Test
    fun aRenameRefusalToastsTheServersReason() = runTest {
        val refusal = app.tsukaima.data.api.ApiException.fromResponse(400, """{"detail":"Title 'Notes' is already in use by session s2"}""")
        val source = object : SessionsSource by FakeSessions(sessions) {
            override suspend fun rename(id: String, title: String): Result<Unit> =
                if (title == "Notes") Result.failure(refusal) else Result.failure(java.io.IOException("timeout"))
        }
        val vm = DrawerViewModel(source, settings)
        val toasts = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.errors.collect { toasts += it } }
        vm.rename("a", "Notes")
        vm.rename("a", "Anything")
        assertEquals(
            listOf("Couldn't rename the session: Title 'Notes' is already in use by session s2", "Couldn't rename the session"),
            toasts,
        )
    }

    @Test
    fun theMenuUsesTheListRowOverASearchHitSoAPinnedChatOffersUnpin() {
        val pinned = SessionDto(id = "c", title = "Paper triage", pinned = true)
        val hit = SessionDto(id = "c", title = "Paper triage") // search rows carry no `pinned`
        val onlyFound = SessionDto(id = "z", title = "Older chat")
        val state = DrawerUiState(sessions = listOf(pinned), query = "paper", searchResults = listOf(hit, onlyFound))
        assertTrue(state.byId.getValue("c").pinned)
        assertEquals("a hit outside the loaded list still has a menu", onlyFound, state.byId["z"])
    }

    @Test
    fun aChatRowSaysWhereItCameFromAndWhenItWasLastUsed() {
        val now = 1_000_000_000L * 1000
        val telegram = SessionDto(id = "t", source = "telegram", startedAt = now / 1000.0 - 86_400 * 3, lastActive = now / 1000.0 - 7_200)
        assertEquals("Telegram · 2h", chatMeta(telegram, now))
        assertEquals("3d", chatMeta(telegram.copy(source = "tsukaima", lastActive = null), now))
        assertEquals("TUI", SessionDto(id = "x", source = "tui").sourceLabel)
        assertEquals("API", SessionDto(id = "x", source = "api_server").sourceLabel)
        assertNull(SessionDto(id = "x", source = "cron").sourceLabel)
        assertNull(SessionDto(id = "x").sourceLabel)
    }

    @Test
    fun sessionFlagsAreReadAsBooleansOrAsTheDatabasesNumbers() {
        fun row(json: String) = app.tsukaima.data.api.HermesJson.decodeFromString(SessionDto.serializer(), json)
        assertTrue(row("""{"id":"a","pinned":true,"is_active":true}""").let { it.pinned && it.isActive })
        assertTrue(row("""{"id":"a","pinned":1,"is_active":1}""").let { it.pinned && it.isActive })
        assertFalse(row("""{"id":"a","pinned":0,"is_active":null}""").let { it.pinned || it.isActive })
        assertFalse(row("""{"id":"a"}""").pinned)
    }
}
