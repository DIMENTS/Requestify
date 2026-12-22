package nl.diments.requestify.core.log

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nl.diments.requestify.core.model.IgnoredReason
import nl.diments.requestify.core.intake.IntakeOutcome
import nl.diments.requestify.core.intake.IntakeRecord
import nl.diments.requestify.core.model.ChannelPointsRef
import nl.diments.requestify.core.model.Payment
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.model.Requester
import nl.diments.requestify.core.model.Track
import nl.diments.requestify.core.playback.RequestEvent
import nl.diments.requestify.core.stream.GateEvent
import nl.diments.requestify.core.storage.SaveProblem
import nl.diments.requestify.core.twitch.RedemptionStatus
import nl.diments.requestify.core.twitch.points.OutboxResult
import nl.diments.requestify.core.update.UpdateEvent

/** A connection as the Log sees it; a change from one to another may be news. */
enum class ConnectionSnapshot { Up, Down, LoginExpired, KeyRefused, KeyExpiring, SourceChanged, MessagesDropped, LimitReached }

/**
 * A connection change with a reason to show ([detail]): Twitch holding back the bot's or the streamer's chat
 * messages, or the bot's login.
 */
data class ConnectionReport(val service: LogService, val snapshot: ConnectionSnapshot, val detail: String? = null)

/** Everything the Log listens to. None of these replays: the Logbook subscribes before anything can happen. */
data class LogInputs(
    val intake: Flow<IntakeRecord> = emptyFlow(),
    val requests: Flow<RequestEvent> = emptyFlow(),
    val refunds: Flow<OutboxResult> = emptyFlow(),
    val gate: Flow<GateEvent> = emptyFlow(),
    val connections: Flow<Pair<LogService, ConnectionSnapshot>> = emptyFlow(),
    val gaps: Flow<LogRecord.GapNoticed> = emptyFlow(),
    /** The files that cannot be saved right now: one Files outage row while any. */
    val saves: Flow<List<SaveProblem>> = emptyFlow(),
    /** The run before this one, when it did not end properly: one row at start. */
    val previousRun: PreviousRun? = null,
    /** What happened to updates: installed, or failed to download or install. */
    val updates: Flow<UpdateEvent> = emptyFlow(),
    /** Connection changes that carry a reason (see [ConnectionReport]). */
    val reports: Flow<ConnectionReport> = emptyFlow(),
)

/**
 * The Log as the app keeps it: it follows what the app already reports ([inputs]) and turns it into [LogRecord]s,
 * written by [store] and folded into [rows] on [folding]. Events are handled one at a time, in the order they came,
 * after the saved records are read, so a request that came in before a restart keeps its one row. [scope] has to run one
 * coroutine at a time.
 */
class Logbook(
    private val store: LogStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val inputs: LogInputs,
    private val folding: CoroutineDispatcher = Dispatchers.Default,
    private val retentionDays: Int = 30,
) {
    private val lock = Any()

    /** Every record in the retention, in the order known; guarded by [lock]. */
    private val records = ArrayList<LogRecord>()

    // Only the worker below touches these.
    private val receivedRows = HashSet<String>()
    private val resolvedRows = HashSet<String>()
    private val redemptionRows = HashMap<String, String>()

    /** The last change of each service's outage that is not over yet. */
    private val openOutage = HashMap<LogService, LogRecord.ConnectionChanged>()

    /** The last change of each service's warning ([LogConnectionState.isWarning]) that is not over yet. */
    private val openWarning = HashMap<LogService, LogRecord.ConnectionChanged>()

    private val changed = MutableStateFlow(0L)
    private val _rows = MutableStateFlow<List<LogRow>>(emptyList())

    /** The Log's rows, newest first. */
    val rows: StateFlow<List<LogRow>> = _rows.asStateFlow()

    /** Why the Log cannot save right now; null while it can. */
    val writeError: StateFlow<String?> = store.writeError

    /** [finish] asks through this, behind everything the other inputs reported. */
    private val finishing = MutableSharedFlow<CaughtUp>(extraBufferCapacity = Int.MAX_VALUE)

    private var job: Job? = null

    fun start() {
        synchronized(lock) { if (job?.isActive == true) return }
        store.start()
        val launched = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val inbox = Channel<Any>(Channel.UNLIMITED)
            // Subscribed before anything else runs: nothing these report is missed.
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.intake.collect { inbox.trySend(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.requests.collect { inbox.trySend(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.refunds.collect { inbox.trySend(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.gate.collect { inbox.trySend(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.connections.collect { inbox.trySend(ConnectionChange(it.first, it.second)) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.gaps.collect { inbox.trySend(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.saves.collect { inbox.trySend(SavesChange(it)) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.updates.collect { inbox.trySend(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { inputs.reports.collect { inbox.trySend(it) } }
            launch(start = CoroutineStart.UNDISPATCHED) { finishing.collect { inbox.trySend(it) } }
            inputs.previousRun?.let { run ->
                inbox.trySend(LogRecord.AppStopped("app:${run.lastAliveEpochMs}", clock(), run.lastAliveEpochMs, run.crashLine, run.restarted))
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                changed.collect {
                    val snapshot = synchronized(lock) { records.toList() }
                    _rows.value = withContext(folding) { foldRows(snapshot) }
                }
            }
            val saved = store.readAll()
            synchronized(lock) { records.addAll(0, saved) }
            saved.forEach(::index)
            // What the last run left open ended with it: the first "up" of this run is no restore.
            (openOutage.keys + openWarning.keys).forEach { endRows(it, LogConnectionState.EndedWithApp) }
            changed.value++
            // Once a day what is older than the retention leaves memory too, like its day files leave the disk.
            launch {
                while (true) {
                    delay(DAY_MS)
                    val cutoff = clock() - retentionDays * DAY_MS
                    val removed = synchronized(lock) { records.removeAll { it.atEpochMs < cutoff } }
                    if (removed) changed.value++
                }
            }
            for (event in inbox) {
                try {
                    handle(event)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // one odd event never ends the Log
                }
            }
        }
        synchronized(lock) { job = launched }
    }

    fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }

    /**
     * For the exit: [stop]s once everything reported until now is in the Log. What stopping the rest of the app then
     * changes is no news. Bound it with a timeout; [scope] must have a thread that is free meanwhile.
     */
    suspend fun finish() {
        if (synchronized(lock) { job?.isActive } == true) {
            val caughtUp = CaughtUp()
            finishing.tryEmit(caughtUp)
            caughtUp.done.await()
        }
        stop()
    }

    private class CaughtUp {
        val done = CompletableDeferred<Unit>()
    }

    private data class ConnectionChange(val service: LogService, val snapshot: ConnectionSnapshot)

    private data class SavesChange(val problems: List<SaveProblem>)

    private fun handle(event: Any) {
        when (event) {
            is IntakeRecord -> onIntake(event)
            is RequestEvent -> onRequest(event)
            is OutboxResult -> onRefund(event)
            is GateEvent -> onGate(event)
            is ConnectionChange -> onConnection(event.service, event.snapshot)
            is ConnectionReport -> onConnection(event.service, event.snapshot, event.detail)
            is SavesChange -> onConnection(
                LogService.Files,
                if (event.problems.isEmpty()) ConnectionSnapshot.Up else ConnectionSnapshot.Down,
                event.problems.joinToString { "${it.file}: ${it.reason}" }.ifEmpty { null },
            )
            is LogRecord.GapNoticed -> add(event)
            is LogRecord.AppStopped -> add(event)
            is UpdateEvent -> onUpdate(event)
            is CaughtUp -> event.done.complete(Unit)
        }
    }

    /** One row per update event: updated (good news), or a failed download or install (a problem). */
    private fun onUpdate(event: UpdateEvent) = add(updateRecord(event, clock()))

    private fun onIntake(r: IntakeRecord) {
        val incoming = r.incoming
        val id = incoming.id
        val at = r.atEpochMs
        received(id, at, incoming.source, incoming.requester, incoming.input, incoming.payment, incoming.sourceRef, incoming.occurredAtEpochMs)
        when (val o = r.outcome) {
            is IntakeOutcome.Accepted -> {
                resolved(id, at, o.request.track)
                add(LogRecord.RequestStep(id, at, LogStep.Queued(o.position)))
            }
            is IntakeOutcome.Rejected -> {
                o.track?.let { resolved(id, at, it) }
                add(LogRecord.RequestStep(id, at, LogStep.Rejected(o.reason, o.listed)))
            }
            IntakeOutcome.Ignored -> add(LogRecord.RequestStep(id, at, LogStep.Ignored(r.ignoredReason ?: IgnoredReason.NoLink)))
            IntakeOutcome.Pending -> add(LogRecord.RequestStep(id, at, LogStep.Pending))
        }
    }

    private fun onRequest(event: RequestEvent) {
        val (request, step) = when (event) {
            is RequestEvent.HandedOver -> event.request to LogStep.HandedOver
            is RequestEvent.Started -> event.request to LogStep.Played
            is RequestEvent.Removed -> event.request to LogStep.Removed(event.why)
        }
        val at = clock()
        val row = request.origin // one that was put back keeps its row
        // A request queued before the Log existed (or the app updated) still gets its row.
        received(row, at, request.source, request.requester, request.track.uri, request.payment, request.sourceRef)
        resolved(row, at, request.track)
        add(LogRecord.RequestStep(row, at, step))
    }

    private fun onRefund(result: OutboxResult) {
        val row = redemptionRows[result.redemptionId] ?: return
        val refund = result.status == RedemptionStatus.CANCELED
        val step = when (result) {
            is OutboxResult.Sent -> if (refund) LogStep.Refunded else LogStep.Fulfilled
            is OutboxResult.SettledElsewhere -> LogStep.SettledElsewhere
            is OutboxResult.Retrying -> if (refund) LogStep.RefundPending(result.tries) else return
            is OutboxResult.GaveUp -> if (refund) LogStep.RefundGaveUp else return
        }
        add(LogRecord.RequestStep(row, clock(), step))
    }

    private fun onGate(event: GateEvent) {
        val (change, by) = when (event) {
            is GateEvent.WentLive -> LogStreamChange.Live to null
            is GateEvent.WentOffline -> LogStreamChange.Offline to null
            is GateEvent.OpenedByHand -> LogStreamChange.OpenedByHand to event.by
            is GateEvent.LastRoundByHand -> LogStreamChange.LastRound to event.by
            is GateEvent.ClosedByHand -> LogStreamChange.ClosedByHand to event.by
            is GateEvent.StreamEnded -> LogStreamChange.StreamEnded to null
        }
        // Two changes in the same millisecond (offline and the end of a stream long gone) stay two rows.
        add(LogRecord.StreamChanged("stream:${event.atEpochMs}:${change.name}", event.atEpochMs, change, by))
    }

    /**
     * An outage and a warning of one service each have their own row. With only a warning left the outage is over, or a
     * drop of a minute would seem to last until the key is renewed; a warning stays open through an outage, which does
     * not solve it.
     */
    private fun onConnection(service: LogService, snapshot: ConnectionSnapshot, detail: String? = null) {
        val state = when (snapshot) {
            ConnectionSnapshot.Up -> return endRows(service, LogConnectionState.Restored)
            // The streamer switched sources: this one's rows are over, and it starts afresh if chosen again.
            ConnectionSnapshot.SourceChanged -> return endRows(service, LogConnectionState.SourceChanged)
            ConnectionSnapshot.Down -> LogConnectionState.Lost
            ConnectionSnapshot.LoginExpired -> LogConnectionState.LoginExpired
            ConnectionSnapshot.KeyRefused -> LogConnectionState.KeyRefused
            ConnectionSnapshot.KeyExpiring -> LogConnectionState.KeyExpiring
            ConnectionSnapshot.MessagesDropped -> LogConnectionState.MessagesDropped
            ConnectionSnapshot.LimitReached -> LogConnectionState.LimitReached
        }
        if (state.isWarning) openOutage[service]?.let { end(it, LogConnectionState.Restored) }
        val open = (if (state.isWarning) openWarning else openOutage)[service]
        if (open?.state == state && state.reason(open.detail) == state.reason(detail)) return
        val now = clock()
        val row = open?.rowId ?: "${if (state.isWarning) "warn" else "conn"}:${service.name}:$now"
        add(LogRecord.ConnectionChanged(row, now, service, state, detail))
    }

    /**
     * What makes the same state news again, in the same row (one row per stretch, each reason in it): messages held back
     * for another reason, or another limit, not the same one reached again after a few more calls.
     */
    private fun LogConnectionState.reason(detail: String?): String? = when (this) {
        LogConnectionState.MessagesDropped -> detail
        LogConnectionState.LimitReached -> detail?.split(", ")?.take(2)?.joinToString()
        else -> null
    }

    /** Ends every open row of [service] with [state]; one row, when an older version kept both in it. */
    private fun endRows(service: LogService, state: LogConnectionState) =
        listOfNotNull(openOutage[service], openWarning[service]).distinctBy { it.rowId }.forEach { end(it, state) }

    private fun end(open: LogRecord.ConnectionChanged, state: LogConnectionState) =
        add(LogRecord.ConnectionChanged(open.rowId, clock(), open.service, state))

    private fun received(
        id: String,
        at: Long,
        source: RequestSource,
        requester: Requester,
        input: String,
        payment: Payment?,
        sourceRef: String?,
        occurredAtEpochMs: Long? = null,
    ) {
        if (id in receivedRows) return
        add(LogRecord.RequestReceived(id, at, source, requester, input, payment, sourceRef, occurredAtEpochMs))
    }

    private fun resolved(id: String, at: Long, track: Track) {
        if (id in resolvedRows) return
        add(LogRecord.RequestStep(id, at, LogStep.Resolved(track)))
    }

    private fun add(record: LogRecord) {
        synchronized(lock) { records += record }
        index(record)
        store.append(record)
        changed.value++
    }

    /** Remembers what later events need to find their row. */
    private fun index(record: LogRecord) {
        when (record) {
            is LogRecord.RequestReceived -> {
                receivedRows += record.rowId
                ChannelPointsRef.parse(record.sourceRef)?.let { redemptionRows[it.redemptionId] = record.rowId }
            }
            is LogRecord.RequestStep -> if (record.step is LogStep.Resolved) resolvedRows += record.rowId
            // A row still open when the app last closed ended with that run (see [start]).
            is LogRecord.ConnectionChanged -> when {
                record.state.closesOutage -> listOf(openOutage, openWarning).forEach { open ->
                    if (open[record.service]?.rowId == record.rowId) open.remove(record.service)
                }
                record.state.isWarning -> openWarning[record.service] = record
                else -> openOutage[record.service] = record
            }
            else -> Unit
        }
    }
}

/** The Log row of an update event at [at]; also written directly when the Log of that run never starts. */
internal fun updateRecord(event: UpdateEvent, at: Long): LogRecord = when (event) {
    is UpdateEvent.Updated -> LogRecord.AppUpdated("update:${event.to}:$at", at, event.from.toString(), event.to.toString())
    is UpdateEvent.InstallFailed -> LogRecord.UpdateFailed("update-failed:${event.version}:$at", at, event.version.toString(), exitCode = event.exitCode)
    is UpdateEvent.DownloadFailed -> LogRecord.UpdateFailed("update-failed:${event.version}:$at", at, event.version.toString(), reason = event.reason)
}

private const val DAY_MS = 24 * 3_600_000L
