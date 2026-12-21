package nl.diments.requestify.core.log

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import nl.diments.requestify.core.model.RequestSource
import nl.diments.requestify.core.stream.GateEvent
import nl.diments.requestify.core.twitch.eventsub.EventSubState

/**
 * Twitch keeps no history of Bits: a cheer made while Requestify could not hear it is gone. This reports such a
 * time as a gap for the Log, so it is never silent:
 * - EventSub was not connected while the stream was live (the connection dropped, or the login stopped working): from
 *   the moment it was lost until it is connected again (a `session_reconnect` never leaves [EventSubState.Connected],
 *   so it is no gap);
 * - EventSub was not connected for a time while the stream was offline, and a read finds it live after that (its
 *   stream.online was lost, so nobody knows when it began): that time too;
 * - the app was closed during the stream ([loadedLastSeenLiveMs] is when the last run last saw it live): from then
 *   until the first live confirmation of this run;
 * - the first live confirmation of this run came from a read and nothing was saved: the stream was live already, from
 *   an unknown moment until EventSub first connected (or until the read, when that came first).
 */
class BitsGapWatcher(
    private val eventSubState: StateFlow<EventSubState>,
    private val gateEvents: Flow<GateEvent>,
    private val loadedLastSeenLiveMs: Long?,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
) {
    private val _gaps = MutableSharedFlow<LogRecord.GapNoticed>(extraBufferCapacity = Int.MAX_VALUE)
    val gaps: SharedFlow<LogRecord.GapNoticed> = _gaps.asSharedFlow()

    private val lock = Any()
    private var job: Job? = null

    // Guarded by [lock].
    private var live = false
    private var firstLiveSeen = false
    private var connectedBefore = false

    /** Since when EventSub is lost; null while it is connected, or connecting for the first time. */
    private var lostSince: Long? = null

    /** Whether the stream was live at some moment since [lostSince]. */
    private var lostWhileLive = false

    /**
     * The last time EventSub was not connected, over by now, while the stream was not known to be live: a gap after all
     * when a read finds the stream live. A stream.online, or a stream that ends, shows that it was none.
     */
    private var unheard: LogRecord.GapNoticed? = null

    fun start() {
        synchronized(lock) {
            if (job?.isActive == true) return
            job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                launch(start = CoroutineStart.UNDISPATCHED) { gateEvents.collect(::onGate) }
                eventSubState.collect(::onEventSub)
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            job?.cancel()
            job = null
        }
    }

    private fun onGate(event: GateEvent) {
        val gap = synchronized(lock) {
            when (event) {
                is GateEvent.WentLive -> {
                    val first = !firstLiveSeen
                    val missed = unheard
                    live = true
                    firstLiveSeen = true
                    unheard = null
                    if (lostSince != null) lostWhileLive = true
                    when {
                        first && loadedLastSeenLiveMs != null -> gapUntilNow(loadedLastSeenLiveMs, event.atEpochMs)
                        !event.byRead -> null
                        missed != null -> missed
                        first && !connectedBefore -> gapUntilNow(null, event.atEpochMs)
                        else -> null
                    }
                }
                is GateEvent.WentOffline -> {
                    live = false
                    unheard = null
                    // The stream the last run saw live ended while the app was off: from then until now it went unheard.
                    if (!firstLiveSeen && loadedLastSeenLiveMs != null) {
                        firstLiveSeen = true
                        gap(loadedLastSeenLiveMs, event.atEpochMs)
                    } else {
                        null
                    }
                }
                else -> null
            }
        }
        gap?.let { _gaps.tryEmit(it) }
    }

    private fun onEventSub(state: EventSubState) {
        val gap = synchronized(lock) {
            if (state == EventSubState.Connected) {
                connected()
            } else {
                notConnected(state)
                null
            }
        }
        gap?.let { _gaps.tryEmit(it) }
    }

    /** EventSub is connected: the gap of the outage that ends now, when the stream was live during it. Caller holds [lock]. */
    private fun connected(): LogRecord.GapNoticed? {
        // Until the first connection nothing was heard: a stream could be live from before the app started.
        val outage = gap(lostSince.takeIf { connectedBefore || lostWhileLive }, clock())
        val missed = lostWhileLive
        connectedBefore = true
        lostSince = null
        lostWhileLive = false
        unheard = if (missed || live) null else outage
        return if (missed) outage else null
    }

    /**
     * Remembers since when EventSub is lost. Connecting for the first time is no loss: a normal start during a live
     * stream already has its gap from [onGate]. Caller holds [lock].
     */
    private fun notConnected(state: EventSubState) {
        if (lostSince != null) return
        val lost = connectedBefore || state is EventSubState.Disconnected || (live && state != EventSubState.Connecting)
        if (!lost) return
        lostSince = (state as? EventSubState.Disconnected)?.sinceEpochMs ?: clock()
        lostWhileLive = live
        unheard = null
    }

    /** A gap that ends now although EventSub may still be lost: what goes unheard after it counts from here. */
    private fun gapUntilNow(from: Long?, now: Long): LogRecord.GapNoticed {
        if (lostSince != null) lostSince = now
        return gap(from, now)
    }

    private fun gap(from: Long?, to: Long) =
        LogRecord.GapNoticed("gap:${RequestSource.BITS.name}:$to", to, RequestSource.BITS, from, to)
}
