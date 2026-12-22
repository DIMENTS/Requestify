package nl.diments.requestify.desktop

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/** Whether this start is the one Requestify, or another one is running already. */
sealed interface InstanceStart {
    class First(val instance: RunningInstance) : InstanceStart

    data object AlreadyRunning : InstanceStart
}

/**
 * Makes sure only one Requestify runs per data folder (`gradlew run` and the installed app share it). The first holds
 * an OS lock on `instance.lock` for its whole life (released by the OS when the process dies, so a crash never blocks
 * the next start) and listens on a loopback port, written with a random token to `instance.port`. A later start asks
 * it to show its window and steps aside, unless it answers that it is quitting: then the new start waits for it to end
 * and runs (an older version's plain "ok" still means "shown, step aside").
 */
class SingleInstance(private val dir: Path) {
    private val lockFile: Path get() = dir.resolve("instance.lock")
    private val portFile: Path get() = dir.resolve("instance.port")

    /**
     * Becomes the one instance, or finds the running one. [askToShow] (false for Windows' autostart) asks the running
     * one to show its window; [onShowRequested] is what this one does when a later start asks. [waitForLockMs] (the
     * crash restart) waits for an old process to let go of the lock instead of asking it anything. A running one that
     * is quitting gets up to [quitWaitMs] to end; after such a wait [mayRunAfterWaiting] decides once more (an update may
     * have started installing meanwhile: then this start steps aside after all).
     */
    fun start(
        onShowRequested: () -> Unit,
        askToShow: Boolean = true,
        waitForLockMs: Long = 0,
        quitWaitMs: Long = QUIT_WAIT_MS,
        mayRunAfterWaiting: () -> Boolean = { true },
    ): InstanceStart {
        Files.createDirectories(dir)
        waitForLock(waitForLockMs, onShowRequested)?.let { return it }
        if (!askToShow || waitForLockMs != 0L) return InstanceStart.AlreadyRunning
        return when (askRunningToShow()) {
            ShowAnswer.Shown -> InstanceStart.AlreadyRunning
            // It is quitting: wait for it to end, then run.
            ShowAnswer.Quitting -> when (val first = waitForLock(quitWaitMs, onShowRequested)) {
                null -> InstanceStart.AlreadyRunning
                else -> if (mayRunAfterWaiting()) first else InstanceStart.AlreadyRunning.also { first.instance.close() }
            }
            // No answer: it may just have ended.
            ShowAnswer.NoAnswer -> waitForLock(0, onShowRequested) ?: InstanceStart.AlreadyRunning
        }
    }

    /** Takes the lock, trying for up to [waitMs]; null when another process still holds it. */
    private fun waitForLock(waitMs: Long, onShowRequested: () -> Unit): InstanceStart.First? {
        val deadline = System.currentTimeMillis() + waitMs
        while (true) {
            tryLock()?.let { (channel, lock) -> return InstanceStart.First(serve(channel, lock, onShowRequested)) }
            if (System.currentTimeMillis() >= deadline) return null
            Thread.sleep(LOCK_RETRY_MS)
        }
    }

    /** The lock when it is free; null while another process (or another start in this one) holds it. */
    private fun tryLock(): Pair<FileChannel, FileLock>? {
        val channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        val lock = try {
            channel.tryLock()
        } catch (_: OverlappingFileLockException) {
            null
        } catch (e: IOException) {
            channel.close()
            throw e
        }
        if (lock == null) {
            channel.close()
            return null
        }
        return channel to lock
    }

    private fun serve(channel: FileChannel, lock: FileLock, onShowRequested: () -> Unit): RunningInstance {
        val server = ServerSocket()
        server.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
        val token = UUID.randomUUID().toString()
        val quitting = Quitting()
        try {
            Files.writeString(portFile, "${server.localPort} $token")
        } catch (_: IOException) {
            // a full disk, say: a later start cannot ask this one to show its window, but the lock still holds it back
        }
        val listener = Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket -> answer(socket, token, quitting, onShowRequested) }
                } catch (_: IOException) {
                    // closed, or a caller that went away
                }
            }
        }, "requestify-single-instance").apply { isDaemon = true }
        listener.start()
        return RunningInstance(channel, lock, server, portFile, quitting)
    }

    private fun answer(socket: Socket, token: String, quitting: Quitting, onShowRequested: () -> Unit) {
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val line = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readLine()
        val out = PrintWriter(socket.getOutputStream(), true)
        if (line == "show $token" && quitting.begun) {
            out.println(QUITTING)
            quitting.aStartWaits()
        } else if (line == "show $token") {
            out.println("ok")
            onShowRequested()
        } else {
            out.println("no")
        }
    }

    private enum class ShowAnswer { Shown, Quitting, NoAnswer }

    /**
     * Tells the running one to show its window; it may still be starting, so this tries for a short while. Any answer
     * "ok" means it showed (an older version says nothing else); [QUITTING] that it is on its way out.
     */
    private fun askRunningToShow(): ShowAnswer {
        repeat(ASK_TRIES) {
            val parts = try {
                Files.readString(portFile).trim().split(" ")
            } catch (_: IOException) {
                emptyList()
            }
            val port = parts.getOrNull(0)?.toIntOrNull()
            val token = parts.getOrNull(1)
            if (port != null && token != null) {
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), SOCKET_TIMEOUT_MS)
                        socket.soTimeout = SOCKET_TIMEOUT_MS
                        PrintWriter(socket.getOutputStream(), true).println("show $token")
                        when (BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8)).readLine()) {
                            "ok" -> return ShowAnswer.Shown
                            QUITTING -> return ShowAnswer.Quitting
                        }
                    }
                } catch (_: IOException) {
                    // not listening yet
                }
            }
            Thread.sleep(ASK_RETRY_MS)
        }
        return ShowAnswer.NoAnswer
    }

    private companion object {
        const val LOCK_RETRY_MS = 100L
        const val ASK_TRIES = 20
        const val ASK_RETRY_MS = 100L
        const val SOCKET_TIMEOUT_MS = 1_000
        const val QUITTING = "quitting"

        /** How long a start waits for a quitting instance to end. */
        const val QUIT_WAIT_MS = 15_000L
    }
}

/** Whether the running Requestify is on its way out ([begun]), and how it ends for a later start that waits for that. */
internal class Quitting {
    @Volatile
    var begun = false

    /** Guarded by this: a later start was told to wait. */
    private var startWaits = false

    /** Guarded by this: ends this process at once; null while it ends by itself, or still has work to stop. */
    private var end: (() -> Unit)? = null

    fun aStartWaits() {
        val end = synchronized(this) {
            startWaits = true
            end
        }
        end?.invoke()
    }

    fun endForAStart(end: () -> Unit) {
        val waits = synchronized(this) {
            this.end = end
            startWaits
        }
        if (waits) end()
    }
}

/** The one running Requestify: holds the lock and answers later starts until [close]. */
class RunningInstance internal constructor(
    private val channel: FileChannel,
    private val lock: FileLock,
    private val server: ServerSocket,
    private val portFile: Path,
    private val quitting: Quitting,
) : AutoCloseable {
    /** Quit has begun: a later start is told so (it waits for this one to end) instead of showing this window. */
    fun markQuitting() {
        quitting.begun = true
    }

    /**
     * For an end that waits for the streamer (the fatal message): from now on a start that is told "quitting" calls
     * [end], which ends this process, so that start need not wait for a click. At once when one waits already.
     */
    fun endForAStart(end: () -> Unit) = quitting.endForAStart(end)

    override fun close() {
        try { server.close() } catch (_: IOException) {}
        try { Files.deleteIfExists(portFile) } catch (_: IOException) {}
        try { lock.release() } catch (_: IOException) {}
        try { channel.close() } catch (_: IOException) {}
    }
}
