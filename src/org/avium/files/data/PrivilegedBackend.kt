// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Environment
import android.os.IBinder
import android.os.Process
import android.os.storage.StorageManager
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.avium.mountmanager.IMountManager
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

enum class RootMethod {
    NONE,
    KERNELSU,
    MAGISK,
    APATCH,
    SU,
}

data class PrivilegedCapabilities(
    val mountManagerAvailable: Boolean = false,
    val mountnsAvailable: Boolean = false,
    val blockdAvailable: Boolean = false,
    val dsuAvailable: Boolean = false,
    val blockdBinaryInstalled: Boolean = false,
    val rootMethod: RootMethod = RootMethod.NONE,
    val rootBinaryPath: String? = null,
    val rootVersion: String = "",
    val mountManagerMessage: String = "",
    val rootDaemonActive: Boolean = false,
    val rootDaemonPid: Int = 0,
) {
    val hasRoot: Boolean
        get() = rootMethod != RootMethod.NONE

    val hasAdvancedAccess: Boolean
        get() = (mountManagerAvailable && blockdAvailable) || hasRoot

    val canBrowseRoot: Boolean
        get() = hasRoot || (mountManagerAvailable && mountnsAvailable)

    val canDumpPartitions: Boolean
        get() = hasRoot || (mountManagerAvailable && blockdAvailable)

    val canManageDsu: Boolean
        get() = (mountManagerAvailable && dsuAvailable) || hasRoot

    val canMountImages: Boolean
        get() = (mountManagerAvailable && blockdAvailable) || hasRoot

    val canRepairFilesystems: Boolean
        get() = (mountManagerAvailable && blockdAvailable) || hasRoot
}

data class RootResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
) {
    val isSuccess: Boolean get() = exitCode == 0

    val combinedOutput: String
        get() = buildString {
            if (stdout.isNotBlank()) append(stdout.trimEnd())
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append('\n')
                append(stderr.trimEnd())
            }
        }
}

data class DevicePartitionInfo(
    val name: String,
    val devPath: String,
    val realPath: String,
    val sizeBytes: Long,
    val isMapper: Boolean,
    val fsType: String = "",
)

data class ActiveImageMount(
    val id: String,
    val sourcePath: String,
    val displayName: String,
    val mountPoint: String,
    val loopDev: String,
    val dmName: String? = null,
    val fsType: String = "",
    val readOnly: Boolean = true,
    val backend: String = "Root",
    val assetId: String? = null,
    val managedLoopId: String? = null,
    val tempExtractedFile: String? = null,
)

data class ExternalVolumeEntry(
    val id: String,
    val diskId: String,
    val label: String,
    val fsLabel: String,
    val fsUuid: String,
    val fsType: String,
    val state: Int,
    val stateLabel: String,
    val path: String,
    val internalPath: String,
    val isMounted: Boolean,
    val isPublic: Boolean,
)

data class ExternalDiskInfo(
    val id: String,
    val description: String,
    val sizeBytes: Long,
    val sysPath: String,
    val blockDevPath: String?,
    val isSd: Boolean,
    val isUsb: Boolean,
    val isAdoptable: Boolean,
    val volumes: List<ExternalVolumeEntry>,
)

data class DsuPartitionUi(
    val slot: String,
    val name: String,
    val mapped: Boolean,
    val blockDevice: String,
    val verityDevice: String,
    val mountPath: String,
    val fsType: String,
    val sizeBytes: Long,
    val readOnly: Boolean,
    val hasAvbHashtree: Boolean,
    val inUseByRunningDsu: Boolean,
)

data class DsuSlotUi(
    val slot: String,
    val active: Boolean,
    val running: Boolean,
    val enabled: Boolean,
    val partitions: List<DsuPartitionUi>,
    val userdataExternalMounted: Boolean,
    val userdataExternalPath: String,
    val isRootFallback: Boolean = false,
)

enum class FsRepairMode {
    CHECK_ONLY,
    AUTO_REPAIR,
    DEEP_REPAIR,
}

data class FsRepairResult(
    val exitCode: Int,
    val fsType: String,
    val target: String,
    val mode: FsRepairMode,
    val output: String,
)

class PrivilegedBackend(private val context: Context) {

    private val storageManager = context.getSystemService(StorageManager::class.java)

    @Volatile
    private var mountService: IMountManager? = null

    @Volatile
    private var isBound: Boolean = false

    private val bindMutex = Mutex()
    private val pendingBind = AtomicReference<CompletableDeferred<IMountManager?>?>(null)
    private val persistentShell = PersistentRootShell()

    private val _capabilities = MutableStateFlow(PrivilegedCapabilities())
    val capabilities: StateFlow<PrivilegedCapabilities> = _capabilities.asStateFlow()

    val rootDaemonClient: RootDaemonClient = RootDaemonClient(context.applicationContext) { info ->
        updateDaemonState(info)
    }

    private fun updateDaemonState(info: RootDaemonInfo) {
        val cur = _capabilities.value
        val active = info.connected && info.pid > 0
        val pid = if (active) info.pid else 0
        if (cur.rootDaemonActive != active || cur.rootDaemonPid != pid) {
            _capabilities.value = cur.copy(
                rootDaemonActive = active,
                rootDaemonPid = pid,
            )
        }
    }

    private val _activeMounts = MutableStateFlow<List<ActiveImageMount>>(emptyList())
    val activeMounts: StateFlow<List<ActiveImageMount>> = _activeMounts.asStateFlow()

    private data class MountManagerProbe(
        val available: Boolean = false,
        val mountns: Boolean = false,
        val blockd: Boolean = false,
        val dsu: Boolean = false,
        val message: String = "",
    )

    private class PersistentRootShell {
        private data class Session(
            val suPath: String,
            val process: java.lang.Process,
            val writer: BufferedWriter,
            val reader: BufferedReader,
            val errQueue: LinkedBlockingQueue<String>,
        )

        private val mutex = Mutex()
        private val sessionRef = AtomicReference<Session?>(null)
        private val tokenSeq = AtomicLong(0L)

        fun close() {
            destroySession(sessionRef.getAndSet(null))
        }

        private fun destroySession(session: Session?) {
            if (session == null) return
            sessionRef.compareAndSet(session, null)
            runCatching { session.writer.close() }
            runCatching { session.process.destroyForcibly() }
            runCatching { session.reader.close() }
        }

        private fun startSession(suPath: String): Session? {
            return runCatching {
                val proc = ProcessBuilder(suPath).start()
                val writer = BufferedWriter(OutputStreamWriter(proc.outputStream, Charsets.UTF_8))
                val reader = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
                val errQueue = LinkedBlockingQueue<String>(4096)
                Thread {
                    runCatching {
                        BufferedReader(InputStreamReader(proc.errorStream, Charsets.UTF_8)).use { errReader ->
                            while (true) {
                                val line = errReader.readLine() ?: break
                                if (!errQueue.offer(line)) {
                                    errQueue.poll()
                                    errQueue.offer(line)
                                }
                            }
                        }
                    }
                    errQueue.offer(ERR_EOF_SENTINEL)
                }.apply { isDaemon = true; start() }

                val session = Session(suPath, proc, writer, reader, errQueue)
                val readyToken = "__AVIUM_READY_${tokenSeq.incrementAndGet()}__"
                val readyDone = AtomicBoolean(false)
                val handshakeWatchdog = Thread {
                    try {
                        Thread.sleep(5000L)
                        if (!readyDone.get()) {
                            destroySession(session)
                        }
                    } catch (_: InterruptedException) {
                    }
                }.apply { isDaemon = true; start() }

                try {
                    writer.write("printf '%s\\n' '$readyToken'\n")
                    writer.flush()
                    var ok = false
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.contains(readyToken)) {
                            ok = true
                            break
                        }
                    }
                    readyDone.set(true)
                    handshakeWatchdog.interrupt()
                    if (!ok) {
                        destroySession(session)
                        return null
                    }
                    errQueue.clear()
                    sessionRef.set(session)
                    session
                } catch (_: Throwable) {
                    readyDone.set(true)
                    handshakeWatchdog.interrupt()
                    destroySession(session)
                    null
                }
            }.getOrNull()
        }

        suspend fun exec(suPath: String, cmd: String, timeoutSec: Long): RootResult? {
            return mutex.withLock {
                var attempt = 0
                while (attempt < 2) {
                    attempt++
                    val existing = sessionRef.get()
                    val reused = existing != null && existing.suPath == suPath && existing.process.isAlive
                    val session = if (reused) {
                        existing
                    } else {
                        destroySession(existing)
                        runInterruptible(Dispatchers.IO) { startSession(suPath) } ?: return@withLock null
                    }
                    val res = execOnSession(session, cmd, timeoutSec)
                    if (res != null) return@withLock res
                    if (!reused) return@withLock null
                }
                null
            }
        }

        private suspend fun execOnSession(
            session: Session,
            cmd: String,
            timeoutSec: Long,
        ): RootResult? {
            val token = "${tokenSeq.incrementAndGet()}_${System.nanoTime()}"
            val rcPrefix = "__AVIUM_RC_${token}_"
            val rcSuffix = "__"
            val errMarker = "__AVIUM_ERR_${token}__"
            val completed = AtomicBoolean(false)
            val timedOut = AtomicBoolean(false)
            val cancelled = AtomicBoolean(false)

            val watchdog = Thread {
                try {
                    Thread.sleep(timeoutSec.coerceAtLeast(1L) * 1000L)
                    if (!completed.get()) {
                        timedOut.set(true)
                        destroySession(session)
                    }
                } catch (_: InterruptedException) {
                }
            }.apply { isDaemon = true; start() }

            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null && !completed.get()) {
                    cancelled.set(true)
                    destroySession(session)
                }
            }

            try {
                session.errQueue.clear()
                val payload = buildString(cmd.length + 160) {
                    append("(\n")
                    append(cmd)
                    if (!cmd.endsWith('\n')) append('\n')
                    append(")\n")
                    append("__avium_rc=\$?\n")
                    append("printf '%s%d%s\\n' '").append(rcPrefix).append("' \"\$__avium_rc\" '").append(rcSuffix).append("'\n")
                    append("printf '%s\\n' '").append(errMarker).append("' >&2\n")
                }

                val outSb = StringBuilder()
                var exitCode = -1
                var sawMarker = false

                runInterruptible(Dispatchers.IO) {
                    session.writer.write(payload)
                    session.writer.flush()
                    while (true) {
                        val line = session.reader.readLine() ?: break
                        val markerIdx = line.indexOf(rcPrefix)
                        if (markerIdx >= 0) {
                            val tailStart = markerIdx + rcPrefix.length
                            val endIdx = line.indexOf(rcSuffix, tailStart)
                            if (endIdx >= 0) {
                                if (markerIdx > 0) {
                                    outSb.append(line, 0, markerIdx)
                                }
                                exitCode = line.substring(tailStart, endIdx).toIntOrNull() ?: -1
                                sawMarker = true
                                break
                            }
                        }
                        outSb.append(line).append('\n')
                    }
                }

                if (cancelled.get()) {
                    destroySession(session)
                    throw CancellationException("Root command cancelled")
                }
                if (timedOut.get()) {
                    destroySession(session)
                    return RootResult(-1, outSb.toString(), "Command timed out after ${timeoutSec}s")
                }
                if (!sawMarker) {
                    destroySession(session)
                    return null
                }

                val errSb = StringBuilder()
                runInterruptible(Dispatchers.IO) {
                    while (true) {
                        val errLine = session.errQueue.poll(200L, TimeUnit.MILLISECONDS) ?: break
                        if (errLine == ERR_EOF_SENTINEL) break
                        val idx = errLine.indexOf(errMarker)
                        if (idx >= 0) {
                            if (idx > 0) errSb.append(errLine, 0, idx)
                            break
                        }
                        errSb.append(errLine).append('\n')
                    }
                }

                return RootResult(
                    exitCode = exitCode,
                    stdout = outSb.toString(),
                    stderr = errSb.toString(),
                )
            } catch (ce: CancellationException) {
                destroySession(session)
                throw ce
            } catch (_: Throwable) {
                destroySession(session)
                if (cancelled.get()) throw CancellationException("Root command cancelled")
                if (timedOut.get()) {
                    return RootResult(-1, "", "Command timed out after ${timeoutSec}s")
                }
                return null
            } finally {
                completed.set(true)
                watchdog.interrupt()
                cancelHandle?.dispose()
            }
        }

        companion object {
            private const val ERR_EOF_SENTINEL = "\u0000__AVIUM_ERR_EOF__\u0000"
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IMountManager.Stub.asInterface(binder)
            mountService = svc
            pendingBind.getAndSet(null)?.complete(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            mountService = null
        }

        override fun onBindingDied(name: ComponentName?) {
            mountService = null
            isBound = false
            pendingBind.getAndSet(null)?.complete(null)
        }

        override fun onNullBinding(name: ComponentName?) {
            mountService = null
            isBound = false
            pendingBind.getAndSet(null)?.complete(null)
        }
    }

    private fun isMountManagerInstalled(): Boolean {
        val intent = Intent().setComponent(ComponentName(MM_PACKAGE, MM_SERVICE_CLASS))
        return runCatching {
            context.packageManager.resolveService(intent, 0) != null
        }.getOrDefault(false)
    }

    fun bindMountManager(): Boolean {
        if (isBound && mountService != null) return true
        if (!isMountManagerInstalled()) {
            isBound = false
            return false
        }
        val intent = Intent().setComponent(ComponentName(MM_PACKAGE, MM_SERVICE_CLASS))
        val ok = runCatching {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        isBound = ok
        return ok
    }

    fun unbind() {
        rootDaemonClient.disconnect()
        persistentShell.close()
        if (isBound) {
            runCatching { context.unbindService(connection) }
            isBound = false
        }
        mountService = null
        pendingBind.getAndSet(null)?.complete(null)
    }

    private suspend fun ensureMountManager(timeoutMs: Long = 1500L): IMountManager? {
        mountService?.let { return it }
        if (!isMountManagerInstalled()) return null
        return bindMutex.withLock {
            mountService?.let { return@withLock it }
            if (!isMountManagerInstalled()) return@withLock null
            val deferred = CompletableDeferred<IMountManager?>()
            pendingBind.set(deferred)
            val ok = bindMountManager()
            if (!ok) {
                pendingBind.compareAndSet(deferred, null)
                return@withLock null
            }
            mountService?.let {
                pendingBind.compareAndSet(deferred, null)
                return@withLock it
            }
            val bound = withTimeoutOrNull(timeoutMs) { deferred.await() } ?: mountService
            if (bound == null) {
                pendingBind.compareAndSet(deferred, null)
            }
            bound
        }
    }

    suspend fun detectCapabilities(): PrivilegedCapabilities = withContext(Dispatchers.IO) {
        val blockdBin = File(BLOCKD_BIN_PATH).exists()

        val (mmProbe, rootInfo) = coroutineScope {
            val mmDeferred = async {
                val svc = ensureMountManager(timeoutMs = 1500L)
                if (svc != null) {
                    runCatching { svc.getState() }
                        .getOrNull()
                        ?.let { st ->
                            MountManagerProbe(
                                available = true,
                                mountns = st.mountnsAvailable,
                                blockd = st.blockdAvailable,
                                dsu = st.dsuAvailable,
                                message = st.message.orEmpty(),
                            )
                        }
                        ?: MountManagerProbe()
                } else {
                    MountManagerProbe()
                }
            }
            val rootDeferred = async {
                // Fast path: zero-su re-attach to an already running background aviumfiles_rootd (< 2 ms)
                if (rootDaemonClient.ensureConnected(suPath = null)) {
                    resolveCachedOrDaemonRootIdentity()
                } else {
                    val detected = detectRootInternal()
                    if (detected.first != RootMethod.NONE) {
                        saveRootIdentityCache(detected)
                        // Bootstrap persistent background daemon in one shot so subsequent calls need zero su
                        rootDaemonClient.ensureConnected(detected.second)
                    }
                    detected
                }
            }
            mmDeferred.await() to rootDeferred.await()
        }

        val (rootMethod, rootPath, rootVersion) = rootInfo
        val daemonInfo = rootDaemonClient.info.value
        val daemonActive = daemonInfo.connected && daemonInfo.pid > 0
        val caps = PrivilegedCapabilities(
            mountManagerAvailable = mmProbe.available,
            mountnsAvailable = mmProbe.mountns,
            blockdAvailable = mmProbe.blockd,
            dsuAvailable = mmProbe.dsu,
            blockdBinaryInstalled = blockdBin,
            rootMethod = rootMethod,
            rootBinaryPath = rootPath,
            rootVersion = rootVersion,
            mountManagerMessage = mmProbe.message,
            rootDaemonActive = daemonActive,
            rootDaemonPid = if (daemonActive) daemonInfo.pid else 0,
        )
        _capabilities.value = caps
        caps
    }

    suspend fun ensureRootDaemon(): Boolean = withContext(Dispatchers.IO) {
        if (rootDaemonClient.isConnected) return@withContext true
        val caps = _capabilities.value
        val suPath = if (caps.hasRoot) caps.rootBinaryPath ?: "su" else null
        val ok = rootDaemonClient.ensureConnected(suPath)
        updateDaemonState(rootDaemonClient.info.value)
        ok
    }

    suspend fun restartRootDaemon(): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            val suPath = caps.rootBinaryPath ?: findExecutableSuPath()
            if (!caps.hasRoot && suPath == null) {
                throw SecurityException("Root access is required to restart root daemon")
            }
            runCatching { rootDaemonClient.shutdown() }
            persistentShell.close()
            val ok = rootDaemonClient.ensureConnected(suPath ?: "su", forceBootstrap = true)
            val info = rootDaemonClient.info.value
            updateDaemonState(info)
            if (!ok || !info.connected || info.pid <= 0) {
                throw IllegalStateException("Failed to start persistent root daemon")
            }
            info.pid
        }
    }

    suspend fun stopRootDaemon(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            rootDaemonClient.shutdown()
            persistentShell.close()
            updateDaemonState(RootDaemonInfo())
        }
    }

    private fun findExecutableSuPath(): String? {
        for (p in SU_CANDIDATE_PATHS) {
            val f = File(p)
            if (f.exists() && f.canExecute()) return p
        }
        return null
    }

    private fun rootIdentityCacheFile(): File = File(context.cacheDir, "rootd_ctl/root_identity.txt")

    private fun saveRootIdentityCache(triple: Triple<RootMethod, String?, String>) {
        runCatching {
            val f = rootIdentityCacheFile()
            f.parentFile?.mkdirs()
            f.writeText("${triple.first.name}\n${triple.second.orEmpty()}\n${triple.third}\n", Charsets.UTF_8)
        }
    }

    private suspend fun resolveCachedOrDaemonRootIdentity(): Triple<RootMethod, String?, String> {
        val cur = _capabilities.value
        if (cur.hasRoot) {
            return Triple(cur.rootMethod, cur.rootBinaryPath, cur.rootVersion)
        }
        val cached = runCatching {
            val f = rootIdentityCacheFile()
            if (!f.exists()) return@runCatching null
            val lines = f.readLines(Charsets.UTF_8)
            val method = lines.getOrNull(0)?.trim()?.let { name ->
                runCatching { RootMethod.valueOf(name) }.getOrNull()
            } ?: return@runCatching null
            if (method == RootMethod.NONE) return@runCatching null
            val path = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
            val ver = lines.getOrNull(2)?.trim().orEmpty()
            Triple(method, path, ver)
        }.getOrNull()
        if (cached != null) return cached

        val suPath = findExecutableSuPath() ?: "su"
        val method = when {
            suPath.contains("/ksu/") -> RootMethod.KERNELSU
            suPath.contains("/ap/") -> RootMethod.APATCH
            rootDaemonClient.stat("/data/adb/ksu").getOrNull()?.exists == true -> RootMethod.KERNELSU
            rootDaemonClient.stat("/data/adb/ap").getOrNull()?.exists == true -> RootMethod.APATCH
            rootDaemonClient.stat("/data/adb/magisk").getOrNull()?.exists == true -> RootMethod.MAGISK
            else -> RootMethod.SU
        }
        val identity = Triple(method, suPath, "")
        saveRootIdentityCache(identity)
        return identity
    }

    private suspend fun detectRootInternal(): Triple<RootMethod, String?, String> {
        val candidates = ArrayList<String>()
        for (p in SU_CANDIDATE_PATHS) {
            val f = File(p)
            if (f.exists() && f.canExecute()) {
                candidates.add(p)
            }
        }
        candidates.add("su")

        for (candidate in candidates.distinct()) {
            val qCand = shellQuote(candidate)
            val probe = "id; echo '__AVIUM_SEP__'; $qCand -v </dev/null 2>&1 || true; echo '__AVIUM_SEP__'; " +
                "[ -d /data/adb/ksu ] && echo KSU; [ -d /data/adb/ap ] && echo APATCH; [ -d /data/adb/magisk ] && echo MAGISK; true"
            val probeRes = execCommandCancellable(listOf(candidate, "-c", probe), timeoutSec = 5L)
            if (probeRes.exitCode == 0 && probeRes.stdout.contains("uid=0")) {
                val sections = probeRes.stdout.split("__AVIUM_SEP__")
                val verStr = sections.getOrNull(1)?.trim().orEmpty()
                val dirHints = sections.getOrNull(2).orEmpty()
                val upper = verStr.uppercase(Locale.ROOT)
                val method = when {
                    candidate.contains("/ksu/") || upper.contains("KERNELSU") || upper.contains("KSU") ->
                        RootMethod.KERNELSU
                    candidate.contains("/ap/") || upper.contains("APATCH") || upper.contains("APD") ->
                        RootMethod.APATCH
                    upper.contains("MAGISK") -> RootMethod.MAGISK
                    dirHints.contains("KSU") -> RootMethod.KERNELSU
                    dirHints.contains("APATCH") -> RootMethod.APATCH
                    dirHints.contains("MAGISK") -> RootMethod.MAGISK
                    else -> RootMethod.SU
                }
                return Triple(method, candidate, verStr)
            }
        }
        return Triple(RootMethod.NONE, null, "")
    }

    suspend fun startBlockdAsRoot(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (!caps.hasRoot) throw IllegalStateException("Root access is required")
            if (!File(BLOCKD_BIN_PATH).exists()) {
                throw IllegalStateException("avium_blockd binary not found at $BLOCKD_BIN_PATH")
            }
            val check = runRoot("pidof avium_blockd || true", timeoutSec = 5L)
            if (check.stdout.trim().isNotEmpty()) {
                return@runCatching "avium_blockd already running (PID ${check.stdout.trim()})"
            }
            val launch = runRoot(
                "mkdir -p /data/avium/blockd/images /mnt/avium_blockd && nohup $BLOCKD_BIN_PATH </dev/null >/dev/null 2>&1 & sleep 1; pidof avium_blockd || true",
                timeoutSec = 10L,
            )
            detectCapabilities()
            val pid = launch.stdout.trim()
            if (pid.isNotEmpty()) "avium_blockd started (PID $pid)" else "avium_blockd launch requested"
        }
    }

    suspend fun runRoot(cmd: String, timeoutSec: Long = 120L): RootResult = withContext(Dispatchers.IO) {
        if (ensureRootDaemon()) {
            val rpc = rootDaemonClient.exec(cmd, timeoutSec)
            rpc.getOrNull()?.let { r ->
                return@withContext RootResult(exitCode = r.exitCode, stdout = r.stdout, stderr = r.stderr)
            }
            val err = rpc.exceptionOrNull()
            if (err is CancellationException) throw err
        }
        val suPath = _capabilities.value.rootBinaryPath ?: "su"
        if (timeoutSec <= 30L) {
            persistentShell.exec(suPath, cmd, timeoutSec)?.let { return@withContext it }
        }
        execCommandCancellable(listOf(suPath, "-c", cmd), timeoutSec = timeoutSec)
    }

    private suspend fun execCommandCancellable(args: List<String>, timeoutSec: Long): RootResult {
        var proc: java.lang.Process? = null
        val completed = AtomicBoolean(false)
        val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
            if (cause != null && !completed.get()) {
                runCatching { proc?.destroyForcibly() }
            }
        }
        return try {
            runInterruptible(Dispatchers.IO) {
                val p = ProcessBuilder(args).start()
                proc = p
                val outBuf = ByteArrayOutputStream()
                val errBuf = ByteArrayOutputStream()

                val tOut = Thread {
                    runCatching { p.inputStream.copyTo(outBuf) }
                }.apply { isDaemon = true; start() }
                val tErr = Thread {
                    runCatching { p.errorStream.copyTo(errBuf) }
                }.apply { isDaemon = true; start() }

                try {
                    val finished = p.waitFor(timeoutSec, TimeUnit.SECONDS)
                    if (!finished) {
                        p.destroyForcibly()
                        tOut.join(500L)
                        tErr.join(500L)
                        return@runInterruptible RootResult(
                            -1,
                            outBuf.toString("UTF-8"),
                            "Command timed out after ${timeoutSec}s",
                        )
                    }
                    tOut.join(2000L)
                    tErr.join(2000L)
                    RootResult(
                        exitCode = p.exitValue(),
                        stdout = outBuf.toString("UTF-8"),
                        stderr = errBuf.toString("UTF-8"),
                    )
                } finally {
                    if (p.isAlive) {
                        p.destroyForcibly()
                    }
                }
            }
        } catch (ce: CancellationException) {
            runCatching { proc?.destroyForcibly() }
            throw ce
        } catch (t: Throwable) {
            runCatching { proc?.destroyForcibly() }
            RootResult(-1, "", t.message ?: t.javaClass.simpleName)
        } finally {
            completed.set(true)
            cancelHandle?.dispose()
        }
    }

    // =========================================================================
    // 1. Root '/' Directory Listing, Reading & Export
    // =========================================================================

    suspend fun listRootDirectory(
        path: String,
        showHidden: Boolean = true,
        sortField: SortField = SortField.NAME,
        sortOrder: SortOrder = SortOrder.ASC,
        foldersFirst: Boolean = true,
    ): Result<List<FileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanPath = if (path == "/") "/" else path.trimEnd('/')
            val caps = _capabilities.value

            if (caps.hasRoot) {
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.listDir(cleanPath, showHidden)
                    val daemonEntries = rpc.getOrNull()
                    if (daemonEntries != null) {
                        val mimeMap = MimeTypeMap.getSingleton()
                        val items = ArrayList<FileItem>(daemonEntries.size)
                        for (e in daemonEntries) {
                            val name = e.name
                            if (name.isEmpty() || name == "." || name == "..") continue
                            val hidden = name.startsWith(".")
                            if (!showHidden && hidden) continue
                            val isDir = e.isDir || (e.isSymlink && e.symlinkTargetIsDir)
                            val fullPath = if (cleanPath == "/") "/$name" else "$cleanPath/$name"
                            val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                            val mime = if (isDir) {
                                "vnd.android.document/directory"
                            } else {
                                mimeMap.getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                            }
                            items.add(
                                FileItem(
                                    path = fullPath,
                                    name = name,
                                    isDirectory = isDir,
                                    sizeBytes = if (isDir) 0L else e.size.coerceAtLeast(0L),
                                    lastModifiedMillis = e.mtimeSec * 1000L,
                                    extension = ext,
                                    mimeType = mime,
                                    isHidden = hidden,
                                    isSymlink = e.isSymlink,
                                    childCount = -1,
                                    permissions = formatUnixMode(e.mode, e.isDir, e.isSymlink),
                                    canRead = true,
                                    canWrite = false,
                                ),
                            )
                        }
                        return@runCatching sortItems(items, sortField, sortOrder, foldersFirst)
                    }
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && err.errnoVal == 20) {
                        throw IllegalArgumentException("Not a directory: $cleanPath")
                    }
                }
                val qPath = shellQuote(cleanPath)
                val targetPath = if (cleanPath == "/") "/" else "$cleanPath/"
                val qTarget = shellQuote(targetPath)
                val script = """
                    d=$qPath
                    if [ ! -d "${'$'}d" ]; then
                      echo "__ERR_NOT_DIR__"
                      exit 2
                    fi
                    find $qTarget -maxdepth 1 -mindepth 1 -type l -exec sh -c 'for p; do [ -d "${'$'}p" ] && printf "D|%s\n" "${'$'}p"; done' _ {} + 2>/dev/null
                    find $qTarget -maxdepth 1 -mindepth 1 -exec stat -c 'E|%F|%s|%Y|%A|%n' {} + 2>/dev/null
                    true
                """.trimIndent()
                val res = runRoot(script, timeoutSec = 20L)
                if (res.stdout.contains("__ERR_NOT_DIR__")) {
                    throw IllegalArgumentException("Not a directory: $cleanPath")
                }
                val dirSymlinkNames = HashSet<String>()
                val items = ArrayList<FileItem>()
                val mimeMap = MimeTypeMap.getSingleton()
                for (line in res.stdout.lineSequence()) {
                    if (line.isBlank()) continue
                    if (line.startsWith("D|")) {
                        val symName = line.substring(2).trimEnd('/').substringAfterLast('/')
                        if (symName.isNotEmpty()) dirSymlinkNames.add(symName)
                        continue
                    }
                    if (!line.startsWith("E|")) continue
                    val parts = line.split('|', limit = 6)
                    if (parts.size < 6) continue
                    val typeStr = parts[1]
                    val size = parts[2].toLongOrNull() ?: 0L
                    val mtimeSec = parts[3].toLongOrNull() ?: 0L
                    val perms = parts[4]
                    val rawPath = parts[5].trimEnd('/')
                    val name = rawPath.substringAfterLast('/')
                    if (name.isEmpty() || name == "." || name == "..") continue
                    val hidden = name.startsWith(".")
                    if (!showHidden && hidden) continue
                    val isLink = typeStr.contains("link", ignoreCase = true) || perms.startsWith("l")
                    val isDir = typeStr.equals("directory", ignoreCase = true) ||
                        perms.startsWith("d") ||
                        (isLink && name in dirSymlinkNames)
                    val fullPath = if (cleanPath == "/") "/$name" else "$cleanPath/$name"
                    val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val mime = if (isDir) {
                        "vnd.android.document/directory"
                    } else {
                        mimeMap.getMimeTypeFromExtension(ext) ?: "application/octet-stream"
                    }
                    items.add(
                        FileItem(
                            path = fullPath,
                            name = name,
                            isDirectory = isDir,
                            sizeBytes = if (isDir) 0L else size,
                            lastModifiedMillis = mtimeSec * 1000L,
                            extension = ext,
                            mimeType = mime,
                            isHidden = hidden,
                            isSymlink = isLink,
                            childCount = -1,
                            permissions = perms,
                            canRead = true,
                            canWrite = false,
                        ),
                    )
                }
                return@runCatching sortItems(items, sortField, sortOrder, foldersFirst)
            }

            // Fallback: IMountManager.listDirectory (MountNS)
            val svc = ensureMountManager()
            if (svc != null && caps.mountnsAvailable) {
                val names = svc.listDirectory(cleanPath)?.toList().orEmpty()
                val items = ArrayList<FileItem>(names.size)
                for (raw in names) {
                    val isDirHint = raw.endsWith("/")
                    val trimmed = raw.trimEnd('/')
                    val name = trimmed.substringAfterLast('/')
                    if (name.isEmpty() || name == "." || name == "..") continue
                    val hidden = name.startsWith(".")
                    if (!showHidden && hidden) continue
                    val fullPath = if (cleanPath == "/") "/$name" else "$cleanPath/$name"
                    val f = File(fullPath)
                    val isDir = isDirHint || f.isDirectory
                    val ext = if (isDir) "" else name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    items.add(
                        FileItem(
                            path = fullPath,
                            name = name,
                            isDirectory = isDir,
                            sizeBytes = if (isDir) 0L else runCatching { f.length() }.getOrDefault(0L),
                            lastModifiedMillis = runCatching { f.lastModified() }.getOrDefault(0L),
                            extension = ext,
                            mimeType = if (isDir) "vnd.android.document/directory"
                            else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream",
                            isHidden = hidden,
                            isSymlink = false,
                            childCount = -1,
                            permissions = if (isDir) "dr-xr-xr-x" else "-r--r--r--",
                            canRead = f.canRead(),
                            canWrite = false,
                        ),
                    )
                }
                return@runCatching sortItems(items, sortField, sortOrder, foldersFirst)
            }

            throw IllegalStateException("Root or MountManager access is required to browse $cleanPath")
        }
    }

    suspend fun readRootTextFile(path: String, maxBytes: Int = 512 * 1024): Result<Pair<String, Boolean>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val direct = File(path)
                if (direct.exists() && direct.canRead()) {
                    val bytes = ByteArray((maxBytes + 1).coerceAtLeast(1))
                    val read = direct.inputStream().use { it.read(bytes) }.coerceAtLeast(0)
                    val truncated = read > maxBytes
                    val len = if (truncated) maxBytes else read
                    return@runCatching String(bytes, 0, len, Charsets.UTF_8) to truncated
                }
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required to read $path")
                }
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.readFile(path, 0L, maxBytes)
                    val res = rpc.getOrNull()
                    if (res != null) {
                        return@runCatching String(res.data, Charsets.UTF_8) to res.truncated
                    }
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException) throw err
                }
                val qPath = shellQuote(path)
                val res = runRoot("head -c ${maxBytes + 1} $qPath", timeoutSec = 15L)
                if (!res.isSuccess && res.stdout.isEmpty()) {
                    throw IllegalStateException(res.stderr.ifBlank { "Failed to read $path" })
                }
                val bytes = res.stdout.toByteArray(Charsets.UTF_8)
                val truncated = bytes.size > maxBytes
                val text = if (truncated) String(bytes, 0, maxBytes, Charsets.UTF_8) else res.stdout
                text to truncated
            }
        }

    suspend fun exportRootFileToDownload(path: String, destDir: String): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required")
                }
                val outDir = File(destDir).apply { mkdirs() }
                val baseName = File(path).name.ifBlank { "exported_file" }
                var dest = File(outDir, baseName)
                var idx = 1
                while (dest.exists()) {
                    dest = File(outDir, "${baseName}_$idx")
                    idx++
                }
                if (ensureRootDaemon()) {
                    val myUid = Process.myUid()
                    val rpc = rootDaemonClient.copyFile(
                        srcPath = path,
                        dstPath = dest.absolutePath,
                        srcOffset = 0L,
                        length = -1L,
                        chmodMode = 0x1A4,
                        chownUid = myUid,
                        chownGid = myUid,
                    )
                    if (rpc.isSuccess) {
                        return@runCatching dest
                    }
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) {
                        runCatching { dest.delete() }
                        throw err
                    }
                    if (err is RootDaemonException) {
                        runCatching { dest.delete() }
                        throw err
                    }
                }
                val res = runRoot(
                    "cp -f ${shellQuote(path)} ${shellQuote(dest.absolutePath)} && chmod 644 ${shellQuote(dest.absolutePath)}",
                    timeoutSec = 120L,
                )
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "Export failed" })
                }
                dest
            }
        }

    // =========================================================================
    // 2. Partition Listing & Dumper
    // =========================================================================

    suspend fun listDevicePartitions(): Result<List<DevicePartitionInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            val resultMap = LinkedHashMap<String, DevicePartitionInfo>()

            if (caps.mountManagerAvailable && caps.blockdAvailable) {
                val svc = ensureMountManager()
                val entries = runCatching { svc?.listBlockDevices()?.toList().orEmpty() }.getOrDefault(emptyList())
                for (b in entries) {
                    val alias = b.byNameAlias.orEmpty().ifBlank { b.dmName.orEmpty() }.ifBlank { b.name.orEmpty() }
                    val devPath = when {
                        !b.byNameAlias.isNullOrBlank() -> "/dev/block/by-name/${b.byNameAlias}"
                        !b.dmName.isNullOrBlank() -> "/dev/block/mapper/${b.dmName}"
                        else -> b.devPath.orEmpty()
                    }
                    if (alias.isBlank() || devPath.isBlank()) continue
                    val isMapper = devPath.startsWith("/dev/block/mapper/") || !b.dmName.isNullOrBlank()
                    val key = "${if (isMapper) "m:" else "p:"}$alias"
                    resultMap[key] = DevicePartitionInfo(
                        name = alias,
                        devPath = devPath,
                        realPath = b.devPath.orEmpty().ifBlank { devPath },
                        sizeBytes = b.sizeBytes.coerceAtLeast(0L),
                        isMapper = isMapper,
                        fsType = b.fsType.orEmpty(),
                    )
                }
            }

            if (caps.hasRoot) {
                var daemonListed = false
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.listPartitions()
                    val daemonParts = rpc.getOrNull()
                    if (daemonParts != null) {
                        daemonListed = true
                        for (p in daemonParts) {
                            if (p.name.isBlank() || p.name == "control") continue
                            val devPath = p.byNamePath.ifBlank { p.realPath }
                            val isMapper = devPath.startsWith("/dev/block/mapper/")
                            val key = "${if (isMapper) "m:" else "p:"}${p.name}"
                            val existing = resultMap[key]
                            resultMap[key] = DevicePartitionInfo(
                                name = p.name,
                                devPath = devPath,
                                realPath = p.realPath.ifBlank { devPath },
                                sizeBytes = if (p.sizeBytes > 0L) p.sizeBytes else existing?.sizeBytes ?: 0L,
                                isMapper = isMapper,
                                fsType = p.fsType.ifBlank { existing?.fsType.orEmpty() },
                            )
                        }
                    } else if (rpc.exceptionOrNull() is CancellationException) {
                        throw rpc.exceptionOrNull()!!
                    }
                }
                if (!daemonListed) {
                val script = """
                    scan_dir() {
                      dir="${'$'}1"; kind="${'$'}2"
                      [ -d "${'$'}dir" ] || return
                      ls -l "${'$'}dir/" 2>/dev/null | while IFS= read -r line; do
                        case "${'$'}line" in
                          l*|b*) ;;
                          *) continue ;;
                        esac
                        case "${'$'}line" in
                          *" -> "*)
                            target="${'$'}{line##* -> }"
                            left="${'$'}{line% -> *}"
                            n="${'$'}{left##* }"
                            case "${'$'}target" in
                              /*) real="${'$'}target" ;;
                              ../*) real="/dev/block/${'$'}{target#../}" ;;
                              *) real="${'$'}dir/${'$'}target" ;;
                            esac
                            ;;
                          *)
                            n="${'$'}{line##* }"
                            real="${'$'}dir/${'$'}n"
                            ;;
                        esac
                        [ -n "${'$'}n" ] || continue
                        [ "${'$'}n" = "control" ] && continue
                        base="${'$'}{real##*/}"
                        sz="B0"
                        if [ -r "/sys/class/block/${'$'}base/size" ] && read sec < "/sys/class/block/${'$'}base/size" 2>/dev/null; then
                          sz="S${'$'}sec"
                        else
                          real=$(readlink -f "${'$'}dir/${'$'}n" 2>/dev/null || echo "${'$'}real")
                          base="${'$'}{real##*/}"
                          if [ -r "/sys/class/block/${'$'}base/size" ] && read sec < "/sys/class/block/${'$'}base/size" 2>/dev/null; then
                            sz="S${'$'}sec"
                          else
                            sz="B$(blockdev --getsize64 "${'$'}real" 2>/dev/null || echo 0)"
                          fi
                        fi
                        printf '%s|%s|%s/%s|%s|%s\n' "${'$'}kind" "${'$'}n" "${'$'}dir" "${'$'}n" "${'$'}real" "${'$'}sz"
                      done
                    }
                    scan_dir /dev/block/by-name p
                    scan_dir /dev/block/mapper m
                """.trimIndent()
                val res = runRoot(script, timeoutSec = 20L)
                for (line in res.stdout.lineSequence()) {
                    val parts = line.split('|')
                    if (parts.size < 5) continue
                    val isMapper = parts[0] == "m"
                    val name = parts[1]
                    val devPath = parts[2]
                    val realPath = parts[3]
                    val rawSize = parts[4].trim()
                    val size = when {
                        rawSize.startsWith("S") -> (rawSize.substring(1).trim().toLongOrNull() ?: 0L) * 512L
                        rawSize.startsWith("B") -> rawSize.substring(1).trim().toLongOrNull() ?: 0L
                        else -> rawSize.toLongOrNull() ?: 0L
                    }
                    if (name == "control") continue
                    val key = "${parts[0]}:$name"
                    val existing = resultMap[key]
                    resultMap[key] = DevicePartitionInfo(
                        name = name,
                        devPath = devPath,
                        realPath = realPath,
                        sizeBytes = if (size > 0L) size else existing?.sizeBytes ?: 0L,
                        isMapper = isMapper,
                        fsType = existing?.fsType.orEmpty(),
                    )
                }
                }
            }

            resultMap.values.sortedWith(
                compareBy<DevicePartitionInfo> { it.isMapper }
                    .thenBy { it.name.lowercase(Locale.ROOT) },
            )
        }
    }

    suspend fun dumpPartition(
        part: DevicePartitionInfo,
        destFile: File,
        onProgress: (writtenBytes: Long, totalBytes: Long) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) {
                throw SecurityException("Root access (KernelSU / Magisk / su) is required to dump raw partitions")
            }
            destFile.parentFile?.mkdirs()
            val srcDev = part.realPath.ifBlank { part.devPath }
            val total = part.sizeBytes.coerceAtLeast(0L)

            if (ensureRootDaemon()) {
                val myUid = Process.myUid()
                var lastEmitMs = 0L
                val rpc = rootDaemonClient.copyFile(
                    srcPath = srcDev,
                    dstPath = destFile.absolutePath,
                    srcOffset = 0L,
                    length = -1L,
                    chmodMode = 0x1A4,
                    chownUid = myUid,
                    chownGid = myUid,
                    onProgress = { copied, streamTotal ->
                        val now = System.currentTimeMillis()
                        val effectiveTotal = if (streamTotal > 0L) streamTotal else maxOf(total, copied)
                        if (lastEmitMs == 0L || now - lastEmitMs >= 150L || copied >= effectiveTotal) {
                            lastEmitMs = now
                            onProgress(copied, effectiveTotal)
                        }
                    },
                )
                if (rpc.isSuccess) {
                    val finalSize = rpc.getOrDefault(0L).let { if (it > 0L) it else runCatching { destFile.length() }.getOrDefault(total) }
                    onProgress(finalSize, maxOf(total, finalSize))
                    return@runCatching destFile
                }
                val err = rpc.exceptionOrNull()
                runCatching { destFile.delete() }
                if (err is CancellationException) throw err
                if (err is RootDaemonException) throw err
            }

            val qSrc = shellQuote(srcDev)
            val qDst = shellQuote(destFile.absolutePath)
            val progressJob = launch(Dispatchers.IO) {
                while (isActive) {
                    val written = runCatching { destFile.length() }.getOrDefault(0L)
                    onProgress(written, total)
                    delay(300L)
                }
            }
            try {
                val res = runRoot("dd if=$qSrc of=$qDst bs=4194304 status=none && chmod 644 $qDst", timeoutSec = 1800L)
                if (!res.isSuccess) {
                    runCatching { destFile.delete() }
                    throw IllegalStateException(res.combinedOutput.ifBlank { "dd failed (exit ${res.exitCode})" })
                }
                val finalSize = runCatching { destFile.length() }.getOrDefault(total)
                onProgress(finalSize, maxOf(total, finalSize))
                destFile
            } finally {
                progressJob.cancel()
            }
        }
    }

    // =========================================================================
    // 3. Image Mounting (.img & .iso) via MountManager/BlockD or Root
    // =========================================================================

    suspend fun mountImageFile(
        filePath: String,
        readOnly: Boolean = true,
        fsTypeHint: String = "",
        tempExtractedFile: String? = null,
        displayNameOverride: String? = null,
    ): Result<ActiveImageMount> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(filePath)
            if (!file.exists() || !file.isFile) {
                throw IllegalArgumentException("Image file not found: $filePath")
            }
            val caps = _capabilities.value
            val displayName = displayNameOverride ?: file.name
            val lowerName = file.name.lowercase(Locale.ROOT)
            val isIso = lowerName.endsWith(".iso") ||
                fsTypeHint.equals("iso9660", true) ||
                fsTypeHint.equals("udf", true)

            if (!isIso && caps.mountManagerAvailable && caps.blockdAvailable) {
                val blockdAttempt = mountViaBlockD(
                    file = file,
                    displayName = displayName,
                    offsetBytes = 0L,
                    sizeLimitBytes = 0L,
                    readOnly = readOnly,
                    fsTypeHint = fsTypeHint,
                    tempExtractedFile = tempExtractedFile,
                )
                if (blockdAttempt.isSuccess) {
                    return@runCatching blockdAttempt.getOrThrow()
                }
                if (!caps.hasRoot) {
                    throw blockdAttempt.exceptionOrNull()!!
                }
            }

            if (!caps.hasRoot) {
                if (isIso) {
                    throw IllegalStateException("Mounting ISO images requires Root (KernelSU / Magisk / su)")
                }
                throw IllegalStateException("MountManager/BlockD or Root access is required to mount images")
            }

            mountViaRootLoop(
                filePath = filePath,
                displayName = displayName,
                offsetBytes = 0L,
                sizeLimitBytes = 0L,
                readOnly = readOnly,
                fsTypeHint = fsTypeHint,
                isIso = isIso,
                tempExtractedFile = tempExtractedFile,
            )
        }
    }

    suspend fun mountRawImageRange(
        filePath: String,
        displayName: String,
        offsetBytes: Long,
        sizeLimitBytes: Long,
        fsTypeHint: String = "",
        readOnly: Boolean = true,
    ): Result<ActiveImageMount> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (caps.hasRoot) {
                return@runCatching mountViaRootLoop(
                    filePath = filePath,
                    displayName = displayName,
                    offsetBytes = offsetBytes,
                    sizeLimitBytes = sizeLimitBytes,
                    readOnly = readOnly,
                    fsTypeHint = fsTypeHint,
                    isIso = false,
                    tempExtractedFile = null,
                )
            }
            if (caps.mountManagerAvailable && caps.blockdAvailable) {
                return@runCatching mountViaBlockD(
                    file = File(filePath),
                    displayName = displayName,
                    offsetBytes = offsetBytes,
                    sizeLimitBytes = sizeLimitBytes,
                    readOnly = readOnly,
                    fsTypeHint = fsTypeHint,
                    tempExtractedFile = null,
                ).getOrThrow()
            }
            throw IllegalStateException("MountManager/BlockD or Root access is required")
        }
    }

    suspend fun mountRawMultiExtentViaDm(
        backingPath: String,
        displayName: String,
        dmTableLines: List<String>,
        fsTypeHint: String = "",
        backingIsBlockDevice: Boolean = false,
    ): Result<ActiveImageMount> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) {
                throw SecurityException("Multi-extent dm-linear mounting requires Root access")
            }
            val safeTag = sanitizeMountName(displayName)
            val id = UUID.randomUUID().toString().take(8)
            val dmName = "avium_super_${safeTag}_$id"
            val mountPoint = "$MOUNT_BASE_DIR/super_${safeTag}_$id"

            val loopDev = if (backingIsBlockDevice) {
                backingPath
            } else {
                val loRes = runRoot("losetup -f --show -r ${shellQuote(backingPath)}", timeoutSec = 20L)
                val dev = loRes.stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
                if (!loRes.isSuccess || !dev.startsWith("/dev/")) {
                    throw IllegalStateException("losetup failed: ${loRes.combinedOutput}")
                }
                dev
            }

            val finalTable = dmTableLines.joinToString("\n") { it.replace("__DEV__", loopDev) }
            val createCmd = "printf '%s\\n' ${shellQuote(finalTable)} | dmsetup create ${shellQuote(dmName)} --readonly"
            val dmRes = runRoot(createCmd, timeoutSec = 20L)
            if (!dmRes.isSuccess) {
                if (!backingIsBlockDevice) runRoot("losetup -d ${shellQuote(loopDev)}", timeoutSec = 10L)
                throw IllegalStateException("dmsetup create failed: ${dmRes.combinedOutput}")
            }

            val dmDev = "/dev/block/mapper/$dmName"
            val mountAttempt = mountBlockDeviceAt(
                blockDev = dmDev,
                mountPoint = mountPoint,
                readOnly = true,
                fsTypeHint = fsTypeHint,
                isIso = false,
            )
            if (mountAttempt.isFailure) {
                runRoot("dmsetup remove ${shellQuote(dmName)} 2>/dev/null; true", timeoutSec = 10L)
                if (!backingIsBlockDevice) runRoot("losetup -d ${shellQuote(loopDev)} 2>/dev/null; true", timeoutSec = 10L)
                throw mountAttempt.exceptionOrNull()!!
            }

            val mountedFs = mountAttempt.getOrThrow()
            val entry = ActiveImageMount(
                id = id,
                sourcePath = backingPath,
                displayName = displayName,
                mountPoint = mountPoint,
                loopDev = if (backingIsBlockDevice) "" else loopDev,
                dmName = dmName,
                fsType = mountedFs,
                readOnly = true,
                backend = "Root-DM",
            )
            registerActiveMount(entry)
            entry
        }
    }

    suspend fun mountExistingBlockDeviceRo(
        blockDev: String,
        displayName: String,
        fsTypeHint: String = "",
    ): Result<ActiveImageMount> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) {
                throw SecurityException("Root access required")
            }
            val safeTag = sanitizeMountName(displayName)
            val id = UUID.randomUUID().toString().take(8)
            val mountPoint = "$MOUNT_BASE_DIR/${safeTag}_$id"
            val fs = mountBlockDeviceAt(blockDev, mountPoint, readOnly = true, fsTypeHint = fsTypeHint, isIso = false).getOrThrow()
            val entry = ActiveImageMount(
                id = id,
                sourcePath = blockDev,
                displayName = displayName,
                mountPoint = mountPoint,
                loopDev = "",
                dmName = null,
                fsType = fs,
                readOnly = true,
                backend = "Root",
            )
            registerActiveMount(entry)
            entry
        }
    }

    private suspend fun mountViaBlockD(
        file: File,
        displayName: String,
        offsetBytes: Long,
        sizeLimitBytes: Long,
        readOnly: Boolean,
        fsTypeHint: String,
        tempExtractedFile: String?,
    ): Result<ActiveImageMount> = runCatching {
        val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
        val uri = FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, file)
        context.grantUriPermission(MM_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)

        val assetId = svc.importAsset(uri, true)
        if (assetId.isNullOrBlank()) throw IllegalStateException("importAsset returned empty id")

        var status = ""
        for (attempt in 0 until 600) {
            status = svc.getAssetStatus(assetId).orEmpty()
            if (status == "READY") break
            if (status.startsWith("ERROR", ignoreCase = true)) {
                runCatching { svc.deleteAsset(assetId) }
                throw IllegalStateException(status)
            }
            delay(250L)
        }
        if (status != "READY") {
            runCatching { svc.deleteAsset(assetId) }
            throw IllegalStateException("Image import timed out ($status)")
        }

        val loopShortName = "af_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val loopId = try {
            svc.attachLoop(loopShortName, assetId, offsetBytes, sizeLimitBytes, readOnly)
        } catch (t: Throwable) {
            runCatching { svc.deleteAsset(assetId) }
            throw t
        }
        val mountPath = try {
            svc.mountManagedDevice(loopId, fsTypeHint, readOnly)
        } catch (t: Throwable) {
            runCatching { svc.detachLoop(loopId) }
            runCatching { svc.deleteAsset(assetId) }
            throw t
        }

        val entry = ActiveImageMount(
            id = loopShortName,
            sourcePath = file.absolutePath,
            displayName = displayName,
            mountPoint = mountPath,
            loopDev = loopId,
            dmName = null,
            fsType = fsTypeHint.ifBlank { "auto" },
            readOnly = readOnly,
            backend = "BlockD",
            assetId = assetId,
            managedLoopId = loopId,
            tempExtractedFile = tempExtractedFile,
        )
        registerActiveMount(entry)
        entry
    }

    private suspend fun mountViaRootLoop(
        filePath: String,
        displayName: String,
        offsetBytes: Long,
        sizeLimitBytes: Long,
        readOnly: Boolean,
        fsTypeHint: String,
        isIso: Boolean,
        tempExtractedFile: String?,
    ): ActiveImageMount {
        val safeName = sanitizeMountName(displayName)
        val id = UUID.randomUUID().toString().take(8)
        val mountPoint = "$MOUNT_BASE_DIR/${safeName}_$id"

        val loArgs = buildString {
            append("losetup -f --show")
            if (readOnly) append(" -r")
            if (offsetBytes > 0L) append(" -o $offsetBytes")
            if (sizeLimitBytes > 0L) append(" --sizelimit $sizeLimitBytes")
            append(' ').append(shellQuote(filePath))
        }
        val loRes = runRoot(loArgs, timeoutSec = 20L)
        val loopDev = loRes.stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        if (!loRes.isSuccess || !loopDev.startsWith("/dev/")) {
            throw IllegalStateException("losetup failed: ${loRes.combinedOutput}")
        }

        val mountRes = mountBlockDeviceAt(loopDev, mountPoint, readOnly, fsTypeHint, isIso)
        if (mountRes.isFailure) {
            runRoot(
                "losetup -d ${shellQuote(loopDev)} 2>/dev/null; rmdir ${shellQuote(mountPoint)} 2>/dev/null; true",
                timeoutSec = 10L,
            )
            throw mountRes.exceptionOrNull()!!
        }

        val entry = ActiveImageMount(
            id = id,
            sourcePath = filePath,
            displayName = displayName,
            mountPoint = mountPoint,
            loopDev = loopDev,
            dmName = null,
            fsType = mountRes.getOrThrow(),
            readOnly = readOnly,
            backend = "Root",
            tempExtractedFile = tempExtractedFile,
        )
        registerActiveMount(entry)
        return entry
    }

    private suspend fun mountBlockDeviceAt(
        blockDev: String,
        mountPoint: String,
        readOnly: Boolean,
        fsTypeHint: String,
        isIso: Boolean,
    ): Result<String> = runCatching {
        val qDev = shellQuote(blockDev)
        val qMnt = shellQuote(mountPoint)
        runRoot("mkdir -p $MOUNT_BASE_DIR $qMnt && chmod 0755 $MOUNT_BASE_DIR", timeoutSec = 10L)

        val detected = if (fsTypeHint.isNotBlank() && !fsTypeHint.equals("auto", true)) {
            fsTypeHint.lowercase(Locale.ROOT)
        } else {
            runRoot("blkid -s TYPE -o value $qDev 2>/dev/null || true", timeoutSec = 10L)
                .stdout.trim().lowercase(Locale.ROOT)
        }

        val candidates = LinkedHashSet<String>()
        if (detected.isNotBlank()) candidates.add(detected)
        if (isIso) {
            candidates.add("iso9660")
            candidates.add("udf")
        }
        candidates.addAll(listOf("erofs", "ext4", "f2fs", "exfat", "vfat", "ntfs", "squashfs", "iso9660", "udf"))

        val roFlag = if (readOnly) "ro" else "rw"
        val errors = ArrayList<String>()

        for (fs in candidates) {
            val opts = if (fs == "erofs" || fs == "iso9660" || fs == "udf" || fs == "squashfs") "ro" else roFlag
            val cmd = if (fs == "ntfs") {
                "(mount -t ntfs3 -o $opts $qDev $qMnt 2>&1 || mount -t ntfs -o $opts $qDev $qMnt 2>&1 || mount.ntfs -o $opts $qDev $qMnt 2>&1)"
            } else {
                "mount -t ${shellQuote(fs)} -o $opts $qDev $qMnt"
            }
            val res = runRoot(cmd, timeoutSec = 15L)
            if (res.isSuccess) {
                return@runCatching fs
            }
            errors.add("$fs: ${res.combinedOutput.take(120)}")
        }

        val autoRes = runRoot("mount -o $roFlag $qDev $qMnt", timeoutSec = 15L)
        if (autoRes.isSuccess) {
            return@runCatching detected.ifBlank { "auto" }
        }
        throw IllegalStateException("Mount failed: ${errors.firstOrNull() ?: autoRes.combinedOutput}")
    }

    suspend fun unmountImage(mount: ActiveImageMount): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (mount.backend == "BlockD") {
                val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
                mount.managedLoopId?.let { loopId ->
                    runCatching { svc.unmountManagedDevice(loopId) }
                    runCatching { svc.detachLoop(loopId) }
                }
                mount.assetId?.let { aid ->
                    runCatching { svc.deleteAsset(aid) }
                }
            } else {
                val qMnt = shellQuote(mount.mountPoint)
                val cmds = buildString {
                    append("(umount $qMnt 2>/dev/null || umount -f $qMnt 2>/dev/null || umount -l $qMnt 2>/dev/null || true); ")
                    if (!mount.dmName.isNullOrBlank()) {
                        append("dmsetup remove ${shellQuote(mount.dmName)} 2>/dev/null || true; ")
                    }
                    if (mount.loopDev.startsWith("/dev/")) {
                        append("losetup -d ${shellQuote(mount.loopDev)} 2>/dev/null || true; ")
                    }
                    append("rmdir $qMnt 2>/dev/null || true")
                }
                runRoot(cmds, timeoutSec = 20L)
            }
            mount.tempExtractedFile?.let { tmp ->
                runCatching { File(tmp).delete() }
            }
            _activeMounts.value = _activeMounts.value.filterNot { it.id == mount.id }
        }
    }

    private fun registerActiveMount(entry: ActiveImageMount) {
        _activeMounts.value = _activeMounts.value.filterNot { it.mountPoint == entry.mountPoint } + entry
    }

    // =========================================================================
    // 4. DSU Partition Management
    // =========================================================================

    suspend fun listDsuSlots(): Result<List<DsuSlotUi>> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (caps.mountManagerAvailable && caps.dsuAvailable) {
                val svc = ensureMountManager()
                val slots = svc?.listDsuSlots()?.toList().orEmpty()
                return@runCatching slots.map { s ->
                    DsuSlotUi(
                        slot = s.slot.orEmpty(),
                        active = s.active,
                        running = s.running,
                        enabled = s.enabled,
                        partitions = s.partitions?.map { p ->
                            DsuPartitionUi(
                                slot = p.slot.orEmpty(),
                                name = p.name.orEmpty(),
                                mapped = p.mapped,
                                blockDevice = p.blockDevice.orEmpty(),
                                verityDevice = p.verityDevice.orEmpty(),
                                mountPath = p.mountPath.orEmpty(),
                                fsType = p.fsType.orEmpty(),
                                sizeBytes = p.sizeBytes,
                                readOnly = p.readOnly,
                                hasAvbHashtree = p.hasAvbHashtree,
                                inUseByRunningDsu = p.inUseByRunningDsu,
                            )
                        }.orEmpty(),
                        userdataExternalMounted = s.userdataExternalMounted,
                        userdataExternalPath = s.userdataExternalPath.orEmpty(),
                        isRootFallback = false,
                    )
                }
            }

            if (caps.hasRoot) {
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.listDsu()
                    val daemonDsu = rpc.getOrNull()
                    if (daemonDsu != null) {
                        val parts = daemonDsu.map { d ->
                            DsuPartitionUi(
                                slot = "gsi",
                                name = d.name,
                                mapped = true,
                                blockDevice = d.devicePath.ifBlank { "/dev/block/mapper/${d.name}" },
                                verityDevice = "",
                                mountPath = d.mountPoint,
                                fsType = d.fsType,
                                sizeBytes = d.sizeBytes.coerceAtLeast(0L),
                                readOnly = d.readOnly,
                                hasAvbHashtree = false,
                                inUseByRunningDsu = false,
                            )
                        }
                        return@runCatching if (parts.isEmpty()) emptyList() else listOf(
                            DsuSlotUi(
                                slot = "gsi",
                                active = true,
                                running = false,
                                enabled = true,
                                partitions = parts,
                                userdataExternalMounted = false,
                                userdataExternalPath = "",
                                isRootFallback = true,
                            ),
                        )
                    } else if (rpc.exceptionOrNull() is CancellationException) {
                        throw rpc.exceptionOrNull()!!
                    }
                }
                val script = """
                    set -- /dev/block/mapper/*_gsi*
                    if [ ! -e "${'$'}1" ]; then
                      exit 0
                    fi
                    ls -l /dev/block/mapper/ 2>/dev/null | while IFS= read -r line; do
                      case "${'$'}line" in
                        *"_gsi"*) ;;
                        *) continue ;;
                      esac
                      case "${'$'}line" in
                        l*|b*) ;;
                        *) continue ;;
                      esac
                      case "${'$'}line" in
                        *" -> "*)
                          target="${'$'}{line##* -> }"
                          left="${'$'}{line% -> *}"
                          n="${'$'}{left##* }"
                          case "${'$'}target" in
                            /*) real="${'$'}target" ;;
                            ../*) real="/dev/block/${'$'}{target#../}" ;;
                            *) real="/dev/block/mapper/${'$'}target" ;;
                          esac
                          ;;
                        *)
                          n="${'$'}{line##* }"
                          real="/dev/block/mapper/${'$'}n"
                          ;;
                      esac
                      base="${'$'}{real##*/}"
                      sz="B0"
                      if [ -r "/sys/class/block/${'$'}base/size" ] && read sec < "/sys/class/block/${'$'}base/size" 2>/dev/null; then
                        sz="S${'$'}sec"
                      else
                        sz="B$(blockdev --getsize64 "${'$'}real" 2>/dev/null || echo 0)"
                      fi
                      printf 'P|%s|/dev/block/mapper/%s|%s|%s\n' "${'$'}n" "${'$'}n" "${'$'}real" "${'$'}sz"
                    done
                    echo '__AVIUM_BLKID__'
                    blkid "${'$'}@" 2>/dev/null || true
                    echo '__AVIUM_MOUNTS__'
                    cat /proc/mounts 2>/dev/null || true
                """.trimIndent()
                val res = runRoot(script, timeoutSec = 15L)
                val rawDevs = ArrayList<Array<String>>()
                val fsByDev = HashMap<String, String>()
                val mountByDev = HashMap<String, String>()
                val typeRegex = Regex("""TYPE="([^"]+)"""")
                var section = 0
                for (line in res.stdout.lineSequence()) {
                    when (line) {
                        "__AVIUM_BLKID__" -> {
                            section = 1
                            continue
                        }
                        "__AVIUM_MOUNTS__" -> {
                            section = 2
                            continue
                        }
                    }
                    when (section) {
                        0 -> {
                            if (!line.startsWith("P|")) continue
                            val cols = line.split('|')
                            if (cols.size >= 5) {
                                rawDevs.add(arrayOf(cols[1], cols[2], cols[3], cols[4]))
                            }
                        }
                        1 -> {
                            val colonIdx = line.indexOf(':')
                            if (colonIdx > 0) {
                                val dev = line.substring(0, colonIdx).trim()
                                val fs = typeRegex.find(line)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                                if (fs.isNotEmpty()) {
                                    fsByDev[dev] = fs
                                    fsByDev[dev.substringAfterLast('/')] = fs
                                }
                            }
                        }
                        2 -> {
                            val sp1 = line.indexOf(' ')
                            if (sp1 <= 0) continue
                            val sp2 = line.indexOf(' ', sp1 + 1)
                            if (sp2 <= sp1 + 1) continue
                            val dev = line.substring(0, sp1)
                            val mnt = line.substring(sp1 + 1, sp2)
                            mountByDev.putIfAbsent(dev, mnt)
                        }
                    }
                }
                val parts = ArrayList<DsuPartitionUi>(rawDevs.size)
                for (row in rawDevs) {
                    val name = row[0]
                    val blockDev = row[1]
                    val realDev = row[2]
                    val rawSize = row[3].trim()
                    val size = when {
                        rawSize.startsWith("S") -> (rawSize.substring(1).trim().toLongOrNull() ?: 0L) * 512L
                        rawSize.startsWith("B") -> rawSize.substring(1).trim().toLongOrNull() ?: 0L
                        else -> rawSize.toLongOrNull() ?: 0L
                    }
                    val fs = fsByDev[blockDev] ?: fsByDev[realDev] ?: fsByDev[name] ?: ""
                    val mnt = mountByDev[realDev] ?: mountByDev[blockDev] ?: ""
                    parts.add(
                        DsuPartitionUi(
                            slot = "gsi",
                            name = name,
                            mapped = true,
                            blockDevice = blockDev,
                            verityDevice = "",
                            mountPath = mnt,
                            fsType = fs,
                            sizeBytes = size,
                            readOnly = true,
                            hasAvbHashtree = false,
                            inUseByRunningDsu = false,
                        ),
                    )
                }
                return@runCatching if (parts.isEmpty()) emptyList() else listOf(
                    DsuSlotUi(
                        slot = "gsi",
                        active = true,
                        running = false,
                        enabled = true,
                        partitions = parts,
                        userdataExternalMounted = false,
                        userdataExternalPath = "",
                        isRootFallback = true,
                    ),
                )
            }
            emptyList()
        }
    }

    suspend fun mapDsuPartition(
        slot: String,
        partitionName: String,
        enableVerity: Boolean = false,
        readOnly: Boolean = true,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
            svc.mapDsuPartition(slot, partitionName, enableVerity, readOnly)
            Unit
        }
    }

    suspend fun unmapDsuPartition(slot: String, partitionName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
                svc.unmapDsuPartition(slot, partitionName)
            }
        }

    suspend fun mountDsuPartition(
        slot: String,
        partitionName: String,
        fsType: String = "",
        readOnly: Boolean = true,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (caps.mountManagerAvailable && caps.dsuAvailable) {
                val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
                return@runCatching svc.mountDsuPartition(slot, partitionName, fsType, readOnly).orEmpty()
            }
            if (caps.hasRoot) {
                val dev = "/dev/block/mapper/$partitionName"
                val mnt = "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(partitionName)}"
                mountBlockDeviceAt(dev, mnt, readOnly = readOnly, fsTypeHint = fsType, isIso = false).getOrThrow()
                return@runCatching mnt
            }
            throw IllegalStateException("MountManager or Root required")
        }
    }

    suspend fun unmountDsuPartition(
        slot: String,
        partitionName: String,
        mountPath: String = "",
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (caps.mountManagerAvailable && caps.dsuAvailable) {
                val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
                svc.unmountDsuPartition(slot, partitionName)
                return@runCatching
            }
            if (caps.hasRoot) {
                val target = mountPath.ifBlank { "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(partitionName)}" }
                runRoot(
                    "umount ${shellQuote(target)} 2>/dev/null || umount -l ${shellQuote(target)} 2>/dev/null; rmdir ${shellQuote(target)} 2>/dev/null || true",
                    timeoutSec = 15L,
                )
                return@runCatching
            }
            throw IllegalStateException("MountManager or Root required")
        }
    }

    suspend fun mountDsuUserdataAsExternal(
        slot: String,
        userId: Int = 0,
        secret: String = "",
        readOnly: Boolean = true,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
            svc.mountDsuUserdataAsExternal(slot, userId, secret, readOnly).orEmpty()
        }
    }

    suspend fun unmountDsuUserdataExternal(slot: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
            svc.unmountDsuUserdataExternal(slot)
        }
    }

    // =========================================================================
    // 5. External Storage Disks & Partition Table (Non-Root + Root Enhanced)
    // =========================================================================

    private fun reflectField(obj: Any, name: String): Any? = runCatching {
        obj.javaClass.getField(name).get(obj)
    }.getOrNull()

    private fun reflectCall(obj: Any, name: String): Any? = runCatching {
        obj.javaClass.getMethod(name).invoke(obj)
    }.getOrNull()

    private fun reflectStorageCall(methodName: String, vararg args: Any) {
        val sm = storageManager ?: throw IllegalStateException("StorageManager unavailable")
        val paramTypes = args.map {
            when (it) {
                is Int -> Int::class.javaPrimitiveType!!
                else -> it.javaClass
            }
        }.toTypedArray()
        try {
            sm.javaClass.getMethod(methodName, *paramTypes).invoke(sm, *args)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw (e.targetException ?: e)
        }
    }

    suspend fun listExternalDisks(): List<ExternalDiskInfo> = withContext(Dispatchers.IO) {
        val sm = storageManager ?: return@withContext emptyList()
        val disks: List<Any> = runCatching {
            @Suppress("UNCHECKED_CAST")
            (sm.javaClass.getMethod("getDisks").invoke(sm) as? List<Any>).orEmpty()
        }.getOrDefault(emptyList())
        val allVolumes: List<Any> = runCatching {
            @Suppress("UNCHECKED_CAST")
            (sm.javaClass.getMethod("getVolumes").invoke(sm) as? List<Any>).orEmpty()
        }.getOrDefault(emptyList())

        if (disks.isNotEmpty()) {
            val bestDescMethod = runCatching {
                val volCls = Class.forName("android.os.storage.VolumeInfo")
                sm.javaClass.getMethod("getBestVolumeDescription", volCls)
            }.getOrNull()

            return@withContext disks.map { disk ->
                val diskId = (reflectField(disk, "id") as? String).orEmpty()
                val childVols = allVolumes.filter { (reflectField(it, "diskId") as? String) == diskId }.map { vol ->
                    val volId = (reflectField(vol, "id") as? String).orEmpty()
                    val fsLabel = (reflectField(vol, "fsLabel") as? String).orEmpty()
                    val bestLabel = runCatching {
                        bestDescMethod?.invoke(sm, vol) as? String
                    }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: fsLabel.takeIf { it.isNotBlank() }
                        ?: volId
                    val state = (reflectField(vol, "state") as? Int) ?: 0
                    val type = (reflectField(vol, "type") as? Int) ?: -1
                    val pathFile = reflectCall(vol, "getPath") as? File
                    val internalFile = reflectCall(vol, "getInternalPath") as? File
                    ExternalVolumeEntry(
                        id = volId,
                        diskId = diskId,
                        label = bestLabel,
                        fsLabel = fsLabel,
                        fsUuid = (reflectField(vol, "fsUuid") as? String).orEmpty(),
                        fsType = (reflectField(vol, "fsType") as? String).orEmpty(),
                        state = state,
                        stateLabel = volumeStateLabel(state),
                        path = pathFile?.absolutePath.orEmpty(),
                        internalPath = internalFile?.absolutePath.orEmpty(),
                        isMounted = state == VOL_STATE_MOUNTED || state == VOL_STATE_MOUNTED_READ_ONLY,
                        isPublic = type == VOL_TYPE_PUBLIC,
                    )
                }
                val sysPath = (reflectField(disk, "sysPath") as? String).orEmpty()
                val desc = (reflectCall(disk, "getDescription") as? String)?.takeIf { it.isNotBlank() }
                    ?: (reflectField(disk, "label") as? String)?.takeIf { it.isNotBlank() }
                    ?: diskId
                ExternalDiskInfo(
                    id = diskId,
                    description = desc,
                    sizeBytes = ((reflectField(disk, "size") as? Long) ?: 0L).coerceAtLeast(0L),
                    sysPath = sysPath,
                    blockDevPath = resolveDiskBlockDev(sysPath, diskId),
                    isSd = (reflectCall(disk, "isSd") as? Boolean) == true,
                    isUsb = (reflectCall(disk, "isUsb") as? Boolean) == true,
                    isAdoptable = (reflectCall(disk, "isAdoptable") as? Boolean) == true,
                    volumes = childVols,
                )
            }
        }

        // Public-SDK fallback for standalone non-privileged APK installations
        sm.storageVolumes.filter { !it.isPrimary }.mapNotNull { sv ->
            val dir = StorageVolumeRepository.getVolumeDirectory(sv) ?: return@mapNotNull null
            val uuid = sv.uuid.orEmpty()
            val desc = runCatching { sv.getDescription(context) }.getOrNull().orEmpty().ifBlank { dir.name }
            val total = runCatching {
                val st = android.os.StatFs(dir.absolutePath)
                st.blockCountLong * st.blockSizeLong
            }.getOrDefault(0L)
            val volEntry = ExternalVolumeEntry(
                id = uuid.ifBlank { dir.name },
                diskId = "public:${uuid.ifBlank { dir.name }}",
                label = desc,
                fsLabel = desc,
                fsUuid = uuid,
                fsType = "",
                state = VOL_STATE_MOUNTED,
                stateLabel = volumeStateLabel(VOL_STATE_MOUNTED),
                path = dir.absolutePath,
                internalPath = dir.absolutePath,
                isMounted = true,
                isPublic = true,
            )
            ExternalDiskInfo(
                id = volEntry.diskId,
                description = desc,
                sizeBytes = total,
                sysPath = "",
                blockDevPath = null,
                isSd = sv.isRemovable,
                isUsb = false,
                isAdoptable = false,
                volumes = listOf(volEntry),
            )
        }
    }

    suspend fun mountVolume(volId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { reflectStorageCall("mount", volId) }
    }

    suspend fun unmountVolume(volId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { reflectStorageCall("unmount", volId) }
    }

    suspend fun formatVolume(volId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { reflectStorageCall("format", volId) }
    }

    suspend fun partitionPublic(diskId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { reflectStorageCall("partitionPublic", diskId) }
    }

    suspend fun partitionPrivate(diskId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { reflectStorageCall("partitionPrivate", diskId) }
    }

    suspend fun partitionMixed(diskId: String, ratio: Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching { reflectStorageCall("partitionMixed", diskId, ratio.coerceIn(10, 90)) }
    }

    private suspend fun verifyRemovableExternalDisk(blockDev: String): String {
        if (!_capabilities.value.hasRoot) {
            throw SecurityException("Root access required for sgdisk operations")
        }
        val clean = blockDev.trim()
        val match = Regex("^/dev/block/(sd[a-z]+|mmcblk[0-9]+)$").matchEntire(clean)
            ?: throw SecurityException("Refusing partition table operation on non-disk device: $clean")
        val base = match.groupValues[1]

        val guardScript = """
            base=${shellQuote(base)}
            rem=$(cat "/sys/class/block/${'$'}base/removable" 2>/dev/null || echo 0)
            devlink=$(readlink -f "/sys/class/block/${'$'}base/device" 2>/dev/null || echo "")
            for crit in super userdata boot boot_a boot_b metadata system system_a; do
              if [ -e "/dev/block/by-name/${'$'}crit" ]; then
                rp=$(readlink -f "/dev/block/by-name/${'$'}crit" 2>/dev/null || echo "")
                case "${'$'}rp" in
                  "/dev/block/${'$'}base"* )
                    echo "INTERNAL_CRITICAL:${'$'}crit->${'$'}rp"
                    exit 10
                    ;;
                esac
              fi
            done
            if [ "${'$'}rem" = "1" ]; then
              echo "OK:removable"
              exit 0
            fi
            case "${'$'}devlink" in
              *usb* ) echo "OK:usb"; exit 0 ;;
              *mmc_host* )
                if [ "${'$'}base" != "mmcblk0" ]; then
                  echo "OK:sd"
                  exit 0
                fi
                ;;
            esac
            echo "NOT_REMOVABLE:rem=${'$'}rem,link=${'$'}devlink"
            exit 11
        """.trimIndent()
        val res = runRoot(guardScript, timeoutSec = 10L)
        if (!res.isSuccess || !res.stdout.contains("OK:")) {
            throw SecurityException("Safety guard blocked internal disk $clean (${res.combinedOutput})")
        }
        return clean
    }

    suspend fun readPartitionTable(blockDev: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) throw SecurityException("Root access required")
            val qDev = shellQuote(blockDev.trim())
            val res = runRoot(
                "echo '=== GPT / MBR (sgdisk -p) ==='; sgdisk -p $qDev 2>&1; echo ''; echo '=== Filesystems (blkid) ==='; blkid ${qDev}* 2>&1 || true",
                timeoutSec = 15L,
            )
            res.combinedOutput.ifBlank { "(empty output)" }
        }
    }

    suspend fun createExternalPartition(
        blockDev: String,
        sizeMb: Long,
        typeCode: String = "0700",
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val safeDev = verifyRemovableExternalDisk(blockDev)
            val safeType = if (Regex("^[0-9A-Fa-f]{4}$").matches(typeCode.trim())) typeCode.trim() else "0700"
            val spec = if (sizeMb > 0L) "0:0:+${sizeMb}M" else "0:0:0"
            val qDev = shellQuote(safeDev)
            val res = runRoot(
                "sgdisk -n $spec -t 0:$safeType $qDev 2>&1 && (blockdev --rereadpt $qDev 2>/dev/null || true)",
                timeoutSec = 30L,
            )
            if (!res.isSuccess) throw IllegalStateException(res.combinedOutput.ifBlank { "sgdisk failed" })
            res.combinedOutput
        }
    }

    suspend fun deleteExternalPartition(blockDev: String, partNum: Int): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (partNum <= 0) throw IllegalArgumentException("Invalid partition number: $partNum")
                val safeDev = verifyRemovableExternalDisk(blockDev)
                val qDev = shellQuote(safeDev)
                val res = runRoot(
                    "sgdisk -d $partNum $qDev 2>&1 && (blockdev --rereadpt $qDev 2>/dev/null || true)",
                    timeoutSec = 30L,
                )
                if (!res.isSuccess) throw IllegalStateException(res.combinedOutput.ifBlank { "sgdisk delete failed" })
                res.combinedOutput
            }
        }

    suspend fun zapAndInitGpt(blockDev: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val safeDev = verifyRemovableExternalDisk(blockDev)
            val qDev = shellQuote(safeDev)
            val res = runRoot(
                "for m in $(grep -F ${shellQuote(safeDev)} /proc/mounts | cut -d' ' -f2); do umount \"${'$'}m\" 2>/dev/null || true; done; " +
                    "sgdisk --zap-all $qDev 2>&1 && sgdisk -o $qDev 2>&1 && (blockdev --rereadpt $qDev 2>/dev/null || true)",
                timeoutSec = 30L,
            )
            if (!res.isSuccess) throw IllegalStateException(res.combinedOutput.ifBlank { "GPT init failed" })
            res.combinedOutput
        }
    }

    // =========================================================================
    // 6. Multi-Filesystem Check & Repair
    // =========================================================================

    suspend fun checkOrRepairFilesystem(
        targetPath: String,
        fsType: String = "auto",
        mode: FsRepairMode = FsRepairMode.CHECK_ONLY,
        managedResourceId: String? = null,
    ): Result<FsRepairResult> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value

            if (!managedResourceId.isNullOrBlank() && caps.mountManagerAvailable && caps.blockdAvailable && !caps.hasRoot) {
                val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
                val resolvedFs = if (fsType.equals("auto", true)) "" else fsType.lowercase(Locale.ROOT)
                val exit = svc.checkManagedDevice(managedResourceId, resolvedFs)
                return@runCatching FsRepairResult(
                    exitCode = exit,
                    fsType = resolvedFs.ifBlank { "auto" },
                    target = managedResourceId,
                    mode = mode,
                    output = "MountManager/BlockD checkManagedDevice($managedResourceId) exited with code $exit",
                )
            }

            if (!caps.hasRoot) {
                throw SecurityException("Root access (KernelSU / Magisk / su) or BlockD is required for filesystem check & repair")
            }

            val cleanTarget = targetPath.trim()
            if (cleanTarget.isEmpty()) throw IllegalArgumentException("Target path is required")

            val isBlockDev = cleanTarget.startsWith("/dev/")
            var loopDev: String? = null
            val workDev = if (isBlockDev) {
                val mountCheck = runRoot(
                    "real=$(readlink -f ${shellQuote(cleanTarget)} 2>/dev/null || echo ${shellQuote(cleanTarget)}); " +
                        "grep -E \"^(${'$'}real|${cleanTarget}) \" /proc/mounts 2>/dev/null || true",
                    timeoutSec = 10L,
                )
                for (line in mountCheck.stdout.lineSequence()) {
                    val mnt = line.split(' ').getOrNull(1).orEmpty()
                    if (isProtectedSystemMount(mnt)) {
                        throw SecurityException("Refusing fsck on active system mount: $mnt ($cleanTarget)")
                    }
                }
                cleanTarget
            } else {
                val roFlag = if (mode == FsRepairMode.CHECK_ONLY) "-r" else ""
                val loRes = runRoot("losetup -f --show $roFlag ${shellQuote(cleanTarget)}", timeoutSec = 20L)
                val dev = loRes.stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
                if (!loRes.isSuccess || !dev.startsWith("/dev/")) {
                    throw IllegalStateException("Failed to attach loop device: ${loRes.combinedOutput}")
                }
                loopDev = dev
                dev
            }

            try {
                val qDev = shellQuote(workDev)
                val resolvedFs = if (fsType.isBlank() || fsType.equals("auto", true)) {
                    runRoot("blkid -s TYPE -o value $qDev 2>/dev/null || true", timeoutSec = 10L)
                        .stdout.trim().lowercase(Locale.ROOT)
                } else {
                    fsType.lowercase(Locale.ROOT)
                }
                if (resolvedFs.isBlank()) {
                    throw IllegalStateException("Unable to detect filesystem type on $cleanTarget; please select FS type manually")
                }

                val cmd = when (resolvedFs) {
                    "ext4", "ext3", "ext2" -> when (mode) {
                        FsRepairMode.CHECK_ONLY -> "e2fsck -n -f $qDev"
                        FsRepairMode.AUTO_REPAIR -> "e2fsck -p -f $qDev"
                        FsRepairMode.DEEP_REPAIR -> "e2fsck -y -f $qDev"
                    }
                    "f2fs" -> when (mode) {
                        FsRepairMode.CHECK_ONLY -> "fsck.f2fs --dry-run $qDev"
                        FsRepairMode.AUTO_REPAIR -> "fsck.f2fs -p $qDev"
                        FsRepairMode.DEEP_REPAIR -> "fsck.f2fs -f -a $qDev"
                    }
                    "exfat" -> when (mode) {
                        FsRepairMode.CHECK_ONLY -> "fsck.exfat -n $qDev"
                        FsRepairMode.AUTO_REPAIR -> "fsck.exfat -p $qDev"
                        FsRepairMode.DEEP_REPAIR -> "fsck.exfat -y $qDev"
                    }
                    "vfat", "fat", "fat32", "fat16", "msdos" -> when (mode) {
                        FsRepairMode.CHECK_ONLY -> "fsck_msdos -n $qDev"
                        FsRepairMode.AUTO_REPAIR -> "fsck_msdos -p $qDev"
                        FsRepairMode.DEEP_REPAIR -> "fsck_msdos -y $qDev"
                    }
                    "ntfs", "ntfs3" -> when (mode) {
                        FsRepairMode.CHECK_ONLY -> "fsck.ntfs -n $qDev"
                        FsRepairMode.AUTO_REPAIR, FsRepairMode.DEEP_REPAIR ->
                            "(fsck.ntfs -d $qDev || ntfsfix $qDev)"
                    }
                    "erofs" -> "fsck.erofs $qDev"
                    else -> throw IllegalArgumentException("Unsupported filesystem for check/repair: $resolvedFs")
                }

                val res = runRoot("$cmd 2>&1", timeoutSec = 300L)
                FsRepairResult(
                    exitCode = res.exitCode,
                    fsType = resolvedFs,
                    target = cleanTarget,
                    mode = mode,
                    output = res.combinedOutput.ifBlank { "(exit code ${res.exitCode})" },
                )
            } finally {
                loopDev?.let { dev ->
                    runRoot("losetup -d ${shellQuote(dev)} 2>/dev/null || true", timeoutSec = 10L)
                }
            }
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun resolveDiskBlockDev(sysPath: String, diskId: String): String? {
        if (sysPath.isNotBlank()) {
            val idx = sysPath.lastIndexOf("/block/")
            if (idx >= 0) {
                val tail = sysPath.substring(idx + 7).substringBefore('/')
                if (tail.isNotBlank()) return "/dev/block/$tail"
            }
            val last = sysPath.trimEnd('/').substringAfterLast('/')
            if (last.startsWith("sd") || last.startsWith("mmcblk")) {
                return "/dev/block/$last"
            }
        }
        if (diskId.startsWith("disk:")) {
            val majMin = diskId.removePrefix("disk:").replace(',', ':')
            val link = runCatching { File("/sys/dev/block/$majMin").canonicalFile.name }.getOrNull()
            if (!link.isNullOrBlank() && (link.startsWith("sd") || link.startsWith("mmcblk"))) {
                return "/dev/block/$link"
            }
        }
        return null
    }

    private fun volumeStateLabel(state: Int): String = when (state) {
        VOL_STATE_UNMOUNTED -> "Unmounted"
        VOL_STATE_CHECKING -> "Checking"
        VOL_STATE_MOUNTED -> "Mounted"
        VOL_STATE_MOUNTED_READ_ONLY -> "Mounted (RO)"
        VOL_STATE_FORMATTING -> "Formatting"
        VOL_STATE_EJECTING -> "Ejecting"
        VOL_STATE_UNMOUNTABLE -> "Unmountable"
        VOL_STATE_REMOVED -> "Removed"
        VOL_STATE_BAD_REMOVAL -> "Bad removal"
        else -> "State($state)"
    }

    private fun isProtectedSystemMount(mnt: String): Boolean {
        if (mnt.isBlank()) return false
        val protectedExact = setOf(
            "/", "/system", "/vendor", "/product", "/system_ext", "/odm",
            "/data", "/metadata", "/cache", "/persist", "/mnt/vendor/persist",
            "/dev", "/proc", "/sys", "/apex",
        )
        if (mnt in protectedExact) return true
        return mnt.startsWith("/system/") || mnt.startsWith("/vendor/") ||
            mnt.startsWith("/apex/") || mnt == "/data/user/0"
    }

    private fun formatUnixMode(mode: Int, isDir: Boolean, isSymlink: Boolean): String {
        val sb = StringBuilder(10)
        val fileType = mode and 0xF000
        sb.append(
            when {
                isSymlink || fileType == 0xA000 -> 'l'
                isDir || fileType == 0x4000 -> 'd'
                fileType == 0x6000 -> 'b'
                fileType == 0x2000 -> 'c'
                fileType == 0x1000 -> 'p'
                fileType == 0xC000 -> 's'
                else -> '-'
            },
        )
        sb.append(if ((mode and 0x100) != 0) 'r' else '-')
        sb.append(if ((mode and 0x080) != 0) 'w' else '-')
        sb.append(
            when {
                (mode and 0x800) != 0 && (mode and 0x040) != 0 -> 's'
                (mode and 0x800) != 0 -> 'S'
                (mode and 0x040) != 0 -> 'x'
                else -> '-'
            },
        )
        sb.append(if ((mode and 0x020) != 0) 'r' else '-')
        sb.append(if ((mode and 0x010) != 0) 'w' else '-')
        sb.append(
            when {
                (mode and 0x400) != 0 && (mode and 0x008) != 0 -> 's'
                (mode and 0x400) != 0 -> 'S'
                (mode and 0x008) != 0 -> 'x'
                else -> '-'
            },
        )
        sb.append(if ((mode and 0x004) != 0) 'r' else '-')
        sb.append(if ((mode and 0x002) != 0) 'w' else '-')
        sb.append(
            when {
                (mode and 0x200) != 0 && (mode and 0x001) != 0 -> 't'
                (mode and 0x200) != 0 -> 'T'
                (mode and 0x001) != 0 -> 'x'
                else -> '-'
            },
        )
        return sb.toString()
    }

    private fun sortItems(
        items: List<FileItem>,
        sortField: SortField,
        sortOrder: SortOrder,
        foldersFirst: Boolean,
    ): List<FileItem> {
        val base = when (sortField) {
            SortField.NAME -> compareBy<FileItem> { it.name.lowercase(Locale.ROOT) }
            SortField.DATE -> compareBy<FileItem> { it.lastModifiedMillis }
            SortField.SIZE -> compareBy<FileItem> { it.sizeBytes }
            SortField.TYPE -> compareBy<FileItem> { it.extension }.thenBy { it.name.lowercase(Locale.ROOT) }
        }
        val ordered = if (sortOrder == SortOrder.DESC) base.reversed() else base
        val finalComp = if (foldersFirst) {
            compareByDescending<FileItem> { it.isDirectory }.then(ordered)
        } else {
            ordered
        }
        return items.sortedWith(finalComp)
    }

    companion object {
        private const val VOL_TYPE_PUBLIC = 0
        private const val VOL_STATE_UNMOUNTED = 0
        private const val VOL_STATE_CHECKING = 1
        private const val VOL_STATE_MOUNTED = 2
        private const val VOL_STATE_MOUNTED_READ_ONLY = 3
        private const val VOL_STATE_FORMATTING = 4
        private const val VOL_STATE_EJECTING = 5
        private const val VOL_STATE_UNMOUNTABLE = 6
        private const val VOL_STATE_REMOVED = 7
        private const val VOL_STATE_BAD_REMOVAL = 8
        private const val MM_PACKAGE = "org.avium.mountmanager"
        private const val MM_SERVICE_CLASS = "org.avium.mountmanager.MountManagerService"
        private const val FILE_PROVIDER_AUTHORITY = "org.avium.files.fileprovider"
        private const val BLOCKD_BIN_PATH = "/system_ext/bin/avium_blockd"
        const val MOUNT_BASE_DIR = "/mnt/avium_files"

        private val SU_CANDIDATE_PATHS = listOf(
            "/data/adb/ksu/bin/su",
            "/data/adb/ap/bin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/debug_ramdisk/su",
            "/vendor/bin/su",
            "/odm/bin/su",
        )

        fun defaultDumpDirectory(): File {
            val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return File(downloads, "AviumDumps")
        }

        fun sanitizeMountName(raw: String): String {
            val cleaned = raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9._-]"), "_")
            return cleaned.trim('_', '.').take(32).ifBlank { "image" }
        }

        fun shellQuote(arg: String): String {
            return "'" + arg.replace("'", "'\"'\"'") + "'"
        }
    }
}
