package nl.diments.requestify.core.update

import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nl.diments.requestify.core.storage.JsonFileStore
import nl.diments.requestify.core.storage.SaveContext
import nl.diments.requestify.core.storage.deleteTestDir
import nl.diments.requestify.core.stream.GateStatus
import nl.diments.requestify.core.stream.RequestsGate
import nl.diments.requestify.core.stream.StreamState

@OptIn(ExperimentalCoroutinesApi::class)
class UpdateServiceTest {
    private lateinit var dir: Path
    private lateinit var store: UpdateStore
    private var answer: ReleaseCheck = ReleaseCheck.NoneUsable
    private var checks = 0
    private var downloads = 0
    private var downloadFails: String? = null
    private val gate = MutableStateFlow(GateStatus(open = false, twitch = true, live = false, manual = false, clearAtEpochMs = null, clearPostponed = false))
    private val sixHours = 6 * 3_600_000L

    @BeforeTest fun setUp() {
        dir = createTempDirectory("requestify-service")
        store = UpdateStore(dir)
    }

    @AfterTest fun tearDown() { dir.deleteTestDir() }

    private fun release(version: String) = Release(
        checkNotNull(AppVersion.parse(version)), "new in $version", "https://github.com/DIMENTS/Requestify/releases/tag/v$version",
        ReleaseAsset("Requestify-$version.msi", "u", 1), ReleaseAsset("SHA256SUMS.txt", "s", 1),
    )

    private fun pendingOf(release: Release, attempts: Int = 0, from: String? = null) = PendingUpdate(
        release.version.toString(), release.msi.name, "ab", release.notes, release.pageUrl, attempts, from,
    )

    private fun TestScope.service(running: AppVersion? = AppVersion(0, 2, 0), gate: StateFlow<GateStatus> = this@UpdateServiceTest.gate) = UpdateService(
        running = running,
        latestRelease = { checks++; answer },
        download = { r ->
            downloads++
            downloadFails?.let { DownloadResult.Failed(it) } ?: pendingOf(r).also(store::savePending).let(DownloadResult::Ready)
        },
        store = store,
        gate = gate,
        scope = backgroundScope,
        clock = { testScheduler.currentTime },
    )

    private fun TestScope.events(service: UpdateService): List<UpdateEvent> {
        val seen = mutableListOf<UpdateEvent>()
        backgroundScope.launch { service.events.toList(seen) }
        runCurrent()
        return seen
    }

    @Test
    fun checksTwoMinutesAfterStartThenEverySixHours() = runTest {
        service().start()
        advanceTimeBy(119_999)
        assertEquals(0, checks, "not while everything is connecting")
        advanceTimeBy(2)
        assertEquals(1, checks)
        advanceTimeBy(sixHours)
        assertEquals(2, checks)
    }

    @Test
    fun aNewerReleaseBecomesReady() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        val service = service()
        service.start()
        advanceTimeBy(120_001)
        assertEquals(UpdateState.Ready(AppVersion(0, 2, 1), "new in 0.2.1", "https://github.com/DIMENTS/Requestify/releases/tag/v0.2.1"), service.state.value)
    }

    @Test
    fun upToDateStaysQuiet() = runTest {
        answer = ReleaseCheck.Found(release("0.2.0"))
        val service = service()
        val events = events(service)
        service.start()
        advanceTimeBy(120_001)
        assertIs<UpdateState.UpToDate>(service.state.value)
        assertEquals(0, downloads)
        assertEquals(emptyList(), events)
    }

    @Test
    fun aFailedAutomaticCheckIsQuiet() = runTest {
        answer = ReleaseCheck.Failed("no network")
        val service = service()
        val events = events(service)
        service.start()
        advanceTimeBy(120_001)
        assertEquals(UpdateState.CheckFailed(manual = false), service.state.value)
        assertEquals(emptyList(), events, "nothing for the Log, the chip or a notification")

        service.checkNow()
        runCurrent()
        assertEquals(UpdateState.CheckFailed(manual = true), service.state.value, "asked by hand: say it")
    }

    @Test
    fun aFailedDownloadIsLoggedOncePerVersion() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        downloadFails = "checksum mismatch"
        val service = service()
        val events = events(service)
        service.start()
        advanceTimeBy(120_001 + 4 * sixHours)
        assertEquals(2, downloads, "tried again a day later, not every 6 hours")
        assertEquals(listOf<UpdateEvent>(UpdateEvent.DownloadFailed(AppVersion(0, 2, 1), "checksum mismatch")), events)
    }

    @Test
    fun afterASuccessfulInstallTheNextStartReportsUpdated() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        val service = service(running = AppVersion(0, 2, 1))
        assertEquals(listOf<UpdateEvent>(UpdateEvent.Updated(AppVersion(0, 2, 0), AppVersion(0, 2, 1))), events(service), "replayed for the Log")
        assertEquals(JustUpdated("0.2.0", "0.2.1", "new in 0.2.1"), service.justUpdated.value)
        assertNull(store.pending(), "installed: nothing waits any more")
        service.dismissJustUpdated()
        assertNull(service.justUpdated.value)
        assertNull(store.justUpdated(), "the card shows once")
    }

    @Test
    fun aFailedInstallIsReportedAndRetriedOnce() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("1603")
        val first = service()
        assertEquals(listOf<UpdateEvent>(UpdateEvent.InstallFailed(AppVersion(0, 2, 1), 1603)), events(first))
        assertIs<UpdateState.Ready>(first.state.value, "one more try")
        assertNull(store.lastExitCode(), "reported once")

        store.savePending(pendingOf(release("0.2.1"), attempts = 2, from = "0.2.0"))
        val second = service()
        assertEquals(UpdateState.InstallFailed(AppVersion(0, 2, 1), "https://github.com/DIMENTS/Requestify/releases/tag/v0.2.1"), second.state.value)
        answer = ReleaseCheck.Found(release("0.2.1"))
        second.checkNow()
        runCurrent()
        assertIs<UpdateState.InstallFailed>(second.state.value, "not retried automatically after two attempts")
        assertEquals(0, downloads)
    }

    @Test
    fun installNowIsRefusedWhileLiveOrOpen() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        val service = service()
        val requests = mutableListOf<PendingUpdate>()
        backgroundScope.launch { service.installRequests.collect { requests += it } }
        runCurrent()

        gate.value = gate.value.copy(live = true)
        runCurrent()
        assertEquals(false, service.canInstallNow.value)
        service.installNow()
        runCurrent()
        assertEquals(emptyList(), requests, "never during a stream")

        gate.value = gate.value.copy(live = false, open = true)
        service.installNow()
        runCurrent()
        assertEquals(emptyList(), requests, "nor while requests are open")

        gate.value = gate.value.copy(open = false)
        runCurrent()
        assertEquals(true, service.canInstallNow.value)
        service.installNow()
        runCurrent()
        assertEquals(1, requests.single().attempts, "the attempt is counted before the install starts")
        assertEquals("0.2.0", requests.single().from)
    }

    @Test
    fun anUnexpectedErrorNeverReachesTheApp() = runTest {
        // An error escaping the updater would reach the crash guard: a restart, maybe mid-stream.
        val service = UpdateService(
            running = AppVersion(0, 2, 0),
            latestRelease = { throw IllegalStateException("something odd") },
            download = { error("not reached") },
            store = store,
            gate = gate,
            scope = backgroundScope,
            clock = { testScheduler.currentTime },
        )
        service.start()
        advanceTimeBy(120_001)
        assertEquals(UpdateState.CheckFailed(manual = false), service.state.value)
        service.checkNow()
        runCurrent()
        assertEquals(UpdateState.CheckFailed(manual = true), service.state.value)
    }

    @Test
    fun aPulledReleaseIsNotInstalled() = runTest {
        store.savePending(pendingOf(release("0.2.1"))) // downloaded before the maker pulled it (or made it a pre-release)
        val service = service()
        assertIs<UpdateState.Ready>(service.state.value)
        answer = ReleaseCheck.Found(release("0.2.0")) // the newest published one is the version running
        service.checkNow()
        runCurrent()
        assertIs<UpdateState.UpToDate>(service.state.value)
        assertNull(store.pending(), "never installed at a later start either")
    }

    @Test
    fun theDevBuildIsOff() = runTest {
        for (running in listOf(null, AppVersion(0, 0, 33443))) {
            val service = service(running)
            service.start()
            advanceTimeBy(120_001)
            assertEquals(UpdateState.Off, service.state.value)
        }
        assertEquals(0, checks)
    }

    @Test
    fun aFailedManualCheckKeepsReady() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        val service = service()
        assertIs<UpdateState.Ready>(service.state.value)
        answer = ReleaseCheck.Failed("no network")
        service.checkNow()
        runCurrent()
        assertIs<UpdateState.Ready>(service.state.value, "the update stays ready")
        assertEquals(true, service.checkFailedNote.value, "with a short note")

        answer = ReleaseCheck.Found(release("0.2.1"))
        service.checkNow()
        runCurrent()
        assertEquals(false, service.checkFailedNote.value, "the next check clears it")
    }

    @Test
    fun aFailedManualCheckWithoutAnUpdateSaysSo() = runTest {
        answer = ReleaseCheck.Failed("no network")
        val service = service()
        service.checkNow()
        runCurrent()
        assertEquals(UpdateState.CheckFailed(manual = true), service.state.value)
        assertEquals(false, service.checkFailedNote.value)
    }

    @Test
    fun installNowAsksOncePerRun() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        val service = service()
        val requests = mutableListOf<PendingUpdate>()
        backgroundScope.launch { service.installRequests.collect { requests += it } }
        runCurrent()
        service.installNow()
        service.installNow() // a double click
        runCurrent()
        assertEquals(1, requests.size)
        assertEquals(1, store.pending()?.attempts, "one attempt counted")

        service.installRequestFailed() // the helper could not start: the button works again
        service.installNow()
        runCurrent()
        assertEquals(2, requests.size)
    }

    @Test
    fun aVanishedInstallerIsFetchedAgain() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        answer = ReleaseCheck.Found(release("0.2.1"))
        val service = service()
        val requests = mutableListOf<PendingUpdate>()
        backgroundScope.launch { service.installRequests.collect { requests += it } }
        runCurrent()
        service.installNow()
        runCurrent()
        store.clearPending() // the launcher found the MSI gone (a virus scanner took it) or changed
        service.installRequestFailed()
        runCurrent()
        assertEquals(1, downloads, "not a button that does nothing until the next automatic check")
        assertIs<UpdateState.Ready>(service.state.value)
        assertEquals(false, service.installNotStarted.value)

        service.installNow()
        runCurrent()
        assertEquals(2, requests.size, "and then it installs")
    }

    @Test
    fun anUpdateNoLongerOnDiskIsFetchedOnTheFirstClick() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        answer = ReleaseCheck.Found(release("0.2.1"))
        val service = service()
        store.clearPending() // the start wanted to install it and found the MSI gone
        service.installNow()
        runCurrent()
        assertEquals(1, downloads)
        assertIs<UpdateState.Ready>(service.state.value)
    }

    @Test
    fun aHelperThatCannotStartIsSaid() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        val service = service()
        service.installNow()
        service.installRequestFailed() // PowerShell is blocked on this PC, say
        runCurrent()
        assertEquals(true, service.installNotStarted.value, "a click never does nothing")
        assertIs<UpdateState.Ready>(service.state.value, "it can be tried again")
        assertEquals(1, store.pending()?.attempts, "the attempt stays counted: after two, a start offers the download by hand")
        assertEquals(0, checks)

        service.installNow()
        assertEquals(false, service.installNotStarted.value, "a new try clears it")
    }

    @Test
    fun anUpdateWhoseInstallerIsGoneDoesNotStayReady() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        val service = service()
        store.clearPending() // a newer download replaced it, and then failed itself
        answer = ReleaseCheck.Found(release("0.2.2"))
        downloadFails = "the file is held by another program"
        service.checkNow()
        runCurrent()
        assertEquals(UpdateState.CheckFailed(manual = true), service.state.value, "nothing waits: no \"Nu bijwerken\"")
    }

    @Test
    fun anUpdateWhoseInstallerIsGoneIsFetchedAfterTheStream() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        val service = service()
        store.clearPending() // the start wanted to install it and found the MSI gone
        answer = ReleaseCheck.Found(release("0.2.1"))
        gate.value = gate.value.copy(live = true)
        service.start()
        advanceTimeBy(120_001)
        assertEquals(UpdateState.WaitingForOffline(AppVersion(0, 2, 1)), service.state.value)

        gate.value = gate.value.copy(live = false)
        runCurrent()
        assertEquals(1, downloads, "not only at the next automatic check")
        assertIs<UpdateState.Ready>(service.state.value)
    }

    @Test
    fun aNewerVersionInstalledByHandShowsNoCard() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        val service = service(running = AppVersion(0, 2, 2))
        assertEquals(emptyList(), events(service))
        assertNull(service.justUpdated.value, "the notes of 0.2.1 are not the news of 0.2.2")
        assertNull(store.pending())
    }

    @Test
    fun theStartKnowsItsFailedInstall() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("1603")
        val service = service()
        assertEquals(UpdateEvent.InstallFailed(AppVersion(0, 2, 1), 1603), service.startFailure)
    }

    @Test
    fun aFailedDownloadIsRetriedOnceADay() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        downloadFails = "checksum mismatch"
        service().start()
        advanceTimeBy(120_001)
        assertEquals(1, downloads)
        advanceTimeBy(3 * sixHours)
        assertEquals(1, downloads, "~90 MB is not fetched again every 6 hours")
        advanceTimeBy(sixHours)
        assertEquals(2, downloads, "a day later it is tried again")
    }

    @Test
    fun aNewerReleaseIsDownloadedAtOnce() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        downloadFails = "checksum mismatch"
        service().start()
        advanceTimeBy(120_001)
        answer = ReleaseCheck.Found(release("0.2.2"))
        downloadFails = null
        advanceTimeBy(sixHours)
        assertEquals(2, downloads)
        assertNull(store.failedDownload(), "a download that worked forgets the failure")
    }

    @Test
    fun aFailedDownloadIsLoggedOncePerVersionAcrossRuns() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        downloadFails = "checksum mismatch"
        val first = service()
        val firstEvents = events(first)
        first.checkNow()
        runCurrent()
        assertEquals(1, firstEvents.size)

        val second = service() // the next start, the same day
        val secondEvents = events(second)
        second.checkNow()
        runCurrent()
        assertEquals(emptyList(), secondEvents, "one Log row for this version, also across runs")
        assertEquals(1, downloads, "and no new download yet")
    }

    @Test
    fun downloadWaitsUntilTheStreamIsOffline() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        gate.value = gate.value.copy(live = true)
        val service = service()
        service.start()
        advanceTimeBy(120_001)
        assertEquals(UpdateState.WaitingForOffline(AppVersion(0, 2, 1)), service.state.value)
        assertEquals(0, downloads, "no ~90 MB download during a stream")

        gate.value = gate.value.copy(live = false)
        runCurrent()
        assertEquals(1, downloads)
        assertIs<UpdateState.Ready>(service.state.value)
    }

    @Test
    fun aDropIsNotTheEndOfTheStream() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        gate.value = gate.value.copy(live = true)
        val service = service()
        service.start()
        advanceTimeBy(120_001)
        gate.value = gate.value.copy(live = false, inGrace = true) // the connection dropped: OBS is reconnecting
        runCurrent()
        assertEquals(0, downloads, "the stream may come back any moment")
        service.checkNow()
        runCurrent()
        assertEquals(0, downloads, "nor after a check by hand meanwhile")
        assertEquals(UpdateState.WaitingForOffline(AppVersion(0, 2, 1)), service.state.value)

        gate.value = gate.value.copy(inGrace = false) // it did not
        runCurrent()
        assertEquals(1, downloads)
        assertIs<UpdateState.Ready>(service.state.value)
    }

    @Test
    fun aRestartDuringAStreamThatTwitchDoesNotConfirmIsStillAStream() = runTest {
        answer = ReleaseCheck.Found(release("0.2.1"))
        val file = JsonFileStore(dir.resolve("stream.json"), StreamState.serializer(), retryDelaysMs = emptyList()) { StreamState() }
        file.write(StreamState(live = true, lastSeenLiveMs = -60_000))
        val requests = RequestsGate(
            file = file,
            twitchConnected = MutableStateFlow(true),
            scope = backgroundScope,
            clock = { testScheduler.currentTime },
            onStreamEnded = {},
            context = SaveContext(backgroundScope, { testScheduler.currentTime }, StandardTestDispatcher(testScheduler)),
        )
        requests.start()
        val service = service(gate = requests.status)
        service.start()
        advanceTimeBy(120_001) // the login is dead: Twitch says nothing
        assertEquals(0, downloads, "the stream that ran a minute before the start most likely still runs")
        assertEquals(UpdateState.WaitingForOffline(AppVersion(0, 2, 1)), service.state.value)

        advanceTimeBy(12 * 3_600_000L - 120_000) // twelve hours after the start, before the next automatic check
        assertEquals(1, downloads, "a login that stays dead does not keep updates away for good")
        assertEquals(true, service.canInstallNow.value)
    }

    @Test
    fun anInstallWaitingForARebootIsNoFailure() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("0") // 3010 or 1641, mapped by the helper
        val service = service()
        assertEquals(emptyList(), events(service))
        assertIs<UpdateState.Ready>(service.state.value)
        assertNull(service.startFailure)
    }

    @Test
    fun aReadyUpdateStaysReadyWhileLive() = runTest {
        store.savePending(pendingOf(release("0.2.1")))
        answer = ReleaseCheck.Found(release("0.2.1"))
        val service = service()
        assertIs<UpdateState.Ready>(service.state.value)
        gate.value = gate.value.copy(live = true)
        service.checkNow()
        runCurrent()
        assertIs<UpdateState.Ready>(service.state.value, "downloaded already: it waits for the install, not for a download")
        assertEquals(0, downloads)
    }

    @Test
    fun anInstallWaitingForARebootSaysRestartWindows() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("0")
        val service = service()
        assertEquals(true, assertIs<UpdateState.Ready>(service.state.value).restartPending)
    }

    @Test
    fun anInstallThatKeepsWaitingForARebootGivesUp() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 2, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("0")
        val service = service()
        assertIs<UpdateState.InstallFailed>(service.state.value, "not offered again and again: download it yourself")
    }

    @Test
    fun aPendingRestartIsNotInstalledAgain() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("0")
        val service = service()
        assertNull(service.prepareInstallAtStart(), "installing again cannot help before Windows restarts")
        assertEquals(1, store.pending()?.attempts, "no attempt counted")
        assertEquals(false, service.canInstallNow.value, "Nu bijwerken is off meanwhile")
    }

    @Test
    fun aPendingRestartSurvivesACheckOfTheSameRelease() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("0")
        answer = ReleaseCheck.Found(release("0.2.1"))
        val service = service()
        service.start()
        advanceTimeBy(120_001)
        assertEquals(true, assertIs<UpdateState.Ready>(service.state.value).restartPending)
    }

    @Test
    fun aSecondStartWithoutARebootStillSaysRestart() = runTest {
        store.savePending(pendingOf(release("0.2.1"), attempts = 1, from = "0.2.0"))
        dir.resolve("install-exit-code.txt").writeText("0")
        service()
        val second = service() // Windows was not restarted yet
        assertEquals(emptyList(), events(second), "no failure")
        assertEquals(true, assertIs<UpdateState.Ready>(second.state.value).restartPending)
    }
}
