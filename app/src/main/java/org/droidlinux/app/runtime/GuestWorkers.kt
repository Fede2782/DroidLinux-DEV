/*
 * DroidLinux - GuestWorker0..GuestWorker127 service pool & handoff server
 * for Android phantom-process limit bypass (no Developer Options or ADB needed).
 *
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * app/src/main/java/com/droiddeck/launcher/runtime/GuestWorkers.kt,
 * Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.runtime

import android.app.ActivityManager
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
import android.os.RemoteException
import android.os.StrictMode
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated worker process (:g0..:g127) that execs a guest Linux program in place while
 * duplicating its /dev/binder FD above the guest FD range (>= 900) so Android AMS continues
 * tracking it as a bound service process instead of counting it against the 32 phantom-process cap.
 */
open class GuestWorker : Service() {
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (getCallingUid() != Process.myUid()) return false
            if (code == QUIT) {
                Process.killProcess(Process.myPid())
                return true
            }
            if (code == PLACED) {
                reply?.writeInt(if (awaitPlacement()) 1 else 0)
                return true
            }
            if (code != RUN) return super.onTransact(code, data, reply, flags)

            val argv = data.createStringArray() ?: return false
            val env = data.createStringArray() ?: return false
            val fds = List(data.readInt()) { data.readFileDescriptor() }
            val targets = data.createIntArray() ?: IntArray(fds.size) { it }
            val fillBinderFd = data.readInt() != 0
            val go = data.readFileDescriptor()
            val (nice, affinity) = readRunScheduling(data)
            val pid = Process.myPid()
            reply?.writeInt(pid)
            reply?.writeLong(HostWatchdog.selfStartTicks(pid))

            Handler(Looper.getMainLooper()).post {
                StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
                val committed = runCatching {
                    fun readByte(timeoutMs: Int): Int {
                        val poll = StructPollfd().apply {
                            fd = go.fileDescriptor
                            events = OsConstants.POLLIN.toShort()
                        }
                        val ready = Os.poll(arrayOf(poll), timeoutMs)
                        return if (ready > 0) Os.read(go.fileDescriptor, ByteArray(1), 0, 1) else -1
                    }
                    readByte(GO_TIMEOUT_MS) == 1 &&
                        Os.write(go.fileDescriptor, byteArrayOf(1), 0, 1) == 1 &&
                        readByte(-1) == 1
                }.getOrDefault(false)
                runCatching { go.close() }
                if (committed) {
                    exec(argv, env, fds, targets, fillBinderFd, nice, affinity)
                } else {
                    Process.killProcess(Process.myPid())
                }
            }
            return true
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        runCatching { ThreadSignals.prepare() }
        return binder
    }

    private fun exec(
        argv: Array<String>,
        env: Array<String>,
        fds: List<ParcelFileDescriptor?>,
        targets: IntArray,
        fillBinderFd: Boolean,
        nice: Int,
        affinity: ByteArray?,
    ) {
        try {
            val top = targets.maxOrNull() ?: 2
            val (binderTop, binderFd, liveBinderFds) = keepBinderOpen(maxOf(BINDER_FDS, top + 1))
            val above = maxOf(MOVED_FDS, top + 1, binderTop + 1)
            val moved = fds.map { pfd -> pfd?.let { Os.fcntlInt(it.fileDescriptor, OsConstants.F_DUPFD, above) } }
            val deferAll = env.any { it.startsWith("$DEFER_FDS_VAR=") }
            val deferred = ArrayList<String>()
            val tableSpec = env.firstOrNull { it.startsWith("DDH_TABLE=") }
            val tableTarget = tableSpec?.removePrefix("DDH_TABLE=")?.substringBefore(':')?.toIntOrNull()
            var tableAt: Int? = null

            moved.forEachIndexed { i, fd ->
                if (fd == null || i >= targets.size) return@forEachIndexed
                val source = ParcelFileDescriptor.adoptFd(fd).also { kept.add(it) }.fileDescriptor
                if (!fillBinderFd && (deferAll || targets[i] in liveBinderFds)) {
                    if (targets[i] == tableTarget) tableAt = fd else deferred.add("${targets[i]}:$fd")
                    return@forEachIndexed
                }
                Os.dup2(source, targets[i])
                Os.fcntlInt(source, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
            }

            val moves = if (deferred.isEmpty()) emptyList() else listOf("$FD_MOVES_VAR=${deferred.joinToString(" ")}")
            runCatching { Os.setsid() }

            val fill: (String) -> String = { arg ->
                if (!fillBinderFd) arg
                else if (arg == BINDER_FD_TOKEN || arg == LEGACY_BINDER_FD_TOKEN) binderFd.toString()
                else if (arg.endsWith("=$BINDER_FD_TOKEN")) arg.removeSuffix(BINDER_FD_TOKEN) + binderFd
                else if (arg.endsWith("=$LEGACY_BINDER_FD_TOKEN")) arg.removeSuffix(LEGACY_BINDER_FD_TOKEN) + binderFd
                else arg
            }
            val mask = if (env.any { it.startsWith("DDH_SIGMASK=") }) emptyList() else listOf("DDH_SIGMASK=0")
            runCatching { Process.setThreadPriority(nice) }
            if (affinity != null && affinity.isNotEmpty()) {
                runCatching { ThreadSignals.setAffinity(affinity) }
            }
            // Ignore Android's platform profiler signal 36 before execve so guest processes inherit SIG_IGN.
            runCatching { ThreadSignals.ignoreSignal(ANDROID_PROFILER_SIGNAL) }

            val table = tableAt?.let { at ->
                "DDH_TABLE=$at:" + tableSpec!!.removePrefix("DDH_TABLE=").substringAfter(':')
            }
            val startup: (String) -> String = { v ->
                if (deferred.isNotEmpty() && v.startsWith("BASH_ENV=")) {
                    "$BASH_ENV_VAR=" + v.removePrefix("BASH_ENV=")
                } else {
                    v
                }
            }
            val finalEnv = env.filterNot {
                it.startsWith("DDH_WORKER_PID=") ||
                    it.startsWith("$DEFER_FDS_VAR=") ||
                    (table != null && it.startsWith("DDH_TABLE="))
            }.map(fill).map(startup) + listOfNotNull(table) + mask + moves + "DDH_WORKER_PID=${Process.myPid()}"

            Os.execve(argv[0], argv.map(fill).toTypedArray(), finalEnv.toTypedArray())
        } catch (e: ErrnoException) {
            Log.e(TAG, "Failed to exec ${argv.firstOrNull()}", e)
        }
        Process.killProcess(Process.myPid())
    }

    private fun keepBinderOpen(from: Int): Triple<Int, Int, Set<Int>> {
        var highest = from - 1
        var binder = -1
        val live = HashSet<Int>()
        File("/proc/self/fd").listFiles()?.forEach { link ->
            val target = runCatching { Os.readlink(link.path) }.getOrNull() ?: return@forEach
            if (target !in BINDER_DEVICES && !target.startsWith("/dev/binderfs/")) return@forEach
            val fdNum = link.name.toIntOrNull() ?: return@forEach
            val copy = runCatching { ParcelFileDescriptor.fromFd(fdNum) }.getOrNull() ?: return@forEach
            val keptFd = Os.fcntlInt(copy.fileDescriptor, OsConstants.F_DUPFD, from)
            highest = maxOf(highest, keptFd)
            if (target.substringAfterLast('/') == "binder") binder = keptFd
            live.add(fdNum)
            copy.close()
        }
        return Triple(highest, binder, live)
    }

    companion object {
        const val RUN = IBinder.FIRST_CALL_TRANSACTION
        const val QUIT = IBinder.FIRST_CALL_TRANSACTION + 1
        const val PLACED = IBinder.FIRST_CALL_TRANSACTION + 2
        const val BINDER_FD_TOKEN = "@DLH_WORKER_BINDER_FD@"
        const val LEGACY_BINDER_FD_TOKEN = "@DDH_WORKER_BINDER_FD@"
        const val FD_MOVES_VAR = "DDH_FD_MOVES"
        const val BASH_ENV_VAR = "DDH_BASH_ENV"
        const val DEFER_FDS_VAR = "DDH_DEFER_FDS"
        private const val GO_TIMEOUT_MS = 15_000
        private const val PLACEMENT_MS = 150L
        private const val PLACEMENT_STEP_MS = 5L
        private const val BINDER_FDS = 900
        private const val MOVED_FDS = 1200
        private const val ANDROID_PROFILER_SIGNAL = 36
        private val BINDER_DEVICES = setOf("/dev/binder", "/dev/hwbinder", "/dev/vndbinder")
        private const val TAG = "GuestWorker"
        private val kept = ArrayList<ParcelFileDescriptor>()

        fun isWorkerProcess(context: Context, processName: String?): Boolean =
            processName != null &&
                processName.startsWith(context.packageName + ":g") &&
                processName.substring(context.packageName.length + 2).all { it.isDigit() }

        internal fun misplaced(cgroup: String): Boolean {
            val groups = cgroup.lines().map { it.split(':', limit = 3) }.filter { it.size == 3 }
            fun group(controller: String) = groups.firstOrNull { controller in it[1].split(',') }?.get(2)
            return group("cpuset") == "/top-app" &&
                (group("cpu") == "/foreground" || group("schedtune") == "/foreground")
        }

        private fun awaitPlacement(): Boolean {
            val pid = Process.myPid()
            val end = SystemClock.elapsedRealtime() + PLACEMENT_MS
            while (true) {
                val cgroup = runCatching { File("/proc/self/task/$pid/cgroup").readText() }.getOrNull() ?: return true
                if (!misplaced(cgroup)) return true
                if (SystemClock.elapsedRealtime() >= end) return false
                Thread.sleep(PLACEMENT_STEP_MS)
            }
        }

        internal fun writeRunScheduling(data: Parcel, nice: Int, affinity: ByteArray?) {
            data.writeInt(nice)
            data.writeByteArray(affinity)
        }

        internal fun readRunScheduling(data: Parcel): Pair<Int, ByteArray?> =
            data.readInt() to data.createByteArray()
    }
}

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

/**
 * Pool manager and UID-verified abstract Unix socket handoff server for GuestWorker0..127.
 */
object GuestWorkers {
    private const val TAG = "GuestWorkers"
    const val WARM_WORKERS = 2
    const val LAUNCH_WORKERS = 8
    internal const val WORKER_HEADROOM_FLOOR_BYTES = 1L shl 30
    internal const val WORKER_HEADROOM_STEP_BYTES = 384L shl 20
    private const val ANSWER_TIMEOUT_MS = 5000
    private const val CONNECT_MS = 10_000L
    private const val REPLACEMENT_CONNECT_MS = 1_000L
    private const val MAX_REPLACED = 3
    private const val MAX_REQUEST_BYTES = 8 shl 20
    private const val MAX_RECEIVING = 32

    /** Focused desktop daemon list handed off automatically to dedicated worker processes. */
    val DESKTOP_HANDOFF_PROGRAMS: List<String> = listOf(
        "startplasma-wayland",
        "kwin_wayland",
        "plasmashell",
        "dbus-daemon",
        "pipewire",
        "wireplumber",
        "droidlinux-camd",
        "kded6",
        "kactivitymanagerd",
        "xdg-desktop-portal",
        "xdg-desktop-portal-kde",
        "xdg-desktop-portal-gtk",
        "polkit-kde-authentication-agent-1",
        "Xwayland",
        "kioworker",
        "firefox",
        "firefox-bin",
        "chromium",
        "konsole",
        "dolphin",
        "kate",
    )

    val DESKTOP_HANDOFF_LAUNCHERS: List<String> = listOf(
        "plasmashell",
        "kwin_wayland",
        "kded6",
        "klauncher",
        "dolphin",
        "konsole",
    )

    internal const val PLACE_FDS =
        "for DDH_FD_MOVE in \${${GuestWorker.FD_MOVES_VAR}-}; do " +
            "eval \"exec \${DDH_FD_MOVE%%:*}<&\${DDH_FD_MOVE#*:} \${DDH_FD_MOVE#*:}<&-\"; done; " +
            "unset ${GuestWorker.FD_MOVES_VAR} DDH_FD_MOVE; " +
            "if [ -n \"\${${GuestWorker.BASH_ENV_VAR}+x}\" ]; then export BASH_ENV=\"\$${GuestWorker.BASH_ENV_VAR}\"; " +
            "unset ${GuestWorker.BASH_ENV_VAR}; if [ -r \"\$BASH_ENV\" ]; then . \"\$BASH_ENV\" || :; fi; fi;"

    private val classes: List<Class<out GuestWorker>> = listOf(
        GuestWorker0::class.java, GuestWorker1::class.java, GuestWorker2::class.java,
        GuestWorker3::class.java, GuestWorker4::class.java, GuestWorker5::class.java,
        GuestWorker6::class.java, GuestWorker7::class.java, GuestWorker8::class.java,
        GuestWorker9::class.java, GuestWorker10::class.java, GuestWorker11::class.java,
        GuestWorker12::class.java, GuestWorker13::class.java, GuestWorker14::class.java,
        GuestWorker15::class.java, GuestWorker16::class.java, GuestWorker17::class.java,
        GuestWorker18::class.java, GuestWorker19::class.java, GuestWorker20::class.java,
        GuestWorker21::class.java, GuestWorker22::class.java, GuestWorker23::class.java,
        GuestWorker24::class.java, GuestWorker25::class.java, GuestWorker26::class.java,
        GuestWorker27::class.java, GuestWorker28::class.java, GuestWorker29::class.java,
        GuestWorker30::class.java, GuestWorker31::class.java, GuestWorker32::class.java,
        GuestWorker33::class.java, GuestWorker34::class.java, GuestWorker35::class.java,
        GuestWorker36::class.java, GuestWorker37::class.java, GuestWorker38::class.java,
        GuestWorker39::class.java, GuestWorker40::class.java, GuestWorker41::class.java,
        GuestWorker42::class.java, GuestWorker43::class.java, GuestWorker44::class.java,
        GuestWorker45::class.java, GuestWorker46::class.java, GuestWorker47::class.java,
        GuestWorker48::class.java, GuestWorker49::class.java, GuestWorker50::class.java,
        GuestWorker51::class.java, GuestWorker52::class.java, GuestWorker53::class.java,
        GuestWorker54::class.java, GuestWorker55::class.java, GuestWorker56::class.java,
        GuestWorker57::class.java, GuestWorker58::class.java, GuestWorker59::class.java,
        GuestWorker60::class.java, GuestWorker61::class.java, GuestWorker62::class.java,
        GuestWorker63::class.java, GuestWorker64::class.java, GuestWorker65::class.java,
        GuestWorker66::class.java, GuestWorker67::class.java, GuestWorker68::class.java,
        GuestWorker69::class.java, GuestWorker70::class.java, GuestWorker71::class.java,
        GuestWorker72::class.java, GuestWorker73::class.java, GuestWorker74::class.java,
        GuestWorker75::class.java, GuestWorker76::class.java, GuestWorker77::class.java,
        GuestWorker78::class.java, GuestWorker79::class.java, GuestWorker80::class.java,
        GuestWorker81::class.java, GuestWorker82::class.java, GuestWorker83::class.java,
        GuestWorker84::class.java, GuestWorker85::class.java, GuestWorker86::class.java,
        GuestWorker87::class.java, GuestWorker88::class.java, GuestWorker89::class.java,
        GuestWorker90::class.java, GuestWorker91::class.java, GuestWorker92::class.java,
        GuestWorker93::class.java, GuestWorker94::class.java, GuestWorker95::class.java,
        GuestWorker96::class.java, GuestWorker97::class.java, GuestWorker98::class.java,
        GuestWorker99::class.java, GuestWorker100::class.java, GuestWorker101::class.java,
        GuestWorker102::class.java, GuestWorker103::class.java, GuestWorker104::class.java,
        GuestWorker105::class.java, GuestWorker106::class.java, GuestWorker107::class.java,
        GuestWorker108::class.java, GuestWorker109::class.java, GuestWorker110::class.java,
        GuestWorker111::class.java, GuestWorker112::class.java, GuestWorker113::class.java,
        GuestWorker114::class.java, GuestWorker115::class.java, GuestWorker116::class.java,
        GuestWorker117::class.java, GuestWorker118::class.java, GuestWorker119::class.java,
        GuestWorker120::class.java, GuestWorker121::class.java, GuestWorker122::class.java,
        GuestWorker123::class.java, GuestWorker124::class.java, GuestWorker125::class.java,
        GuestWorker126::class.java, GuestWorker127::class.java,
    )

    internal data class MemoryHeadroom(
        val availBytes: Long,
        val thresholdBytes: Long,
        val lowMemory: Boolean,
    )

    private class Slot(val index: Int) {
        lateinit var connection: ServiceConnection
        val connected = CountDownLatch(1)
        @Volatile var service: IBinder? = null
        @Volatile var pid = -1
        @Volatile var guest = false
        @Volatile var session = 0
        @Volatile var onExit: ((Int) -> Unit)? = null
        @Volatile var started = false
        var launching = false
        var endedLaunching = false
    }

    private val slots = arrayOfNulls<Slot>(classes.size)
    private val warm = ArrayDeque<Slot>()
    @Volatile private var warmTarget = 0
    @Volatile private var session = 0
    @Volatile private var stopped = 0
    private val aliases = ConcurrentHashMap<Int, Int>()
    private val issued = ConcurrentHashMap.newKeySet<Int>()
    private val retired = ConcurrentHashMap.newKeySet<Int>()
    private val authorizing = Any()
    private val warming = AtomicBoolean(false)
    private val receiving = AtomicInteger(0)
    private val connections = Executors.newSingleThreadExecutor { r ->
        Thread(r, "guest-worker-binder").apply { isDaemon = true }
    }
    @Volatile private var serverSocket: LocalServerSocket? = null

    fun workerCount(): Int = classes.size

    fun socketName(context: Context): String =
        "droidlinux-spawn.${context.packageName}.${Process.myUid()}"

    fun handoffEnvironment(context: Context, sessionId: Int): Map<String, String> = mapOf(
        "DD_HANDOFF_SOCKET" to socketName(context),
        "DD_HANDOFF_SESSION" to sessionId.toString(),
        "DD_HANDOFF" to DESKTOP_HANDOFF_PROGRAMS.joinToString(":"),
        "DD_HANDOFF_LAUNCHERS" to DESKTOP_HANDOFF_LAUNCHERS.joinToString(":"),
    )

    internal fun nextSession(): Int = synchronized(slots) {
        do ++session while (aliases.containsKey(session))
        issued += session
        session
    }

    internal fun alias(old: Int, current: Int) {
        if (old <= 0 || old == current) return
        synchronized(authorizing) {
            if (current <= stopped) return
            aliases[old] = current
        }
    }

    internal fun ownerOf(named: Int): Int = aliases[named] ?: named

    internal fun launchWorkersForHeadroom(headroom: MemoryHeadroom?): Int {
        if (headroom == null) return LAUNCH_WORKERS
        if (headroom.lowMemory) return WARM_WORKERS
        val floor = maxOf(headroom.thresholdBytes, WORKER_HEADROOM_FLOOR_BYTES)
        val spare = (headroom.availBytes - floor).coerceAtLeast(0L)
        return (WARM_WORKERS + (spare / WORKER_HEADROOM_STEP_BYTES).toInt())
            .coerceIn(WARM_WORKERS, LAUNCH_WORKERS)
    }

    internal fun warmCapForHeadroom(headroom: MemoryHeadroom?, desired: Int): Int {
        if (desired <= 0 || headroom == null) return desired
        if (headroom.lowMemory) return 0
        return minOf(desired, launchWorkersForHeadroom(headroom))
    }

    internal fun prepareHandoffEnvironment(
        env: MutableMap<String, String>,
        root: File,
        file: String,
        argv: List<String>,
    ) {
        if (file == "/system/bin/env" && argv.firstOrNull() == file &&
            argv.getOrNull(1)?.let { it.startsWith("LD_PRELOAD=") || it.startsWith("LD_LIBRARY_PATH=") } == true
        ) return
        val current = env["LD_PRELOAD"].orEmpty().split(':', ' ').filter { it.isNotEmpty() }
        val hookName = NativeGuest.HOOK.substringAfterLast('/')
        if (current.any { it == hookName || it.endsWith("/$hookName") }) return
        val base = NativeGuest.sessionEnvironment(root, emptyList(), "/usr/bin/bash", asRoot = true)
        env["LD_PRELOAD"] = (listOfNotNull(base["LD_PRELOAD"]) + current).joinToString(":")
        base["DDNATV_PRELOAD"]?.let { env.putIfAbsent("DDNATV_PRELOAD", it) }
    }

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
     * Starts the guest handoff socket server and warms [WARM_WORKERS] workers for a new session.
     * Returns the new session ID.
     */
    @Synchronized
    fun serve(context: Context): Int {
        val app = context.applicationContext
        val sid = nextSession()
        synchronized(slots) { warmTarget = WARM_WORKERS }
        refill(app)
        if (serverSocket == null) {
            val name = socketName(app)
            val listener = runCatching { LocalServerSocket(name) }
                .onFailure { Log.e(TAG, "Cannot bind handoff socket $name", it) }
                .getOrNull() ?: return sid
            serverSocket = listener
            Thread({
                while (serverSocket === listener) {
                    val client = try {
                        listener.accept()
                    } catch (_: Exception) {
                        break
                    }
                    if (receiving.incrementAndGet() > MAX_RECEIVING) {
                        receiving.decrementAndGet()
                        runCatching { client.close() }
                        continue
                    }
                    Thread({
                        try {
                            handleHandoffClient(app, client)
                        } finally {
                            receiving.decrementAndGet()
                        }
                    }, "guest-handoff").apply {
                        isDaemon = true
                        start()
                    }
                }
            }, "guest-handoff-accept").apply {
                isDaemon = true
                start()
            }
        }
        return sid
    }

    private fun handleHandoffClient(app: Context, client: LocalSocket) {
        val fds = ArrayList<ParcelFileDescriptor>()
        client.use { sock ->
            try {
                if (sock.peerCredentials.uid != Process.myUid()) {
                    Log.w(TAG, "Rejected handoff from foreign uid ${sock.peerCredentials.uid}")
                    return
                }
                val input = DataInputStream(sock.inputStream)
                val len = input.readInt()
                sock.ancillaryFileDescriptors?.forEach { fd -> fds.add(ParcelFileDescriptor.dup(fd)) }
                if (len <= 0 || len > MAX_REQUEST_BYTES) return
                val payload = ByteArray(len).also { input.readFully(it) }
                sock.ancillaryFileDescriptors?.forEach { fd -> fds.add(ParcelFileDescriptor.dup(fd)) }

                val req = JSONObject(String(payload, Charsets.UTF_8))
                val owner = ownerOf(req.optInt("session", session))
                val cwd = req.optString("cwd", "/")
                val file = req.optString("file", "")
                val argvArr = req.getJSONArray("argv")
                val argv = (0 until argvArr.length()).map { argvArr.getString(it) }
                if (argv.isEmpty()) return

                val envMap = linkedMapOf<String, String>()
                req.optJSONObject("env")?.let { envObj ->
                    envObj.keys().forEach { k -> envMap[k] = envObj.getString(k) }
                }
                val root = LinuxRuntime.rootDir(app)
                prepareHandoffEnvironment(envMap, root, file, argv)
                val targetsArr = req.optJSONArray("fds")
                val targets = if (targetsArr != null) {
                    IntArray(targetsArr.length()) { targetsArr.getInt(it) }
                } else {
                    IntArray(fds.size) { it }
                }

                val bashCmd = NativeGuest.command(root, "/usr/bin/bash", spawnArgs(cwd, file, argv))
                val envList = envMap.entries.map { "${it.key}=${it.value}" }
                val pid = start(
                    context = app,
                    argv = bashCmd,
                    env = envList,
                    fds = fds,
                    targets = targets,
                    guest = true,
                    owner = owner,
                    onExit = {},
                )
                val reply = "$pid\n".toByteArray(Charsets.UTF_8)
                sock.outputStream.write(reply)
                sock.outputStream.flush()
            } catch (e: Exception) {
                Log.w(TAG, "Handoff request failed", e)
            } finally {
                fds.forEach { runCatching { it.close() } }
            }
        }
    }

    fun start(
        context: Context,
        argv: List<String>,
        env: List<String>,
        fds: List<ParcelFileDescriptor>,
        targets: IntArray = IntArray(fds.size) { it },
        guest: Boolean = false,
        owner: Int = session,
        nice: Int = Process.getThreadPriority(Process.myTid()),
        affinity: ByteArray? = null,
        onExit: (Int) -> Unit = {},
    ): Int {
        val app = context.applicationContext
        if (guest && owner <= stopped) return -1
        val slot = placedWorker(app) ?: return -1
        slot.guest = guest
        slot.session = owner
        slot.onExit = onExit
        refill(app)

        var go: Array<ParcelFileDescriptor>? = null
        var data: Parcel? = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            go = ParcelFileDescriptor.createSocketPair()
            data!!.writeStringArray(argv.toTypedArray())
            data.writeStringArray(env.toTypedArray())
            data.writeInt(fds.size)
            fds.forEach { data.writeFileDescriptor(it.fileDescriptor) }
            data.writeIntArray(targets)
            data.writeInt(if (guest) 0 else 1)
            data.writeFileDescriptor(go[0].fileDescriptor)
            GuestWorker.writeRunScheduling(data, nice, affinity)
            val service = checkNotNull(slot.service)
            check(service.transact(GuestWorker.RUN, data, reply, 0))
            data.recycle()
            data = null
            go[0].close()

            val pid = reply.readInt()
            val startTicks = if (reply.dataAvail() >= Long.SIZE_BYTES) reply.readLong() else 0L
            val stopping = { guest && owner <= stopped }
            val live = synchronized(slots) {
                (slots[slot.index] === slot && !stopping()).also { ok ->
                    if (ok) {
                        slot.pid = pid
                        slot.launching = true
                        if (startTicks > 0L) HostWatchdog.trackWorker(slot.index, pid, startTicks)
                    }
                }
            }
            if (!live) {
                release(app, slot)
                return -1
            }

            Os.write(go[1].fileDescriptor, byteArrayOf(1), 0, 1)
            val poll = StructPollfd().apply {
                fd = go[1].fileDescriptor
                events = OsConstants.POLLIN.toShort()
            }
            val answered = Os.poll(arrayOf(poll), ANSWER_TIMEOUT_MS) > 0 &&
                Os.read(go[1].fileDescriptor, ByteArray(1), 0, 1) == 1
            val accepted = answered && synchronized(authorizing) {
                !stopping() && Os.write(go[1].fileDescriptor, byteArrayOf(1), 0, 1) == 1
            }
            val endedRunning = synchronized(slots) {
                slot.launching = false
                if (accepted && !slot.endedLaunching) slot.started = true
                accepted && slot.endedLaunching
            }
            if (!accepted) {
                release(app, slot)
                return -1
            }
            if (endedRunning) reportEnd(app, slot)
            return slot.pid
        } catch (e: Exception) {
            Log.w(TAG, "Worker ${slot.index} failed to start ${argv.firstOrNull()}", e)
            synchronized(slots) { slot.launching = false }
            release(app, slot)
            return -1
        } finally {
            data?.recycle()
            reply.recycle()
            go?.forEach { runCatching { it.close() } }
        }
    }

    fun stopGuests(context: Context, sessionId: Int = session) {
        val app = context.applicationContext
        val targets = synchronized(authorizing) {
            stopped = maxOf(stopped, sessionId)
            synchronized(slots) {
                warmTarget = 0
                val list = slots.filterNotNull().filter { it.guest && it.session <= sessionId }
                val warmCopy = warm.toList()
                warm.clear()
                list to warmCopy
            }
        }
        targets.first.forEach { slot ->
            if (slot.pid > 0) runCatching { Process.sendSignal(slot.pid, OsConstants.SIGKILL) }
            release(app, slot)
        }
        targets.second.forEach { dismiss(app, it) }
        retired += sessionId
    }

    private fun bind(app: Context): Slot? {
        val slot = synchronized(slots) {
            val index = slots.indexOfFirst { it == null }
            if (index < 0) return null
            Slot(index).also { slots[index] = it }
        }
        slot.connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                slot.service = binder
                slot.connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) = release(app, slot)
            override fun onBindingDied(name: ComponentName) = release(app, slot)
        }
        val bound = runCatching {
            app.bindService(
                Intent(app, classes[slot.index]),
                Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT,
                connections,
                slot.connection,
            )
        }.getOrDefault(false)
        if (!bound) {
            release(app, slot)
            return null
        }
        return slot
    }

    private fun freeWorker(app: Context, waitMs: Long): Slot? = takeWarm() ?: bind(app)?.takeIf { fresh ->
        fresh.connected.await(waitMs, TimeUnit.MILLISECONDS).also { if (!it) release(app, fresh) }
    }

    private fun placedWorker(app: Context): Slot? {
        var slot = freeWorker(app, CONNECT_MS) ?: return null
        repeat(MAX_REPLACED) {
            if (placed(slot.service)) return slot
            val other = freeWorker(app, REPLACEMENT_CONNECT_MS) ?: return slot
            dismiss(app, slot)
            slot = other
        }
        return slot
    }

    internal fun placed(worker: IBinder?): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            worker?.transact(GuestWorker.PLACED, data, reply, 0) != true ||
                reply.dataAvail() < Int.SIZE_BYTES ||
                reply.readInt() != 0
        } catch (_: RemoteException) {
            true
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun takeWarm(): Slot? = synchronized(slots) {
        while (warm.isNotEmpty()) {
            val slot = warm.removeFirst()
            if (slots[slot.index] === slot && slot.service?.isBinderAlive == true) return slot
        }
        null
    }

    private fun refill(app: Context) {
        if (warmTarget == 0 || !warming.compareAndSet(false, true)) return
        Thread({
            try {
                while (true) {
                    val headroom = memoryHeadroom(app)
                    var excess = emptyList<Slot>()
                    val missing = synchronized(slots) {
                        val effective = warmCapForHeadroom(headroom, warmTarget)
                        if (warm.size > effective) {
                            excess = List(warm.size - effective) { warm.removeLast() }
                            0
                        } else {
                            effective - warm.size
                        }
                    }
                    if (excess.isNotEmpty()) {
                        excess.forEach { dismiss(app, it) }
                        break
                    }
                    if (missing <= 0) break
                    val fresh = (1..missing).mapNotNull { bind(app) }
                    if (fresh.isEmpty()) break
                    var keptAny = false
                    for (slot in fresh) {
                        if (!slot.connected.await(10, TimeUnit.SECONDS)) {
                            release(app, slot)
                            continue
                        }
                        val liveHeadroom = memoryHeadroom(app)
                        val kept = synchronized(slots) {
                            val cap = warmCapForHeadroom(liveHeadroom, warmTarget)
                            (slots[slot.index] === slot && warmTarget > 0 && warm.size < cap).also {
                                if (it) warm.addLast(slot)
                            }
                        }
                        if (kept) keptAny = true else dismiss(app, slot)
                    }
                    if (!keptAny) break
                }
            } finally {
                warming.set(false)
            }
        }, "guest-worker-warm").apply {
            isDaemon = true
            start()
        }
    }

    private fun memoryHeadroom(context: Context): MemoryHeadroom? = runCatching {
        val info = ActivityManager.MemoryInfo()
        val am = context.getSystemService(ActivityManager::class.java) ?: return null
        am.getMemoryInfo(info)
        if (info.availMem <= 0L && info.totalMem <= 0L) null
        else MemoryHeadroom(info.availMem, info.threshold, info.lowMemory)
    }.getOrNull()

    private fun dismiss(app: Context, slot: Slot) {
        if (!quit(slot.service)) release(app, slot)
    }

    internal fun quit(worker: IBinder?): Boolean {
        val data = Parcel.obtain()
        return try {
            worker?.transact(GuestWorker.QUIT, data, null, IBinder.FLAG_ONEWAY) == true
        } catch (_: RemoteException) {
            false
        } finally {
            data.recycle()
        }
    }

    private fun release(app: Context, slot: Slot) {
        val shouldReport = synchronized(slots) {
            if (slots[slot.index] !== slot) return
            if (slot.launching) {
                slot.endedLaunching = true
                return
            }
            slots[slot.index] = null
            warm.remove(slot)
            HostWatchdog.clearWorker(slot.index)
            slot.started
        }
        runCatching { app.unbindService(slot.connection) }
        if (shouldReport) reportEnd(app, slot)
    }

    private fun reportEnd(app: Context, slot: Slot) {
        val callback = slot.onExit
        slot.onExit = null
        callback?.invoke(slot.pid)
        refill(app)
    }
}
