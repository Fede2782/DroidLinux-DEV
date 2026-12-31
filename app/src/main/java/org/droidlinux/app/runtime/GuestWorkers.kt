// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.

package org.droidlinux.app.runtime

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
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Isolated Android service process (`:g0`..`:g127`) that execs a handed-off Linux
 * daemon in place while preserving its `/dev/binder` FD above guest FDs (`>= 900`).
 *
 * Because Android counts child processes of an app process against the 32 phantom-process
 * limit — but does NOT count bound Android service processes — running long-lived Linux
 * daemons inside `GuestWorker` services avoids phantom-process termination on Android 15-17
 * without needing Developer Options or ADB.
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
            val pid = Process.myPid()
            reply?.writeInt(pid)

            // Defer exec onto the main looper so our Binder reply reaches GuestWorkers first.
            Handler(Looper.getMainLooper()).post {
                execInPlace(argv, env, fds, targets)
            }
            return true
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    private fun execInPlace(
        argv: Array<String>,
        env: Array<String>,
        fds: List<ParcelFileDescriptor?>,
        targets: IntArray,
    ) {
        try {
            val highestTarget = targets.maxOrNull() ?: 2
            val binderTop = keepBinderFdsOpen(maxOf(BINDER_FD_BASE, highestTarget + 1))
            val stagingBase = maxOf(MOVED_FD_BASE, highestTarget + 1, binderTop + 1)

            // Move incoming FDs out of the low range first so dup2() cannot clobber another incoming FD.
            val staged = fds.map { pfd ->
                pfd?.let { Os.fcntlInt(it.fileDescriptor, OsConstants.F_DUPFD, stagingBase) }
            }

            staged.forEachIndexed { index, stagedFd ->
                if (stagedFd == null || index >= targets.size) return@forEachIndexed
                val pfd = ParcelFileDescriptor.adoptFd(stagedFd)
                keptFds.add(pfd)
                Os.dup2(pfd.fileDescriptor, targets[index])
                Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_SETFD, OsConstants.FD_CLOEXEC)
            }

            runCatching { Os.setsid() }

            // Ignore Android's platform profiler signal (36) before execve so the guest inherits SIG_IGN.
            ThreadSignals.ignoreSignal(ANDROID_PROFILER_SIGNAL)

            val finalEnv = env.filterNot { it.startsWith("DDH_WORKER_PID=") } +
                listOf("DDH_SIGMASK=0", "DDH_WORKER_PID=${Process.myPid()}")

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
     */
    private fun keepBinderFdsOpen(minFd: Int): Int {
        var highest = minFd - 1
        File("/proc/self/fd").listFiles()?.forEach { link ->
            val target = runCatching { Os.readlink(link.path) }.getOrNull() ?: return@forEach
            if (target !in BINDER_DEVICES && !target.startsWith("/dev/binderfs/")) return@forEach
            val fdNum = link.name.toIntOrNull() ?: return@forEach
            val copy = runCatching { ParcelFileDescriptor.fromFd(fdNum) }.getOrNull() ?: return@forEach
            try {
                val dupFd = Os.fcntlInt(copy.fileDescriptor, OsConstants.F_DUPFD, minFd)
                highest = maxOf(highest, dupFd)
            } finally {
                copy.close()
            }
        }
        return highest
    }

    companion object {
        const val TX_RUN = IBinder.FIRST_CALL_TRANSACTION
        const val TX_QUIT = IBinder.FIRST_CALL_TRANSACTION + 1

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
 * Manages the 128-slot [GuestWorker] pool and listens on the UID-verified guest
 * handoff abstract socket (`droidlinux-spawn.<packageName>.<uid>`).
 */
object GuestWorkers {
    private const val TAG = "GuestWorkers"
    private const val CONNECT_TIMEOUT_MS = 8_000L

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
    }

    private val slots = arrayOfNulls<WorkerSlot>(workerClasses.size)
    private val bindExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dl-worker-bind").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: LocalServerSocket? = null

    fun socketName(context: Context): String =
        "droidlinux-spawn.${context.packageName}.${Process.myUid()}"

    fun activeWorkerCount(): Int = synchronized(slots) { slots.count { it != null && it.pid > 0 } }

    /**
     * Starts listening for guest exec handoff requests from `libddnatv-hook.so`.
     */
    @Synchronized
    fun startServer(context: Context) {
        if (serverSocket != null) return
        val app = context.applicationContext
        val name = socketName(app)
        val socket = try {
            LocalServerSocket(name)
        } catch (e: IOException) {
            Log.w(TAG, "Unable to bind handoff socket $name: ${e.message}")
            return
        }
        serverSocket = socket
        Thread({
            while (serverSocket === socket) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    break
                }
                Thread({ handleHandoffClient(app, client) }, "dl-handoff-client").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "dl-handoff-server").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Releases all bound guest workers and stops the handoff listener.
     */
    @Synchronized
    fun stopAll(context: Context) {
        val app = context.applicationContext
        runCatching { serverSocket?.close() }
        serverSocket = null

        val active = synchronized(slots) {
            slots.mapIndexedNotNull { idx, slot ->
                slots[idx] = null
                slot
            }
        }
        active.forEach { slot ->
            if (slot.pid > 0) runCatching { Process.killProcess(slot.pid) }
            runCatching { app.unbindService(slot.connection) }
        }
    }

    /**
     * Launches a command inside a free [GuestWorker] process. Returns the worker PID or -1.
     */
    fun launchInWorker(
        context: Context,
        argv: List<String>,
        env: List<String>,
        fds: List<ParcelFileDescriptor>,
        targets: IntArray,
    ): Int {
        val app = context.applicationContext
        val slot = allocateWorker(app) ?: return -1
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeStringArray(argv.toTypedArray())
            data.writeStringArray(env.toTypedArray())
            data.writeInt(fds.size)
            fds.forEach { data.writeFileDescriptor(it.fileDescriptor) }
            data.writeIntArray(targets)
            val service = checkNotNull(slot.binder)
            check(service.transact(GuestWorker.TX_RUN, data, reply, 0))
            val pid = reply.readInt()
            slot.pid = pid
            pid
        } catch (e: Exception) {
            Log.w(TAG, "Worker ${slot.index} failed to launch ${argv.firstOrNull()}", e)
            releaseSlot(app, slot)
            -1
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun handleHandoffClient(app: Context, client: LocalSocket) {
        client.use { sock ->
            if (sock.peerCredentials.uid != Process.myUid()) return
            val input = DataInputStream(sock.inputStream)
            val output = DataOutputStream(sock.outputStream)
            try {
                val len = input.readInt()
                if (len <= 0 || len > 4 * 1024 * 1024) return
                val payload = ByteArray(len).also { input.readFully(it) }
                val fds = sock.ancillaryFileDescriptors.orEmpty()
                val req = JSONObject(String(payload, Charsets.UTF_8))

                val argvArr = req.getJSONArray("argv")
                val argv = List(argvArr.length()) { argvArr.getString(it) }
                val envArr = req.optJSONArray("env")
                val env = if (envArr != null) List(envArr.length()) { envArr.getString(it) } else emptyList()
                val targetsArr = req.optJSONArray("targets")
                val targets = if (targetsArr != null) {
                    IntArray(targetsArr.length()) { targetsArr.getInt(it) }
                } else {
                    IntArray(fds.size) { it }
                }

                val root = LinuxRuntime.rootDir(app)
                val cwd = req.optString("cwd", "/")
                val wrappedArgv = NativeGuest.buildNativeCommand(
                    root = root,
                    guestProgram = "/usr/bin/bash",
                    guestArgs = listOf("-c", "trap '' 36; cd -- \"\$1\" 2>/dev/null; shift; exec \"\$@\"", "dl-spawn", cwd) + argv,
                )

                val pfds = fds.map { ParcelFileDescriptor.dup(it) }
                val pid = try {
                    launchInWorker(app, wrappedArgv, env, pfds, targets)
                } finally {
                    pfds.forEach { runCatching { it.close() } }
                }
                output.writeInt(pid)
                output.flush()
            } catch (e: Exception) {
                Log.w(TAG, "Guest handoff request failed: ${e.message}")
                runCatching {
                    output.writeInt(-1)
                    output.flush()
                }
            }
        }
    }

    private fun allocateWorker(app: Context): WorkerSlot? {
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

        if (!bound || !slot.connected.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            releaseSlot(app, slot)
            return null
        }
        return slot
    }

    private fun releaseSlot(app: Context, slot: WorkerSlot) {
        val removed = synchronized(slots) {
            if (slots[slot.index] === slot) {
                slots[slot.index] = null
                true
            } else {
                false
            }
        }
        if (removed) {
            runCatching { app.unbindService(slot.connection) }
        }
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
