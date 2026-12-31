// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.StrictMode
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated Android service process (`:g0`..`:g127`) that execs a handed-off Linux
 * program in place while preserving its `/dev/binder` FDs above guest FDs (`>= 900`).
 *
 * Because Android counts child processes of an app process against the 32 phantom-process
 * limit — but does NOT count bound Android service processes — running handed-off Linux
 * processes inside `GuestWorker` services avoids phantom-process termination on Android
 * 15–17 without needing Developer Options or ADB.
 */
open class GuestWorker : Service() {
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (Binder.getCallingUid() != Process.myUid()) return false

            if (code == TX_QUIT) {
                Process.killProcess(Process.myPid())
                return true
            }
            if (code != TX_RUN) return super.onTransact(code, data, reply, flags)

            val argv = data.createStringArray() ?: return false
            val env = data.createStringArray() ?: return false
            val fdCount = data.readInt()
            val fds = List(fdCount) { data.readFileDescriptor() }
            val targets = data.createIntArray() ?: IntArray(fds.size) { it }
            val goSocket = data.readFileDescriptor()
            val nice = data.readInt()
            val affinity = data.createByteArray()
            val pid = Process.myPid()
            reply?.writeInt(pid)

            // Defer commit-wait + exec onto the main looper so our Binder reply reaches
            // GuestWorkers first. The worker never execs unless GuestWorkers completes the
            // 2-phase commit handshake over `goSocket`, preventing duplicate execution.
            Handler(Looper.getMainLooper()).post {
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
                var reason = ""
                val committed = runCatching {
                    fun readByte(timeoutMs: Int): Int {
                        val poll = StructPollfd().apply {
                            fd = goSocket.fileDescriptor
                            events = OsConstants.POLLIN.toShort()
                        }
                        val ready = Os.poll(arrayOf(poll), timeoutMs)
                        val n = if (ready > 0) Os.read(goSocket.fileDescriptor, ByteArray(1), 0, 1) else -1
                        reason = "poll=$ready revents=${poll.revents} read=$n"
                        return n
                    }
                    // Phase 1: wait for commit byte; Phase 2: ack readiness; Phase 3: wait for final go.
                    readByte(GO_TIMEOUT_MS) == 1 &&
                        Os.write(goSocket.fileDescriptor, byteArrayOf(1), 0, 1) == 1 &&
                        readByte(-1) == 1
                }.getOrElse {
                    reason = it.toString()
                    false
                }
                runCatching { goSocket.close() }

                if (committed) {
                    execInPlace(argv, env, fds, targets, nice, affinity)
                } else {
                    Log.w(TAG, "Worker launch not committed ($reason); exiting without exec")
                    Process.killProcess(Process.myPid())
                }
            }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    /**
     * Stages binder FDs and guest FDs safely, configures scheduling and signal hygiene,
     * and replaces this worker process image via `Os.execve()`.
     */
    private fun execInPlace(
        argv: Array<String>,
        env: Array<String>,
        fds: List<ParcelFileDescriptor?>,
        targets: IntArray,
        nice: Int,
        affinity: ByteArray?,
    ) {
        try {
            val highestTarget = targets.maxOrNull() ?: 2
            val (binderTop, liveBinderFds) = keepBinderFdsOpen(maxOf(BINDER_FD_BASE, highestTarget + 1))

            // Move incoming FDs above all targets and binder FDs so dup2() cannot clobber another FD.
            val stagingBase = maxOf(MOVED_FD_BASE, highestTarget + 1, binderTop + 1)
            val staged = fds.map { pfd ->
                pfd?.let { Os.fcntlInt(it.fileDescriptor, OsConstants.F_DUPFD, stagingBase) }
            }

            // Guest handoffs defer FD placement to the spawn shell (PLACE_FDS) so replacing a low
            // FD number currently used by Android's libbinder threads cannot abort the worker
            // before execve() completes.
            val deferAll = env.any { it.startsWith("$DEFER_FDS_VAR=") }
            val deferredMoves = ArrayList<String>()
            val tableSpec = env.firstOrNull { it.startsWith("DDH_TABLE=") }
            val tableTarget = tableSpec?.removePrefix("DDH_TABLE=")?.substringBefore(':')?.toIntOrNull()
            var tableMovedTo: Int? = null

            staged.forEachIndexed { index, stagedFd ->
                if (stagedFd == null || index >= targets.size) return@forEachIndexed
                val pfd = ParcelFileDescriptor.adoptFd(stagedFd)
                keptFds.add(pfd)
                if (deferAll || targets[index] in liveBinderFds) {
                    if (targets[index] == tableTarget) {
                        tableMovedTo = stagedFd
                    } else {
                        deferredMoves.add("${targets[index]}:$stagedFd")
                    }
                    return@forEachIndexed
                }
                Os.dup2(pfd.fileDescriptor, targets[index])
                Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
            }

            val moveEnv = if (deferredMoves.isEmpty()) {
                emptyList()
            } else {
                listOf("$FD_MOVES_VAR=${deferredMoves.joinToString(" ")}")
            }

            // Start a new session so group signals (kill(0, sig)) cannot hit sibling app processes.
            runCatching { Os.setsid() }

            // Restore caller scheduling priority and CPU affinity instead of keeping TOP_APP_BOOST.
            runCatching { Process.setThreadPriority(nice) }
            if (affinity != null && affinity.isNotEmpty()) {
                runCatching { ThreadSignals.setAffinity(affinity) }
            }

            // Ignore Android's platform profiler signal (36) before execve so the guest inherits SIG_IGN.
            runCatching { ThreadSignals.ignoreSignal(ANDROID_PROFILER_SIGNAL) }

            val rewrittenTable = tableMovedTo?.let { movedFd ->
                "DDH_TABLE=$movedFd:" + tableSpec!!.removePrefix("DDH_TABLE=").substringAfter(':')
            }
            val sigMaskFallback = if (env.any { it.startsWith("DDH_SIGMASK=") }) {
                emptyList()
            } else {
                listOf("DDH_SIGMASK=0")
            }

            // Hold back BASH_ENV until PLACE_FDS has positioned stdin/stdout/stderr and extra FDs.
            val rewriteBashEnv: (String) -> String = { entry ->
                if (deferredMoves.isNotEmpty() && entry.startsWith("BASH_ENV=")) {
                    "$BASH_ENV_VAR=${entry.removePrefix("BASH_ENV=")}"
                } else {
                    entry
                }
            }

            val finalEnv = env
                .filterNot { entry ->
                    entry.startsWith("DDH_WORKER_PID=") ||
                        entry.startsWith("$DEFER_FDS_VAR=") ||
                        (rewrittenTable != null && entry.startsWith("DDH_TABLE="))
                }
                .map(rewriteBashEnv) +
                listOfNotNull(rewrittenTable) +
                sigMaskFallback +
                moveEnv +
                "DDH_WORKER_PID=${Process.myPid()}"

            Os.execve(argv[0], argv, finalEnv.toTypedArray())
        } catch (e: ErrnoException) {
            Log.e(TAG, "GuestWorker execve failed for ${argv.firstOrNull()}", e)
        } catch (e: Exception) {
            Log.e(TAG, "GuestWorker launch error", e)
        }
        Process.killProcess(Process.myPid())
    }

    /**
     * Duplicate `/dev/binder` FDs above [minFd] with `FD_CLOEXEC` cleared so Android
     * continues to recognize this process as a live bound service after `execve()`.
     * Returns `(highestDuplicatedFd, originalLiveBinderFdNumbers)`.
     */
    private fun keepBinderFdsOpen(minFd: Int): Pair<Int, Set<Int>> {
        var highest = minFd - 1
        val live = HashSet<Int>()
        File("/proc/self/fd").listFiles()?.forEach { link ->
            val target = runCatching { Os.readlink(link.path) }.getOrNull() ?: return@forEach
            if (target !in BINDER_DEVICES && !target.startsWith("/dev/binderfs/")) return@forEach
            val fdNum = link.name.toIntOrNull() ?: return@forEach
            val copy = runCatching { ParcelFileDescriptor.fromFd(fdNum) }.getOrNull() ?: return@forEach
            try {
                val dupFd = Os.fcntlInt(copy.fileDescriptor, OsConstants.F_DUPFD, minFd)
                highest = maxOf(highest, dupFd)
                live.add(fdNum)
            } finally {
                copy.close()
            }
        }
        return highest to live
    }

    companion object {
        const val TX_RUN = IBinder.FIRST_CALL_TRANSACTION
        const val TX_QUIT = IBinder.FIRST_CALL_TRANSACTION + 1

        /** Space-separated `target:source` FD pairs moved by the spawn shell after `execve()`. */
        const val FD_MOVES_VAR = "DDH_FD_MOVES"

        /** `BASH_ENV` held back until `PLACE_FDS` finishes relocating FDs. */
        const val BASH_ENV_VAR = "DDH_BASH_ENV"

        /** Signals that the spawn shell, not [GuestWorker], places all guest FDs. */
        const val DEFER_FDS_VAR = "DDH_DEFER_FDS"

        private const val GO_TIMEOUT_MS = 15_000
        private const val BINDER_FD_BASE = 900
        private const val MOVED_FD_BASE = 1200
        private const val ANDROID_PROFILER_SIGNAL = 36
        private const val TAG = "GuestWorker"
        private val BINDER_DEVICES = setOf("/dev/binder", "/dev/hwbinder", "/dev/vndbinder")
        private val keptFds = ArrayList<ParcelFileDescriptor>()

        fun isWorkerProcess(context: Context, processName: String?): Boolean {
            if (processName == null) return false
            val prefix = "${context.packageName}:g"
            return processName.startsWith(prefix) && processName.substring(prefix.length).all { it.isDigit() }
        }
    }
}

/**
 * Manages the 128-slot [GuestWorker] pool and speaks the exact `hook/handoff.c`
 * abstract-socket wire protocol (`droidlinux-spawn.<packageName>.<uid>`).
 *
 * Wire protocol summary (matching upstream `libddnatv-hook.so` `hook/handoff.c`):
 *  1. Client sends 4-byte big-endian JSON length + UTF-8 JSON body.
 *  2. If JSON contains `"fdchunks"`, client follows with 1-byte `'F'` packets carrying
 *     `SCM_RIGHTS` FD batches until `fds.length + (has("table") ? 1 : 0)` FDs arrive.
 *  3. If `"ack": true`, server replies `"pid <workerPid>\n"`, waits for `"go\n"`,
 *     commits the worker, and replies `"ok\n"` right before telling the worker to exec.
 *  4. When the worker dies, server reconstructs the POSIX wait status via
 *     `ApplicationExitInfo`, writes `(status, child)` into the shared `ddnatv-handoff`
 *     memfd entry at `64 + slot * 64 + 32`, and sends `SIGCHLD` to `parent`.
 */
object GuestWorkers {
    private const val TAG = "GuestWorkers"
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val RECEIVE_TIMEOUT_MS = 10_000L
    private const val ACK_TIMEOUT_MS = 5_000
    private const val ANSWER_TIMEOUT_MS = 5_000
    private const val MAX_REQUEST_BYTES = 8 shl 20
    private const val MAX_RECEIVING = 32
    private const val WARM_WORKERS = 2

    /** Shell preamble executed in the worker's bash before exec'ing the handed-off program. */
    internal const val PLACE_FDS =
        "for DDH_FD_MOVE in \${${GuestWorker.FD_MOVES_VAR}-}; do " +
            "eval \"exec \${DDH_FD_MOVE%%:*}<&\${DDH_FD_MOVE#*:} \${DDH_FD_MOVE#*:}<&-\"; done; " +
            "unset ${GuestWorker.FD_MOVES_VAR} DDH_FD_MOVE; " +
            "if [ -n \"\${${GuestWorker.BASH_ENV_VAR}+x}\" ]; then export BASH_ENV=\"\$${GuestWorker.BASH_ENV_VAR}\"; " +
            "unset ${GuestWorker.BASH_ENV_VAR}; if [ -r \"\$BASH_ENV\" ]; then . \"\$BASH_ENV\" || :; fi; fi;"

    private val workerClasses: List<Class<out GuestWorker>> = listOf(
        GuestWorker0::class.java, GuestWorker1::class.java, GuestWorker2::class.java, GuestWorker3::class.java,
        GuestWorker4::class.java, GuestWorker5::class.java, GuestWorker6::class.java, GuestWorker7::class.java,
        GuestWorker8::class.java, GuestWorker9::class.java, GuestWorker10::class.java, GuestWorker11::class.java,
        GuestWorker12::class.java, GuestWorker13::class.java, GuestWorker14::class.java, GuestWorker15::class.java,
        GuestWorker16::class.java, GuestWorker17::class.java, GuestWorker18::class.java, GuestWorker19::class.java,
        GuestWorker20::class.java, GuestWorker21::class.java, GuestWorker22::class.java, GuestWorker23::class.java,
        GuestWorker24::class.java, GuestWorker25::class.java, GuestWorker26::class.java, GuestWorker27::class.java,
        GuestWorker28::class.java, GuestWorker29::class.java, GuestWorker30::class.java, GuestWorker31::class.java,
        GuestWorker32::class.java, GuestWorker33::class.java, GuestWorker34::class.java, GuestWorker35::class.java,
        GuestWorker36::class.java, GuestWorker37::class.java, GuestWorker38::class.java, GuestWorker39::class.java,
        GuestWorker40::class.java, GuestWorker41::class.java, GuestWorker42::class.java, GuestWorker43::class.java,
        GuestWorker44::class.java, GuestWorker45::class.java, GuestWorker46::class.java, GuestWorker47::class.java,
        GuestWorker48::class.java, GuestWorker49::class.java, GuestWorker50::class.java, GuestWorker51::class.java,
        GuestWorker52::class.java, GuestWorker53::class.java, GuestWorker54::class.java, GuestWorker55::class.java,
        GuestWorker56::class.java, GuestWorker57::class.java, GuestWorker58::class.java, GuestWorker59::class.java,
        GuestWorker60::class.java, GuestWorker61::class.java, GuestWorker62::class.java, GuestWorker63::class.java,
        GuestWorker64::class.java, GuestWorker65::class.java, GuestWorker66::class.java, GuestWorker67::class.java,
        GuestWorker68::class.java, GuestWorker69::class.java, GuestWorker70::class.java, GuestWorker71::class.java,
        GuestWorker72::class.java, GuestWorker73::class.java, GuestWorker74::class.java, GuestWorker75::class.java,
        GuestWorker76::class.java, GuestWorker77::class.java, GuestWorker78::class.java, GuestWorker79::class.java,
        GuestWorker80::class.java, GuestWorker81::class.java, GuestWorker82::class.java, GuestWorker83::class.java,
        GuestWorker84::class.java, GuestWorker85::class.java, GuestWorker86::class.java, GuestWorker87::class.java,
        GuestWorker88::class.java, GuestWorker89::class.java, GuestWorker90::class.java, GuestWorker91::class.java,
        GuestWorker92::class.java, GuestWorker93::class.java, GuestWorker94::class.java, GuestWorker95::class.java,
        GuestWorker96::class.java, GuestWorker97::class.java, GuestWorker98::class.java, GuestWorker99::class.java,
        GuestWorker100::class.java, GuestWorker101::class.java, GuestWorker102::class.java, GuestWorker103::class.java,
        GuestWorker104::class.java, GuestWorker105::class.java, GuestWorker106::class.java, GuestWorker107::class.java,
        GuestWorker108::class.java, GuestWorker109::class.java, GuestWorker110::class.java, GuestWorker111::class.java,
        GuestWorker112::class.java, GuestWorker113::class.java, GuestWorker114::class.java, GuestWorker115::class.java,
        GuestWorker116::class.java, GuestWorker117::class.java, GuestWorker118::class.java, GuestWorker119::class.java,
        GuestWorker120::class.java, GuestWorker121::class.java, GuestWorker122::class.java, GuestWorker123::class.java,
        GuestWorker124::class.java, GuestWorker125::class.java, GuestWorker126::class.java, GuestWorker127::class.java,
    )

    private class WorkerSlot(val index: Int) {
        lateinit var connection: ServiceConnection
        val connected = CountDownLatch(1)
        @Volatile var binder: IBinder? = null
        @Volatile var pid: Int = -1
        @Volatile var session: Int = 0
        @Volatile var started: Boolean = false
        @Volatile var onExit: ((Int) -> Unit)? = null
        var launching: Boolean = false
        var endedLaunching: Boolean = false
    }

    private val slots = arrayOfNulls<WorkerSlot>(workerClasses.size)
    private val warmPool = ArrayDeque<WorkerSlot>()
    private val warming = AtomicBoolean(false)
    private val receivingCount = AtomicInteger(0)
    private val authorizing = Any()

    @Volatile private var warmTarget: Int = 0
    @Volatile private var sessionCounter: Int = 0
    @Volatile private var stoppedSession: Int = 0
    @Volatile private var serverSocket: LocalServerSocket? = null

    private val bindExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dl-worker-bind").apply { isDaemon = true }
    }

    fun socketName(context: Context): String =
        "droidlinux-spawn.${context.packageName}.${Process.myUid()}"

    fun currentSessionId(): Int = sessionCounter

    fun activeWorkerCount(): Int =
        synchronized(slots) { slots.count { it != null && it.started && it.pid > 0 } }

    /**
     * Starts a handoff session (returning its numeric ID for `DD_SPAWN_SESSION`),
     * pre-warms [WARM_WORKERS] worker slots, and opens the UID-verified spawn socket.
     */
    @Synchronized
    fun startServer(context: Context): Int {
        val app = context.applicationContext
        val sessionId = synchronized(slots) {
            warmTarget = WARM_WORKERS
            ++sessionCounter
        }
        refillWarmPool(app)

        if (serverSocket != null) return sessionId

        val name = socketName(app)
        val socket = try {
            LocalServerSocket(name)
        } catch (e: IOException) {
            Log.w(TAG, "Unable to bind handoff socket $name: ${e.message}")
            return sessionId
        }
        serverSocket = socket
        Thread({
            while (serverSocket === socket) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                if (receivingCount.incrementAndGet() > MAX_RECEIVING) {
                    receivingCount.decrementAndGet()
                    Log.w(TAG, "Refusing handoff request: $MAX_RECEIVING already receiving")
                    runCatching { client.close() }
                    continue
                }
                Thread({
                    var pending = true
                    val markReceived = {
                        if (pending) {
                            pending = false
                            receivingCount.decrementAndGet()
                        }
                    }
                    try {
                        handleHandoffClient(app, client, markReceived)
                    } catch (t: Throwable) {
                        Log.w(TAG, "Guest handoff client error: ${t.message}")
                    } finally {
                        markReceived()
                    }
                }, "dl-handoff-client").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "dl-handoff-server").apply {
            isDaemon = true
            start()
        }
        return sessionId
    }

    /**
     * Stops the handoff listener, dismisses warm workers, and terminates active guest workers.
     */
    @Synchronized
    fun stopAll(context: Context) {
        val app = context.applicationContext
        runCatching { serverSocket?.close() }
        serverSocket = null

        val active = synchronized(authorizing) {
            synchronized(slots) {
                stoppedSession = maxOf(stoppedSession, sessionCounter)
                warmTarget = 0
                warmPool.clear()
                slots.mapIndexedNotNull { idx, slot ->
                    slots[idx] = null
                    slot
                }
            }
        }
        active.forEach { slot ->
            if (slot.pid > 0) {
                runCatching { Process.killProcess(slot.pid) }
            } else {
                dismissWorker(app, slot)
            }
            runCatching { app.unbindService(slot.connection) }
        }
    }

    /**
     * Builds the wrapper bash arguments executed inside the worker before `exec`ing
     * the handed-off guest binary. Preserves `argv[0]` when `file` differs from `argv[0]`.
     */
    internal fun spawnArgs(cwd: String, file: String, argv: List<String>): List<String> =
        if (file.isNotEmpty()) {
            listOf(
                "-c",
                "trap '' 36; $PLACE_FDS unset DDH_WRAPPER; cd -- \"\$1\" 2>/dev/null; a=\$2; f=\$3; shift 3; exec -a \"\$a\" \"\$f\" \"\$@\"",
                "droidlinux-spawn",
                cwd,
                argv[0],
                file,
            ) + argv.drop(1)
        } else {
            listOf(
                "-c",
                "trap '' 36; $PLACE_FDS unset DDH_WRAPPER; cd -- \"\$1\" 2>/dev/null; shift; exec \"\$@\"",
                "droidlinux-spawn",
                cwd,
            ) + argv
        }

    /**
     * Ensures `LD_PRELOAD` still contains `libddnatv-hook.so` so the worker's bash
     * resolves guest paths against [root] even when a guest process cleared `LD_PRELOAD`.
     */
    internal fun prepareHandoffEnvironment(env: MutableMap<String, String>, root: File) {
        val current = env["LD_PRELOAD"].orEmpty().split(':', ' ').filter { it.isNotEmpty() }
        val hookName = NativeGuest.HOOK_REL_PATH.substringAfterLast('/')
        if (current.any { it == hookName || it.endsWith("/$hookName") }) return
        val hookPath = NativeGuest.hook(root).path
        env["LD_PRELOAD"] = (listOf(hookPath) + current).joinToString(":")
    }

    /**
     * Converts an Android [ApplicationExitInfo] reason/status pair into a POSIX wait status
     * (`exitCode << 8` or `signalNumber`), or null while Android is still recording it.
     */
    internal fun waitStatus(reason: Int, status: Int): Int? = when {
        reason == ApplicationExitInfo.REASON_EXIT_SELF -> (status and 0xff) shl 8
        status in 1..64 -> status and 0x7f
        else -> null
    }

    /** Human-readable summary of a POSIX wait status for logs. */
    internal fun endCode(status: Int): String = when {
        status < 0 -> "status unknown"
        status and 0x7f == 0 -> "exit ${(status shr 8) and 0xff}"
        else -> "signal ${status and 0x7f}"
    }

    /**
     * Full `hook/handoff.c` socket request handler.
     */
    private fun handleHandoffClient(app: Context, client: LocalSocket, onReceived: () -> Unit) {
        client.use { sock ->
            if (sock.peerCredentials.uid != Process.myUid()) return

            val deadline = SystemClock.elapsedRealtime() + RECEIVE_TIMEOUT_MS
            fun applyRemainingTimeout() {
                val left = deadline - SystemClock.elapsedRealtime()
                if (left <= 0L) throw SocketTimeoutException("Handoff request timed out")
                sock.soTimeout = left.toInt()
            }

            val input = DataInputStream(sock.inputStream)
            val out = sock.outputStream
            val fds = ArrayList<ParcelFileDescriptor>()

            fun takeAncillaryFds() {
                val received = sock.ancillaryFileDescriptors.orEmpty()
                try {
                    received.forEach { rawFd -> fds.add(ParcelFileDescriptor.dup(rawFd)) }
                } finally {
                    received.forEach { rawFd -> runCatching { Os.close(rawFd) } }
                }
            }

            fun readFullyCapturingFds(buf: ByteArray) {
                var offset = 0
                while (offset < buf.size) {
                    applyRemainingTimeout()
                    val n = input.read(buf, offset, buf.size - offset)
                    takeAncillaryFds()
                    if (n < 0) throw EOFException("Handoff request ended at $offset/${buf.size} bytes")
                    offset += n
                }
            }

            var handedOver = false
            try {
                // Phase 1: Read 4-byte BE length + JSON payload.
                val lenBytes = ByteArray(4).also { readFullyCapturingFds(it) }
                val length = ByteBuffer.wrap(lenBytes).int
                if (length !in 1..MAX_REQUEST_BYTES) {
                    Log.w(TAG, "Refused handoff request of $length bytes")
                    return
                }
                val payload = ByteArray(length).also { readFullyCapturingFds(it) }
                val request = JSONObject(String(payload, Charsets.UTF_8))

                // Phase 2: Read follow-up SCM_RIGHTS FD chunks (each preceded by a 1-byte 'F' marker).
                if (request.has("fdchunks")) {
                    val expectedFds = (request.optJSONArray("fds")?.length() ?: 0) +
                        (if (request.has("table")) 1 else 0)
                    while (fds.size < expectedFds) {
                        applyRemainingTimeout()
                        if (input.read() < 0) {
                            throw EOFException("Handoff FDs ended at ${fds.size}/$expectedFds")
                        }
                        takeAncillaryFds()
                    }
                } else {
                    takeAncillaryFds()
                }
                onReceived()

                // Phase 3: Decode argv, envlist/env, target FD numbers, and handoff table FD.
                val argvArr = request.getJSONArray("argv")
                val argv = List(argvArr.length()) { argvArr.getString(it) }
                val env = LinkedHashMap<String, String>()
                request.optJSONObject("env")?.let { obj ->
                    obj.keys().forEach { key -> env[key] = obj.getString(key) }
                }
                request.optJSONArray("envlist")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val parts = arr.getString(i).split('=', limit = 2)
                        if (parts.size == 2) env[parts[0]] = parts[1]
                    }
                }
                // Strip parent process's own DDH_* state before installing this child's state.
                env.keys.removeAll { it.startsWith("DDH_") }

                val cwd = request.optString("cwd", "/")
                val waitForExit = request.optBoolean("wait", false)
                val rawFile = request.optString("file", "")
                val file = if (rawFile.isNotEmpty() && '/' !in rawFile) "./$rawFile" else rawFile

                val tableIndex = request.optInt("table", -1)
                val targetNumbers = request.optJSONArray("fds")?.let { arr ->
                    IntArray(arr.length()) { arr.getInt(it) }
                } ?: IntArray(3) { it }

                val tablePfd = fds.getOrNull(tableIndex)?.takeIf { pfd ->
                    runCatching { Os.readlink("/proc/self/fd/${pfd.fd}") }
                        .getOrNull()
                        ?.contains("ddnatv-handoff") == true
                }
                val tableSlot = request.optInt("slot", -1)
                val parentPid = request.optInt("parent", -1)
                val childPid = request.optInt("child", -1)

                var programFds = fds.filterIndexed { idx, _ -> idx != tableIndex }
                var targets = targetNumbers
                if (tablePfd != null && tableSlot >= 0) {
                    val tableFd = (targetNumbers.maxOrNull() ?: 2) + 1
                    programFds = programFds + tablePfd
                    targets = targetNumbers + tableFd
                    env["DDH_TABLE"] = "$tableFd:$tableSlot:$parentPid:$childPid"
                }

                val root = env["DDNATV_ROOT"]?.let(::File) ?: LinuxRuntime.rootDir(app)
                if (argv.isEmpty() || !root.isDirectory) {
                    out.write("error no guest root or program\n".toByteArray())
                    out.flush()
                    return
                }

                prepareHandoffEnvironment(env, root)
                val bashGuest = if (File(root, "usr/bin/bash").isFile) "/usr/bin/bash" else "/bin/bash"
                val command = NativeGuest.buildNativeCommand(root, bashGuest, spawnArgs(cwd, file, argv))
                env["DDNATV_REAL_EXE"] = File(root, bashGuest.removePrefix("/")).path

                // Forward POSIX process state restored by hook/handoff.c inside the exec'd guest.
                if (request.has("sigign")) env["DDH_SIGIGN"] = request.getLong("sigign").toString()
                if (request.has("nofile")) {
                    env["DDH_NOFILE"] = request.getLong("nofile").toString() +
                        (if (request.has("nofilemax")) ":" + request.getLong("nofilemax") else "")
                }
                if (request.has("umask")) env["DDH_UMASK"] = request.getLong("umask").toString()
                if (request.has("pgid")) env["DDH_PGID"] = request.getLong("pgid").toString()
                if (request.has("anchor")) env["DDH_ANCHOR"] = request.getLong("anchor").toString()
                if (request.has("pstart")) env["DDH_PSTART"] = request.getLong("pstart").toString()
                if (request.has("astart")) env["DDH_ASTART"] = request.getLong("astart").toString()
                env["DDH_SIGMASK"] = request.optLong("sigmask", 0L).toString()
                env["DDH_WRAPPER"] = "1"
                env[GuestWorker.DEFER_FDS_VAR] = "1"

                // Phase 4: Launch in a GuestWorker with 2-phase ack ("pid N\n" -> "go\n" -> "ok\n").
                val ack = request.optBoolean("ack", false)
                val reqSession = request.optInt("session", sessionCounter).coerceAtLeast(1)
                val peerPid = sock.peerCredentials.pid
                val nice = runCatching { Process.getThreadPriority(peerPid) }
                    .getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
                val affinity = if (peerPid > 0) ThreadSignals.getAffinity(peerPid) else null

                val exited = CountDownLatch(1)
                var exitStatus = -1
                var workerPid = -1
                var answeredPid = false
                var confirmedToHook = false

                val pid = startInWorker(
                    app = app,
                    argv = command,
                    env = env.map { (k, v) -> "$k=$v" },
                    fds = programFds,
                    targets = targets,
                    ownerSession = reqSession,
                    nice = nice,
                    affinity = affinity,
                    commit = { startedPid ->
                        workerPid = startedPid
                        if (!ack) return@startInWorker true
                        runCatching {
                            out.write("pid $startedPid\n".toByteArray())
                            out.flush()
                            answeredPid = true
                            sock.soTimeout = ACK_TIMEOUT_MS
                            val line = StringBuilder()
                            var eol = false
                            while (!eol) {
                                val ch = input.read()
                                if (ch < 0) break
                                if (ch == '\n'.code) eol = true else line.append(ch.toChar())
                            }
                            eol && line.toString() == "go"
                        }.getOrDefault(false)
                    },
                    confirmed = {
                        !ack || runCatching {
                            out.write("ok\n".toByteArray())
                            out.flush()
                            confirmedToHook = true
                        }.isSuccess
                    },
                    onExit = { status ->
                        exitStatus = status
                        if (tablePfd != null && tableSlot >= 0) {
                            reportExitToTable(tablePfd, tableSlot, status, parentPid, childPid, workerPid)
                        }
                        exited.countDown()
                    },
                )

                handedOver = true
                programFds.filter { it !== tablePfd }.forEach { runCatching { it.close() } }
                if (pid <= 0) {
                    runCatching { tablePfd?.close() }
                }

                if (!answeredPid) {
                    val replyLine = if (pid > 0) "pid $pid\n" else "error no worker\n"
                    runCatching {
                        out.write(replyLine.toByteArray())
                        out.flush()
                    }
                } else if (!confirmedToHook) {
                    runCatching {
                        out.write("error not started\n".toByteArray())
                        out.flush()
                    }
                }

                if (pid > 0 && waitForExit) {
                    exited.await()
                    val code = when {
                        exitStatus < 0 -> 1
                        exitStatus and 0x7f == 0 -> (exitStatus shr 8) and 0xff
                        else -> 128 + (exitStatus and 0x7f)
                    }
                    runCatching {
                        out.write("exit $code\n".toByteArray())
                        out.flush()
                    }
                }
            } finally {
                if (!handedOver) {
                    fds.forEach { runCatching { it.close() } }
                }
            }
        }
    }

    /**
     * Dispatches [argv] into a free/warm [GuestWorker] using the 2-phase `go` socketpair commit.
     */
    private fun startInWorker(
        app: Context,
        argv: List<String>,
        env: List<String>,
        fds: List<ParcelFileDescriptor>,
        targets: IntArray,
        ownerSession: Int,
        nice: Int,
        affinity: ByteArray?,
        commit: (Int) -> Boolean,
        confirmed: () -> Boolean,
        onExit: (Int) -> Unit,
    ): Int {
        if (ownerSession <= stoppedSession) return -1
        val slot = takeWarmWorker() ?: bindWorker(app, CONNECT_TIMEOUT_MS) ?: return -1
        slot.session = ownerSession
        slot.onExit = onExit
        refillWarmPool(app)

        var goPair: Array<ParcelFileDescriptor>? = null
        var data: Parcel? = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            goPair = ParcelFileDescriptor.createSocketPair()
            data!!.writeStringArray(argv.toTypedArray())
            data.writeStringArray(env.toTypedArray())
            data.writeInt(fds.size)
            fds.forEach { data.writeFileDescriptor(it.fileDescriptor) }
            data.writeIntArray(targets)
            data.writeFileDescriptor(goPair[0].fileDescriptor)
            data.writeInt(nice)
            data.writeByteArray(affinity)

            val service = checkNotNull(slot.binder)
            check(service.transact(GuestWorker.TX_RUN, data, reply, 0))
            data.recycle()
            data = null
            goPair[0].close()

            val pid = reply.readInt()
            if (ownerSession <= stoppedSession || !commit(pid)) {
                releaseSlot(app, slot)
                return -1
            }

            val live = synchronized(slots) {
                (slots[slot.index] === slot && ownerSession > stoppedSession).also { ok ->
                    if (ok) {
                        slot.pid = pid
                        slot.launching = true
                    }
                }
            }
            if (!live) {
                releaseSlot(app, slot)
                return -1
            }

            // Phase 1: signal commit and wait for worker's readiness ack byte.
            Os.write(goPair[1].fileDescriptor, byteArrayOf(1), 0, 1)
            val poll = StructPollfd().apply {
                fd = goPair[1].fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            val answered = Os.poll(arrayOf(poll), ANSWER_TIMEOUT_MS) > 0 &&
                Os.read(goPair[1].fileDescriptor, ByteArray(1), 0, 1) == 1

            // Phase 2: confirm to hook ("ok\n"), then give worker final go byte.
            val accepted = answered && synchronized(authorizing) {
                if (ownerSession <= stoppedSession || !confirmed()) {
                    false
                } else {
                    Os.write(goPair[1].fileDescriptor, byteArrayOf(1), 0, 1) == 1
                }
            }

            val endedWhileLaunching = synchronized(slots) {
                slot.launching = false
                if (accepted && !slot.endedLaunching) {
                    slot.started = true
                }
                accepted && slot.endedLaunching
            }
            if (!accepted) {
                releaseSlot(app, slot)
                return -1
            }
            if (endedWhileLaunching) {
                reportWorkerExit(app, slot)
            }
            return pid
        } catch (e: Exception) {
            Log.w(TAG, "Worker ${slot.index} failed to launch ${argv.firstOrNull()}: ${e.message}")
            synchronized(slots) { slot.launching = false }
            releaseSlot(app, slot)
            return -1
        } finally {
            data?.recycle()
            reply.recycle()
            goPair?.forEach { runCatching { it.close() } }
        }
    }

    /**
     * Writes an 8-byte `(waitStatus, childPid)` report into the shared `ddnatv-handoff`
     * memfd entry at `64 + slot * 64 + 32` and notifies the guest parent with `SIGCHLD`.
     */
    private fun reportExitToTable(
        table: ParcelFileDescriptor,
        slot: Int,
        status: Int,
        parent: Int,
        child: Int,
        worker: Int,
    ) {
        runCatching {
            val entryOffset = 64L + slot * 64L
            val head = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
            Os.pread(table.fileDescriptor, head, entryOffset)
            val entryChild = head.getInt(0)
            val entryReal = head.getInt(4)
            val entryParent = head.getInt(8)
            val entryState = head.getInt(12)
            if (entryChild != child || entryParent != parent ||
                (entryReal != 0 && entryReal != worker) || entryState !in 1..4
            ) {
                return@runCatching
            }
            val report = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder())
                .putInt(0, if (status < 0) 1 shl 8 else status)
                .putInt(4, child)
            Os.pwrite(table.fileDescriptor, report, entryOffset + 32L)
            if (parent > 0) {
                Process.sendSignal(parent, OsConstants.SIGCHLD)
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to report worker exit to handoff table: ${err.message}")
        }
        runCatching { table.close() }
    }

    private fun takeWarmWorker(): WorkerSlot? = synchronized(slots) {
        while (warmPool.isNotEmpty()) {
            val slot = warmPool.removeFirst()
            if (slots[slot.index] === slot && slot.binder?.isBinderAlive == true) {
                return slot
            }
        }
        null
    }

    private fun refillWarmPool(app: Context) {
        if (warmTarget <= 0 || !warming.compareAndSet(false, true)) return
        Thread({
            try {
                while (true) {
                    val missing = synchronized(slots) { (warmTarget - warmPool.size).coerceAtLeast(0) }
                    if (missing <= 0) break
                    val fresh = (1..missing).mapNotNull { bindWorkerAsync(app) }
                    if (fresh.isEmpty()) break
                    var keptAny = false
                    for (slot in fresh) {
                        if (!slot.connected.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                            releaseSlot(app, slot)
                            continue
                        }
                        val kept = synchronized(slots) {
                            (slots[slot.index] === slot && warmTarget > 0 && warmPool.size < warmTarget)
                                .also { if (it) warmPool.addLast(slot) }
                        }
                        if (kept) keptAny = true else dismissWorker(app, slot)
                    }
                    if (!keptAny) break
                }
            } finally {
                warming.set(false)
            }
        }, "dl-worker-warm").apply {
            isDaemon = true
            start()
        }
    }

    private fun bindWorker(app: Context, timeoutMs: Long): WorkerSlot? =
        bindWorkerAsync(app)?.takeIf { slot ->
            slot.connected.await(timeoutMs, TimeUnit.MILLISECONDS).also { ok ->
                if (!ok) releaseSlot(app, slot)
            }
        }

    private fun bindWorkerAsync(app: Context): WorkerSlot? {
        val slot = synchronized(slots) {
            val freeIdx = slots.indexOfFirst { it == null }
            if (freeIdx < 0) return null
            WorkerSlot(freeIdx).also { slots[freeIdx] = it }
        }

        slot.connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                slot.binder = service
                slot.connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = releaseSlot(app, slot)

            override fun onBindingDied(name: ComponentName) = releaseSlot(app, slot)
        }

        val bound = runCatching {
            app.bindService(
                Intent(app, workerClasses[slot.index]),
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                bindExecutor,
                slot.connection,
            )
        }.getOrDefault(false)

        if (!bound) {
            releaseSlot(app, slot)
            return null
        }
        return slot
    }

    private fun dismissWorker(app: Context, slot: WorkerSlot) {
        val data = Parcel.obtain()
        val sentQuit = try {
            slot.binder?.transact(GuestWorker.TX_QUIT, data, null, IBinder.FLAG_ONEWAY) == true
        } catch (_: Exception) {
            false
        } finally {
            data.recycle()
        }
        if (!sentQuit) {
            releaseSlot(app, slot)
        }
    }

    private fun releaseSlot(app: Context, slot: WorkerSlot) {
        var shouldReport = false
        val removed = synchronized(slots) {
            warmPool.remove(slot)
            if (slot.launching) {
                slot.endedLaunching = true
            } else {
                shouldReport = slot.started
            }
            (slots[slot.index] === slot).also { match ->
                if (match) slots[slot.index] = null
            }
        }
        if (!removed) return
        runCatching { app.unbindService(slot.connection) }
        if (shouldReport) {
            reportWorkerExit(app, slot)
        }
    }

    private fun reportWorkerExit(app: Context, slot: WorkerSlot) {
        val callback = slot.onExit ?: return
        Thread({
            val status = queryExitStatus(app, slot.pid)
            Log.d(TAG, "Worker ${slot.index} (pid ${slot.pid}) ended: ${endCode(status)}")
            callback(status)
        }, "dl-worker-exit").apply {
            isDaemon = true
            start()
        }
    }

    private fun queryExitStatus(app: Context, pid: Int): Int {
        if (pid <= 0) return -1
        val am = app.getSystemService(ActivityManager::class.java) ?: return -1
        var recorded = false
        repeat(20) {
            val info = runCatching {
                am.getHistoricalProcessExitReasons(app.packageName, pid, 1).firstOrNull()
            }.getOrNull()
            if (info != null) {
                recorded = true
                waitStatus(info.reason, info.status)?.let { return it }
            }
            runCatching { Thread.sleep(50) }
        }
        return if (recorded) OsConstants.SIGKILL else -1
    }
}

// 128 distinct service subclasses mapped to :g0..:g127 in AndroidManifest.xml.
class GuestWorker0 : GuestWorker()
class GuestWorker1 : GuestWorker()
class GuestWorker2 : GuestWorker()
class GuestWorker3 : GuestWorker()
class GuestWorker4 : GuestWorker()
class GuestWorker5 : GuestWorker()
class GuestWorker6 : GuestWorker()
class GuestWorker7 : GuestWorker()
class GuestWorker8 : GuestWorker()
class GuestWorker9 : GuestWorker()
class GuestWorker10 : GuestWorker()
class GuestWorker11 : GuestWorker()
class GuestWorker12 : GuestWorker()
class GuestWorker13 : GuestWorker()
class GuestWorker14 : GuestWorker()
class GuestWorker15 : GuestWorker()
class GuestWorker16 : GuestWorker()
class GuestWorker17 : GuestWorker()
class GuestWorker18 : GuestWorker()
class GuestWorker19 : GuestWorker()
class GuestWorker20 : GuestWorker()
class GuestWorker21 : GuestWorker()
class GuestWorker22 : GuestWorker()
class GuestWorker23 : GuestWorker()
class GuestWorker24 : GuestWorker()
class GuestWorker25 : GuestWorker()
class GuestWorker26 : GuestWorker()
class GuestWorker27 : GuestWorker()
class GuestWorker28 : GuestWorker()
class GuestWorker29 : GuestWorker()
class GuestWorker30 : GuestWorker()
class GuestWorker31 : GuestWorker()
class GuestWorker32 : GuestWorker()
class GuestWorker33 : GuestWorker()
class GuestWorker34 : GuestWorker()
class GuestWorker35 : GuestWorker()
class GuestWorker36 : GuestWorker()
class GuestWorker37 : GuestWorker()
class GuestWorker38 : GuestWorker()
class GuestWorker39 : GuestWorker()
class GuestWorker40 : GuestWorker()
class GuestWorker41 : GuestWorker()
class GuestWorker42 : GuestWorker()
class GuestWorker43 : GuestWorker()
class GuestWorker44 : GuestWorker()
class GuestWorker45 : GuestWorker()
class GuestWorker46 : GuestWorker()
class GuestWorker47 : GuestWorker()
class GuestWorker48 : GuestWorker()
class GuestWorker49 : GuestWorker()
class GuestWorker50 : GuestWorker()
class GuestWorker51 : GuestWorker()
class GuestWorker52 : GuestWorker()
class GuestWorker53 : GuestWorker()
class GuestWorker54 : GuestWorker()
class GuestWorker55 : GuestWorker()
class GuestWorker56 : GuestWorker()
class GuestWorker57 : GuestWorker()
class GuestWorker58 : GuestWorker()
class GuestWorker59 : GuestWorker()
class GuestWorker60 : GuestWorker()
class GuestWorker61 : GuestWorker()
class GuestWorker62 : GuestWorker()
class GuestWorker63 : GuestWorker()
class GuestWorker64 : GuestWorker()
class GuestWorker65 : GuestWorker()
class GuestWorker66 : GuestWorker()
class GuestWorker67 : GuestWorker()
class GuestWorker68 : GuestWorker()
class GuestWorker69 : GuestWorker()
class GuestWorker70 : GuestWorker()
class GuestWorker71 : GuestWorker()
class GuestWorker72 : GuestWorker()
class GuestWorker73 : GuestWorker()
class GuestWorker74 : GuestWorker()
class GuestWorker75 : GuestWorker()
class GuestWorker76 : GuestWorker()
class GuestWorker77 : GuestWorker()
class GuestWorker78 : GuestWorker()
class GuestWorker79 : GuestWorker()
class GuestWorker80 : GuestWorker()
class GuestWorker81 : GuestWorker()
class GuestWorker82 : GuestWorker()
class GuestWorker83 : GuestWorker()
class GuestWorker84 : GuestWorker()
class GuestWorker85 : GuestWorker()
class GuestWorker86 : GuestWorker()
class GuestWorker87 : GuestWorker()
class GuestWorker88 : GuestWorker()
class GuestWorker89 : GuestWorker()
class GuestWorker90 : GuestWorker()
class GuestWorker91 : GuestWorker()
class GuestWorker92 : GuestWorker()
class GuestWorker93 : GuestWorker()
class GuestWorker94 : GuestWorker()
class GuestWorker95 : GuestWorker()
class GuestWorker96 : GuestWorker()
class GuestWorker97 : GuestWorker()
class GuestWorker98 : GuestWorker()
class GuestWorker99 : GuestWorker()
class GuestWorker100 : GuestWorker()
class GuestWorker101 : GuestWorker()
class GuestWorker102 : GuestWorker()
class GuestWorker103 : GuestWorker()
class GuestWorker104 : GuestWorker()
class GuestWorker105 : GuestWorker()
class GuestWorker106 : GuestWorker()
class GuestWorker107 : GuestWorker()
class GuestWorker108 : GuestWorker()
class GuestWorker109 : GuestWorker()
class GuestWorker110 : GuestWorker()
class GuestWorker111 : GuestWorker()
class GuestWorker112 : GuestWorker()
class GuestWorker113 : GuestWorker()
class GuestWorker114 : GuestWorker()
class GuestWorker115 : GuestWorker()
class GuestWorker116 : GuestWorker()
class GuestWorker117 : GuestWorker()
class GuestWorker118 : GuestWorker()
class GuestWorker119 : GuestWorker()
class GuestWorker120 : GuestWorker()
class GuestWorker121 : GuestWorker()
class GuestWorker122 : GuestWorker()
class GuestWorker123 : GuestWorker()
class GuestWorker124 : GuestWorker()
class GuestWorker125 : GuestWorker()
class GuestWorker126 : GuestWorker()
class GuestWorker127 : GuestWorker()
