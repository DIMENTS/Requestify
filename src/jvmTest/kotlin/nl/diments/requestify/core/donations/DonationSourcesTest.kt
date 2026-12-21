package nl.diments.requestify.core.donations

import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.storage.inCallerSaveContext
import nl.diments.requestify.core.settings.DonationSourceKind
import nl.diments.requestify.core.settings.Settings
import nl.diments.requestify.core.settings.SettingsStore
import nl.diments.requestify.core.storage.JsonFileStore

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalPathApi::class)
class DonationSourcesTest {
    private lateinit var dir: Path

    @BeforeTest fun setUp() { dir = createTempDirectory("requestify-sources") }
    @AfterTest fun tearDown() { dir.deleteRecursively() }

    private class Fake(val kind: DonationSourceKind, val log: MutableList<String>) : DonationSource {
        override val health = MutableStateFlow(DonationHealth(kind))
        override fun start() {
            log += "start ${kind.name}"
            health.value = DonationHealth(kind, DonationStatus.Connected)
        }
        override fun stop() {
            log += "stop ${kind.name}"
            health.value = DonationHealth(kind, DonationStatus.Off)
        }
    }

    private fun settings() = SettingsStore(JsonFileStore(dir.resolve("settings.json"), Settings.serializer()) { Settings() }, inCallerSaveContext())

    private fun SettingsStore.choose(kind: DonationSourceKind) = tryUpdate { it.copy(donations = it.donations.copy(source = kind)) }

    @Test
    fun runsOnlyTheChosenSource() = runTest {
        val log = mutableListOf<String>()
        val settings = settings()
        val sources = DonationSources(settings, { Fake(DonationSourceKind.DonoLink, log) }, { Fake(DonationSourceKind.StreamElements, log) }, backgroundScope)
        sources.start()
        runCurrent()
        assertEquals(emptyList(), log, "nothing chosen: nothing runs")
        assertEquals(DonationHealth(), sources.health.value)

        settings.choose(DonationSourceKind.DonoLink)
        runCurrent()
        assertEquals(listOf("start DonoLink"), log)
        assertEquals(DonationHealth(DonationSourceKind.DonoLink, DonationStatus.Connected), sources.health.value)

        sources.stop()
        assertEquals(listOf("start DonoLink", "stop DonoLink"), log)
    }

    @Test
    fun switchingStopsTheOldOneFirst() = runTest {
        val log = mutableListOf<String>()
        val settings = settings()
        settings.choose(DonationSourceKind.DonoLink)
        val sources = DonationSources(settings, { Fake(DonationSourceKind.DonoLink, log) }, { Fake(DonationSourceKind.StreamElements, log) }, backgroundScope)
        sources.start()
        runCurrent()

        settings.choose(DonationSourceKind.StreamElements)
        runCurrent()
        assertEquals(listOf("start DonoLink", "stop DonoLink", "start StreamElements"), log)
        assertEquals(DonationSourceKind.StreamElements, sources.health.value.kind)

        settings.choose(DonationSourceKind.None)
        runCurrent()
        assertEquals("stop StreamElements", log.last())
        assertEquals(DonationHealth(), sources.health.value)
    }

    /** Reported as no change at all: the Log would say that a connection came back, or that the source was switched off. */
    @Test
    fun closingTheAppIsNoChangeOfTheConnection() = runTest {
        val log = mutableListOf<String>()
        val settings = settings()
        settings.choose(DonationSourceKind.DonoLink)
        val source = Fake(DonationSourceKind.DonoLink, log)
        val sources = DonationSources(settings, { source }, { error("not chosen") }, backgroundScope)
        sources.start()
        runCurrent()
        val lost = DonationHealth(DonationSourceKind.DonoLink, DonationStatus.Retrying, retryingSinceMs = 5)
        source.health.value = lost
        runCurrent()

        val seen = mutableListOf<DonationHealth>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { sources.health.collect { seen += it } }
        sources.stop()
        runCurrent()
        assertEquals("stop DonoLink", log.last())
        assertEquals(listOf(lost), seen)
    }

    @Test
    fun restartCurrentRestartsTheRunningSource() = runTest {
        val log = mutableListOf<String>()
        val settings = settings()
        settings.choose(DonationSourceKind.DonoLink)
        val sources = DonationSources(settings, { Fake(DonationSourceKind.DonoLink, log) }, { Fake(DonationSourceKind.StreamElements, log) }, backgroundScope)
        sources.start()
        runCurrent()

        sources.restartCurrent()
        assertEquals(listOf("start DonoLink", "stop DonoLink", "start DonoLink"), log)
        assertEquals(DonationStatus.Connected, sources.health.value.status)
    }

    /** A source that needs a key ([hasKey]) and stops without one, after a moment, as the real ones do. */
    private class NeedsKey(val scope: CoroutineScope, val log: MutableList<String>, val hasKey: () -> Boolean) : DonationSource {
        override val health = MutableStateFlow(DonationHealth(DonationSourceKind.StreamElements))
        override fun start() {
            log += "start"
            val found = hasKey()
            health.value = health.value.copy(status = DonationStatus.Connecting)
            scope.launch {
                delay(1_000)
                health.value = health.value.copy(status = if (found) DonationStatus.Connected else DonationStatus.NoKey)
            }
        }
        override fun stop() {
            log += "stop"
            health.value = health.value.copy(status = DonationStatus.Off)
        }
    }

    private fun TestScope.needsKey(log: MutableList<String>, keysUnread: StateFlow<Boolean>, hasKey: () -> Boolean): DonationSources {
        val settings = settings()
        settings.choose(DonationSourceKind.StreamElements)
        return DonationSources(settings, { error("not chosen") }, { NeedsKey(backgroundScope, log, hasKey) }, backgroundScope, keysUnread).also {
            it.start()
            runCurrent()
        }
    }

    @Test
    fun aSourceThatFoundNoKeyStartsAgainOnceTheKeysCanBeRead() = runTest {
        val log = mutableListOf<String>()
        val keysUnread = MutableStateFlow(true)
        val sources = needsKey(log, keysUnread) { !keysUnread.value }
        advanceTimeBy(4_000)
        assertEquals(DonationStatus.NoKey, sources.health.value.status)

        keysUnread.value = false
        advanceTimeBy(1_001)
        assertEquals(listOf("start", "stop", "start"), log)
        assertEquals(DonationStatus.Connected, sources.health.value.status)
    }

    @Test
    fun keysReadWhileTheSourceIsStillLookingForItsKeyStartItAgainToo() = runTest {
        val log = mutableListOf<String>()
        val keysUnread = MutableStateFlow(true)
        val sources = needsKey(log, keysUnread) { !keysUnread.value }
        keysUnread.value = false // it has looked already, and says so only now
        advanceTimeBy(2_001)
        assertEquals(listOf("start", "stop", "start"), log)
        assertEquals(DonationStatus.Connected, sources.health.value.status)
    }

    @Test
    fun aWorkingSourceIsLeftAloneWhenTheKeysCanBeRead() = runTest {
        val log = mutableListOf<String>()
        val keysUnread = MutableStateFlow(true)
        val sources = needsKey(log, keysUnread) { true }
        advanceTimeBy(2_000)
        keysUnread.value = false
        advanceTimeBy(5_000)
        assertEquals(listOf("start"), log, "a restart would drop a live connection")
        assertEquals(DonationStatus.Connected, sources.health.value.status)
    }
}
