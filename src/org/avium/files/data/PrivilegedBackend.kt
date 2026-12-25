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
import kotlinx.coroutines.ensureActive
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
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
    val mountPoint: String = "",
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
    val blockDevPath: String = "",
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
    val isPublicApiFallback: Boolean = false,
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

class SparseSuperImageException(val imagePath: String) :
    IllegalStateException("Sparse image is a dynamic super.img partition container")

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

    private val rootDsuLoopMap = ConcurrentHashMap<String, String>()
    private val rootDsuBackingMap = ConcurrentHashMap<String, String>()
    private val rootDsuTempRawMap = ConcurrentHashMap<String, String>()
    private val rootDsuMountMap = ConcurrentHashMap<String, String>()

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
        if (caps.hasRoot) {
            runCatching { rediscoverActiveMounts() }
        }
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
                                    canWrite = caps.hasRoot,
                                    uid = e.uid,
                                    gid = e.gid,
                                    symlinkTarget = e.symlinkTarget,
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
                    find $qTarget -maxdepth 1 -mindepth 1 -type l -exec sh -c 'for p; do [ -d "${'$'}p" ] && printf "D|%s\n" "${'$'}p"; t=$(readlink "${'$'}p" 2>/dev/null || true); printf "L|%s|%s\n" "${'$'}p" "${'$'}t"; done' _ {} + 2>/dev/null
                    find $qTarget -maxdepth 1 -mindepth 1 -exec stat -c 'E|%F|%s|%Y|%A|%u|%g|%n' {} + 2>/dev/null
                    true
                """.trimIndent()
                val res = runRoot(script, timeoutSec = 20L)
                if (res.stdout.contains("__ERR_NOT_DIR__")) {
                    throw IllegalArgumentException("Not a directory: $cleanPath")
                }
                val dirSymlinkNames = HashSet<String>()
                val symlinkTargets = HashMap<String, String>()
                val items = ArrayList<FileItem>()
                val mimeMap = MimeTypeMap.getSingleton()
                for (line in res.stdout.lineSequence()) {
                    if (line.isBlank()) continue
                    if (line.startsWith("D|")) {
                        val symName = line.substring(2).trimEnd('/').substringAfterLast('/')
                        if (symName.isNotEmpty()) dirSymlinkNames.add(symName)
                        continue
                    }
                    if (line.startsWith("L|")) {
                        val lParts = line.split('|', limit = 3)
                        if (lParts.size >= 3) {
                            val symName = lParts[1].trimEnd('/').substringAfterLast('/')
                            if (symName.isNotEmpty()) symlinkTargets[symName] = lParts[2]
                        }
                        continue
                    }
                    if (!line.startsWith("E|")) continue
                    val parts = line.split('|', limit = 8)
                    if (parts.size < 8) continue
                    val typeStr = parts[1]
                    val size = parts[2].toLongOrNull() ?: 0L
                    val mtimeSec = parts[3].toLongOrNull() ?: 0L
                    val perms = parts[4]
                    val uidVal = parts[5].toIntOrNull() ?: -1
                    val gidVal = parts[6].toIntOrNull() ?: -1
                    val rawPath = parts[7].trimEnd('/')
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
                            canWrite = caps.hasRoot,
                            uid = uidVal,
                            gid = gidVal,
                            symlinkTarget = if (isLink) symlinkTargets[name].orEmpty() else "",
                        ),
                    )
                }
                return@runCatching sortItems(items, sortField, sortOrder, foldersFirst)
            }

            // Fallback: IMountManager.listDirectory (MountNS or BlockD/DSU mounts)
            val svc = ensureMountManager()
            if (svc != null && caps.mountManagerAvailable) {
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

    private fun isDaemonUnsupportedOpcode(err: Throwable?): Boolean =
        err is RootDaemonException && (err.errnoVal == 38 || err.errnoVal == 95)

    private fun sha256HexPrefix(input: String, hexChars: Int = 16): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(hexChars)
        for (b in digest) {
            if (sb.length >= hexChars) break
            val v = b.toInt() and 0xFF
            sb.append("0123456789abcdef"[v ushr 4])
            if (sb.length < hexChars) {
                sb.append("0123456789abcdef"[v and 0x0F])
            }
        }
        return sb.toString()
    }

    private fun sanitizePreviewFileName(rawName: String): String {
        val trimmed = rawName.trim().ifBlank { "file" }
        val dot = trimmed.lastIndexOf('.')
        val ext = if (dot > 0 && dot < trimmed.length - 1) {
            trimmed.substring(dot + 1).replace(Regex("[^a-zA-Z0-9]"), "").take(12)
        } else {
            ""
        }
        val stemRaw = if (ext.isNotEmpty()) trimmed.substring(0, dot) else trimmed
        val stem = stemRaw.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_', '.').take(48).ifBlank { "file" }
        return if (ext.isNotEmpty()) "$stem.$ext" else stem
    }

    suspend fun writeRootTextFile(path: String, content: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val caps = _capabilities.value
                if (!caps.hasRoot) {
                    throw SecurityException("Root access required to write $path")
                }
                val data = content.toByteArray(Charsets.UTF_8)
                if (data.size <= 15 * 1024 * 1024 && ensureRootDaemon()) {
                    val rpc = rootDaemonClient.writeFile(
                        path = path,
                        data = data,
                        chmodMode = 0,
                        chownUid = -1,
                        chownGid = -1,
                    )
                    if (rpc.isSuccess) return@runCatching
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
                }
                val tmpDir = File(context.cacheDir, "root_write_tmp").apply { mkdirs() }
                val tmpFile = File(tmpDir, "w_${UUID.randomUUID().toString().take(12)}.tmp")
                try {
                    tmpFile.writeBytes(data)
                    val res = runRoot(
                        "cat ${shellQuote(tmpFile.absolutePath)} > ${shellQuote(path)}",
                        timeoutSec = 30L,
                    )
                    if (!res.isSuccess) {
                        throw IllegalStateException(res.combinedOutput.ifBlank { "Failed to write $path" })
                    }
                } finally {
                    runCatching { tmpFile.delete() }
                }
            }
        }

    suspend fun stageRootFileForRead(path: String): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val caps = _capabilities.value
                val direct = File(path)
                val directlyReadable = direct.exists() && direct.isFile && direct.canRead()

                var mtimeSec = 0L
                var fileSize = -1L
                if (caps.hasRoot && ensureRootDaemon()) {
                    val st = rootDaemonClient.stat(path).getOrNull()
                    if (st != null) {
                        if (!st.exists || st.isDir) {
                            throw IllegalArgumentException("Not a readable file: $path")
                        }
                        mtimeSec = st.mtimeSec
                        fileSize = st.size
                    }
                }
                if (fileSize < 0L) {
                    if (directlyReadable) {
                        mtimeSec = direct.lastModified() / 1000L
                        fileSize = direct.length()
                    } else if (caps.hasRoot) {
                        val stRes = runRoot(
                            "if [ ! -e ${shellQuote(path)} ] || [ -d ${shellQuote(path)} ]; then echo 'NOFILE'; exit 2; fi; " +
                                "stat -L -c '%Y %s' ${shellQuote(path)} 2>/dev/null || echo '0 0'",
                            timeoutSec = 10L,
                        )
                        if (stRes.stdout.contains("NOFILE") || !stRes.isSuccess) {
                            throw IllegalArgumentException("Not a readable file: $path")
                        }
                        val parts = stRes.stdout.trim().split(Regex("\\s+"))
                        mtimeSec = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                        fileSize = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                    } else {
                        throw SecurityException("Root access required to read $path")
                    }
                }

                val previewDir = File(context.cacheDir, "root_preview").apply { mkdirs() }
                val hashPrefix = sha256HexPrefix("$path|$mtimeSec|$fileSize", 16)
                val safeName = sanitizePreviewFileName(File(path).name)
                val staged = File(previewDir, "${hashPrefix}_$safeName")

                if (staged.exists() && staged.isFile && staged.canRead() &&
                    (fileSize <= 0L || staged.length() == fileSize)
                ) {
                    runCatching { staged.setLastModified(System.currentTimeMillis()) }
                    return@runCatching staged
                }

                val myUid = Process.myUid()
                if (caps.hasRoot && ensureRootDaemon()) {
                    val rpc = rootDaemonClient.copyFile(
                        srcPath = path,
                        dstPath = staged.absolutePath,
                        srcOffset = 0L,
                        length = -1L,
                        chmodMode = 0x1A4,
                        chownUid = myUid,
                        chownGid = myUid,
                    )
                    if (rpc.isSuccess && staged.exists() && staged.canRead()) {
                        return@runCatching staged
                    }
                    val err = rpc.exceptionOrNull()
                    runCatching { staged.delete() }
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
                }

                if (caps.hasRoot) {
                    val qSrc = shellQuote(path)
                    val qDst = shellQuote(staged.absolutePath)
                    val res = runRoot(
                        "cp -fL $qSrc $qDst && chown $myUid:$myUid $qDst && chmod 0644 $qDst",
                        timeoutSec = 120L,
                    )
                    if (!res.isSuccess || !staged.exists()) {
                        runCatching { staged.delete() }
                        throw IllegalStateException(res.combinedOutput.ifBlank { "Failed to stage $path" })
                    }
                    return@runCatching staged
                }

                if (directlyReadable) {
                    direct.copyTo(staged, overwrite = true)
                    return@runCatching staged
                }
                throw SecurityException("Root access required to stage $path")
            }
        }

    suspend fun createRootFolder(path: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required")
                }
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.fileOp(RootDaemonClient.FILE_OP_MKDIR_P, path)
                    if (rpc.isSuccess) return@runCatching
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
                }
                val res = runRoot("mkdir -p -- ${shellQuote(path)}", timeoutSec = 15L)
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "mkdir failed for $path" })
                }
            }
        }

    suspend fun createRootFile(path: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required")
                }
                if (ensureRootDaemon()) {
                    val existing = rootDaemonClient.stat(path).getOrNull()
                    if (existing?.exists == true) {
                        throw IllegalStateException("File already exists: $path")
                    }
                    val rpc = rootDaemonClient.writeFile(
                        path = path,
                        data = ByteArray(0),
                        chmodMode = 0x1A4,
                        chownUid = -1,
                        chownGid = -1,
                    )
                    if (rpc.isSuccess) return@runCatching
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
                }
                val qPath = shellQuote(path)
                val res = runRoot(
                    "if [ -e $qPath ]; then echo 'File already exists' >&2; exit 1; fi; touch -- $qPath",
                    timeoutSec = 15L,
                )
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "Failed to create file $path" })
                }
            }
        }

    suspend fun renameRootPath(srcPath: String, dstPath: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required")
                }
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.fileOp(RootDaemonClient.FILE_OP_RENAME, srcPath, dstPath)
                    if (rpc.isSuccess) return@runCatching
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    // Fall back to `mv` on EXDEV (18) or unsupported opcode
                    if (err is RootDaemonException && err.errnoVal != 18 && !isDaemonUnsupportedOpcode(err)) {
                        throw err
                    }
                }
                val res = runRoot(
                    "mv -f -- ${shellQuote(srcPath)} ${shellQuote(dstPath)}",
                    timeoutSec = 60L,
                )
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "Rename failed" })
                }
            }
        }

    suspend fun deleteRootPath(path: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required")
                }
                val clean = path.trimEnd('/')
                if (clean.isEmpty()) {
                    throw SecurityException("Refusing to delete root directory '/'")
                }
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.fileOp(
                        subOp = RootDaemonClient.FILE_OP_DELETE_RECURSIVE,
                        path1 = path,
                        timeoutMs = 120_000L,
                    )
                    if (rpc.isSuccess) return@runCatching
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
                }
                val res = runRoot("rm -rf -- ${shellQuote(path)}", timeoutSec = 120L)
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "Delete failed for $path" })
                }
            }
        }

    suspend fun copyOrMoveRootPath(
        srcPath: String,
        dstPath: String,
        isMove: Boolean,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) {
                throw SecurityException("Root access required")
            }
            if (srcPath == dstPath) return@runCatching

            val useDaemon = ensureRootDaemon()
            if (isMove && useDaemon) {
                val renameRes = rootDaemonClient.fileOp(RootDaemonClient.FILE_OP_RENAME, srcPath, dstPath)
                if (renameRes.isSuccess) {
                    onProgress?.invoke(1L, 1L)
                    return@runCatching
                }
                val err = renameRes.exceptionOrNull()
                if (err is CancellationException) throw err
            }

            val st = if (useDaemon) rootDaemonClient.stat(srcPath).getOrNull() else null
            val isDirOrLink = if (st != null) {
                if (!st.exists) throw IllegalArgumentException("Source not found: $srcPath")
                st.isDir || st.isSymlink
            } else {
                val probe = runRoot(
                    "if [ -L ${shellQuote(srcPath)} ] || [ -d ${shellQuote(srcPath)} ]; then echo DIRLINK; elif [ -e ${shellQuote(srcPath)} ]; then echo FILE; else echo MISSING; fi",
                    timeoutSec = 10L,
                ).stdout.trim()
                if (probe == "MISSING") throw IllegalArgumentException("Source not found: $srcPath")
                probe == "DIRLINK"
            }

            if (!isDirOrLink && useDaemon) {
                val copyRes = rootDaemonClient.copyFile(
                    srcPath = srcPath,
                    dstPath = dstPath,
                    srcOffset = 0L,
                    length = -1L,
                    chmodMode = (st?.mode ?: 0) and 0x0FFF,
                    chownUid = st?.uid ?: -1,
                    chownGid = st?.gid ?: -1,
                    onProgress = onProgress,
                )
                if (copyRes.isSuccess) {
                    if (isMove) {
                        deleteRootPath(srcPath).getOrThrow()
                    }
                    return@runCatching
                }
                val err = copyRes.exceptionOrNull()
                if (err is CancellationException) throw err
                if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
            }

            val qSrc = shellQuote(srcPath)
            val qDst = shellQuote(dstPath)
            val cpRes = runRoot(
                "cp -a -- $qSrc $qDst 2>&1 || cp -r -- $qSrc $qDst 2>&1",
                timeoutSec = 600L,
            )
            if (!cpRes.isSuccess) {
                throw IllegalStateException(cpRes.combinedOutput.ifBlank { "Copy failed" })
            }
            if (isMove) {
                deleteRootPath(srcPath).getOrThrow()
            }
            onProgress?.invoke(1L, 1L)
        }
    }

    suspend fun chmodRootPath(
        path: String,
        modeInt: Int,
        recursive: Boolean = false,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) {
                throw SecurityException("Root access required")
            }
            val cleanMode = modeInt and 0x0FFF
            if (ensureRootDaemon()) {
                val rpc = if (recursive) {
                    rootDaemonClient.chmodRecursive(path, cleanMode)
                } else {
                    rootDaemonClient.fileOp(RootDaemonClient.FILE_OP_CHMOD, path, "", cleanMode)
                }
                if (rpc.isSuccess) return@runCatching
                val err = rpc.exceptionOrNull()
                if (err is CancellationException) throw err
                if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
            }
            val octal = String.format(Locale.ROOT, "%04o", cleanMode)
            val recFlag = if (recursive) "-R " else ""
            val res = runRoot(
                "chmod $recFlag$octal -- ${shellQuote(path)}",
                timeoutSec = if (recursive) 120L else 15L,
            )
            if (!res.isSuccess) {
                throw IllegalStateException(res.combinedOutput.ifBlank { "chmod failed" })
            }
        }
    }

    suspend fun chownRootPath(
        path: String,
        uid: Int,
        gid: Int,
        recursive: Boolean = false,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) {
                throw SecurityException("Root access required")
            }
            if (uid < 0 && gid < 0) return@runCatching
            if (ensureRootDaemon()) {
                val rpc = rootDaemonClient.chown(path, uid, gid, recursive)
                if (rpc.isSuccess) return@runCatching
                val err = rpc.exceptionOrNull()
                if (err is CancellationException) throw err
                if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
            }
            val spec = when {
                uid >= 0 && gid >= 0 -> "$uid:$gid"
                uid >= 0 -> "$uid"
                else -> ":$gid"
            }
            val recFlag = if (recursive) "-R " else ""
            val res = runRoot(
                "chown $recFlag$spec -- ${shellQuote(path)}",
                timeoutSec = if (recursive) 120L else 15L,
            )
            if (!res.isSuccess) {
                throw IllegalStateException(res.combinedOutput.ifBlank { "chown failed" })
            }
        }
    }

    suspend fun setRootSelinuxContext(path: String, selinuxCtx: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required")
                }
                val cleanCtx = selinuxCtx.trim()
                require(cleanCtx.isNotEmpty()) { "SELinux context cannot be empty" }
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.setSelinuxContext(path, cleanCtx)
                    if (rpc.isSuccess) return@runCatching
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
                }
                val res = runRoot(
                    "chcon ${shellQuote(cleanCtx)} -- ${shellQuote(path)}",
                    timeoutSec = 15L,
                )
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "chcon failed" })
                }
            }
        }

    suspend fun getRootSelinuxContext(path: String): String = withContext(Dispatchers.IO) {
        if (!_capabilities.value.hasRoot) return@withContext ""
        val qPath = shellQuote(path)
        val res = runRoot(
            "out=$(ls -Zd -- $qPath 2>/dev/null || true); " +
                "if [ -n \"${'$'}out\" ]; then printf 'LS|%s\\n' \"${'$'}out\"; " +
                "else gf=$(getfattr -n security.selinux --only-values $qPath 2>/dev/null | tr -d '\\0' || true); " +
                "printf 'GF|%s\\n' \"${'$'}gf\"; fi",
            timeoutSec = 10L,
        )
        for (line in res.stdout.lineSequence()) {
            if (line.startsWith("LS|")) {
                val ctx = line.removePrefix("LS|").trim().split(Regex("\\s+")).firstOrNull().orEmpty()
                if (ctx.isNotEmpty() && ctx != "?") return@withContext ctx
            } else if (line.startsWith("GF|")) {
                val ctx = line.removePrefix("GF|").trim()
                if (ctx.isNotEmpty()) return@withContext ctx
            }
        }
        ""
    }

    suspend fun createRootSymlink(target: String, linkPath: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required")
                }
                require(target.isNotBlank() && linkPath.isNotBlank()) { "Target and link path are required" }
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.createSymlink(target, linkPath)
                    if (rpc.isSuccess) return@runCatching
                    val err = rpc.exceptionOrNull()
                    if (err is CancellationException) throw err
                    if (err is RootDaemonException && !isDaemonUnsupportedOpcode(err)) throw err
                }
                val res = runRoot(
                    "ln -s -- ${shellQuote(target)} ${shellQuote(linkPath)}",
                    timeoutSec = 15L,
                )
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "ln -s failed" })
                }
            }
        }

    suspend fun searchRootDirectory(
        basePath: String,
        query: String,
        maxResults: Int = 200,
    ): Result<List<FileItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (!caps.hasRoot) {
                throw SecurityException("Root access required to search $basePath")
            }
            val cleanQuery = query.trim()
            if (cleanQuery.isEmpty()) return@runCatching emptyList()
            val cleanBase = if (basePath == "/") "/" else basePath.trimEnd('/')
            val escapedQuery = buildString(cleanQuery.length + 8) {
                for (ch in cleanQuery) {
                    if (ch == '*' || ch == '?' || ch == '[' || ch == ']' || ch == '\\') {
                        append('\\')
                    }
                    append(ch)
                }
            }
            val limit = maxResults.coerceIn(1, 2000)
            val qBase = shellQuote(cleanBase)
            val qPattern = shellQuote("*$escapedQuery*")
            val script = """
                find $qBase -maxdepth 6 -iname $qPattern 2>/dev/null | head -n $limit | while IFS= read -r p; do
                  [ -n "${'$'}p" ] || continue
                  [ "${'$'}p" = $qBase ] && continue
                  st=$(stat -c '%F|%s|%Y|%A|%u|%g' "${'$'}p" 2>/dev/null || continue)
                  isdir="0"
                  sym=""
                  if [ -L "${'$'}p" ]; then
                    [ -d "${'$'}p" ] && isdir="1"
                    sym=$(readlink "${'$'}p" 2>/dev/null || true)
                  elif [ -d "${'$'}p" ]; then
                    isdir="1"
                  fi
                  printf 'R|%s|%s|%s\n' "${'$'}isdir" "${'$'}st" "${'$'}p"
                  if [ -n "${'$'}sym" ]; then
                    printf 'S|%s\n' "${'$'}sym"
                  fi
                done
                true
            """.trimIndent()
            val res = runRoot(script, timeoutSec = 30L)
            val items = ArrayList<FileItem>()
            val mimeMap = MimeTypeMap.getSingleton()
            for (line in res.stdout.lineSequence()) {
                if (line.startsWith("S|") && items.isNotEmpty()) {
                    val lastIdx = items.lastIndex
                    items[lastIdx] = items[lastIdx].copy(symlinkTarget = line.substring(2))
                    continue
                }
                if (!line.startsWith("R|")) continue
                val parts = line.split('|', limit = 9)
                if (parts.size < 9) continue
                val isDirFlag = parts[1] == "1"
                val typeStr = parts[2]
                val size = parts[3].toLongOrNull() ?: 0L
                val mtimeSec = parts[4].toLongOrNull() ?: 0L
                val perms = parts[5]
                val uidVal = parts[6].toIntOrNull() ?: -1
                val gidVal = parts[7].toIntOrNull() ?: -1
                val fullPath = parts[8].trimEnd('/').ifEmpty { "/" }
                val name = fullPath.substringAfterLast('/')
                if (name.isEmpty()) continue
                val isLink = typeStr.contains("link", ignoreCase = true) || perms.startsWith("l")
                val isDir = isDirFlag || typeStr.equals("directory", ignoreCase = true) || perms.startsWith("d")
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
                        isHidden = name.startsWith("."),
                        isSymlink = isLink,
                        childCount = -1,
                        permissions = perms,
                        canRead = true,
                        canWrite = caps.hasRoot,
                        uid = uidVal,
                        gid = gidVal,
                    ),
                )
            }
            items
        }
    }

    suspend fun computeRootDirectorySize(path: String): Pair<Long, Int> = withContext(Dispatchers.IO) {
        if (!_capabilities.value.hasRoot) return@withContext (0L to 0)
        val qPath = shellQuote(path)
        val script = """
            sz=$(du -sb -- $qPath 2>/dev/null | awk 'NR==1{print ${'$'}1}')
            if [ -z "${'$'}sz" ]; then
              sz_kb=$(du -sk -- $qPath 2>/dev/null | awk 'NR==1{print ${'$'}1}')
              sz=$(( ${'$'}{sz_kb:-0} * 1024 ))
            fi
            cnt=$(find $qPath -mindepth 1 2>/dev/null | wc -l | tr -d ' \t\r\n')
            printf '%s|%s\n' "${'$'}{sz:-0}" "${'$'}{cnt:-0}"
        """.trimIndent()
        val res = runRoot(script, timeoutSec = 30L)
        val line = res.stdout.trim().lineSequence().lastOrNull().orEmpty()
        val parts = line.split('|')
        val bytes = parts.getOrNull(0)?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val count = parts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        bytes to count
    }

    suspend fun listKernelMounts(): Result<List<KernelMountEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (caps.hasRoot && ensureRootDaemon()) {
                val rpc = rootDaemonClient.listMounts()
                val daemonList = rpc.getOrNull()
                if (daemonList != null) {
                    return@runCatching daemonList
                }
                val err = rpc.exceptionOrNull()
                if (err is CancellationException) throw err
            }

            val text = if (caps.hasRoot) {
                runRoot("cat /proc/mounts 2>/dev/null || true", timeoutSec = 5L).stdout
            } else {
                runCatching { File("/proc/mounts").readText() }.getOrDefault("")
            }
            val loopBackingByDev = HashMap<String, String>()
            if (caps.hasRoot) {
                val byBacking = scanAttachedLoopBackingsRoot()
                for ((backing, dev) in byBacking) {
                    for (variant in normalizeLoopDevVariants(dev)) {
                        loopBackingByDev.putIfAbsent(variant, backing)
                    }
                }
            }
            val entries = ArrayList<KernelMountEntry>(64)
            for (line in text.lineSequence()) {
                val cols = line.split(' ')
                if (cols.size < 4) continue
                val src = cols[0].replace("\\040", " ")
                val mnt = cols[1].replace("\\040", " ")
                val fs = cols[2]
                val opts = cols[3]
                val ro = opts.split(',').any { it == "ro" }
                val backing = loopBackingByDev[src].orEmpty()
                if (src.isNotBlank() && mnt.isNotBlank()) {
                    entries.add(
                        KernelMountEntry(
                            source = src,
                            mountPoint = mnt,
                            fsType = fs,
                            options = opts,
                            readOnly = ro,
                            loopBackingFile = backing,
                        ),
                    )
                }
            }
            entries
        }
    }

    suspend fun remountPath(mountPoint: String, readOnly: Boolean): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (!_capabilities.value.hasRoot) {
                    throw SecurityException("Root access required to remount $mountPoint")
                }
                val cleanMnt = mountPoint.trim()
                require(cleanMnt.isNotEmpty()) { "Mount point cannot be empty" }
                val mode = if (readOnly) "ro" else "rw"
                val qMnt = shellQuote(cleanMnt)
                val res = runRoot(
                    "mount -o remount,$mode $qMnt 2>&1 || mount -o remount,$mode -- $qMnt 2>&1",
                    timeoutSec = 15L,
                )
                if (!res.isSuccess) {
                    throw IllegalStateException(res.combinedOutput.ifBlank { "Remount ($mode) failed for $cleanMnt" })
                }
                _activeMounts.value = _activeMounts.value.map { entry ->
                    if (entry.mountPoint == cleanMnt) entry.copy(readOnly = readOnly) else entry
                }
            }
        }

    suspend fun rediscoverActiveMounts() = withContext(Dispatchers.IO) {
        if (!_capabilities.value.hasRoot) return@withContext
        val mounts = listKernelMounts().getOrNull() ?: return@withContext
        val prefix = "$MOUNT_BASE_DIR/"
        val liveByPoint = LinkedHashMap<String, KernelMountEntry>()
        for (m in mounts) {
            if (m.mountPoint.startsWith(prefix)) {
                liveByPoint[m.mountPoint] = m
            }
        }
        val existing = _activeMounts.value
        val existingPoints = existing.mapTo(HashSet()) { it.mountPoint }
        val discovered = ArrayList<ActiveImageMount>()
        val cacheRoot = context.cacheDir.absolutePath

        for ((mntPoint, m) in liveByPoint) {
            if (mntPoint in existingPoints) continue
            val dirName = mntPoint.removePrefix(prefix).substringBefore('/')
            val isLoop = m.source.startsWith("/dev/block/loop") || m.source.startsWith("/dev/loop")
            val dmName = if (m.source.startsWith("/dev/block/mapper/")) {
                m.source.substringAfterLast('/')
            } else {
                null
            }
            val backing = m.loopBackingFile
            val sourcePath = backing.ifBlank { m.source }
            val displayName = if (backing.isNotBlank()) {
                File(backing).name.ifBlank { dirName }
            } else {
                dirName
            }
            val tempFile = backing.takeIf { it.isNotBlank() && it.startsWith(cacheRoot) }
            val backend = when {
                dirName.startsWith("dsu_") -> "Root-DSU"
                dmName != null -> "Root-DM"
                else -> "Root"
            }
            discovered.add(
                ActiveImageMount(
                    id = "redisc_${sanitizeMountName(dirName)}",
                    sourcePath = sourcePath,
                    displayName = displayName,
                    mountPoint = mntPoint,
                    loopDev = if (isLoop) m.source else "",
                    dmName = dmName,
                    fsType = m.fsType.ifBlank { "auto" },
                    readOnly = m.readOnly,
                    backend = backend,
                    tempExtractedFile = tempFile,
                ),
            )
        }
        if (discovered.isNotEmpty()) {
            _activeMounts.value = existing + discovered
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
                                mountPoint = p.mountPoint.ifBlank { existing?.mountPoint.orEmpty() },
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
                val procMountMap = HashMap<String, ProcMountEntry>()
                for (m in readProcMountEntries()) {
                    procMountMap.putIfAbsent(m.device, m)
                }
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
                    val pm = procMountMap[realPath] ?: procMountMap[devPath]
                    resultMap[key] = DevicePartitionInfo(
                        name = name,
                        devPath = devPath,
                        realPath = realPath,
                        sizeBytes = if (size > 0L) size else existing?.sizeBytes ?: 0L,
                        isMapper = isMapper,
                        fsType = pm?.fsType?.takeIf { it.isNotBlank() } ?: existing?.fsType.orEmpty(),
                        mountPoint = pm?.mountPoint?.takeIf { it.isNotBlank() } ?: existing?.mountPoint.orEmpty(),
                    )
                }
                }
            } else if (resultMap.isNotEmpty()) {
                // Best-effort /proc/mounts enrichment for MountManager-only mode
                val procMounts = runCatching { File("/proc/mounts").readLines() }.getOrDefault(emptyList())
                val mountByDev = HashMap<String, Pair<String, String>>()
                for (line in procMounts) {
                    val cols = line.split(' ')
                    if (cols.size >= 3) {
                        mountByDev.putIfAbsent(cols[0], cols[1].replace("\\040", " ") to cols[2])
                    }
                }
                if (mountByDev.isNotEmpty()) {
                    for ((k, info) in resultMap.entries.toList()) {
                        if (info.mountPoint.isNotBlank()) continue
                        val hit = mountByDev[info.realPath] ?: mountByDev[info.devPath]
                        if (hit != null) {
                            resultMap[k] = info.copy(
                                mountPoint = hit.first,
                                fsType = info.fsType.ifBlank { hit.second },
                            )
                        }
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
        onProgress: ((bytesDone: Long, totalBytes: Long, speedBps: Long) -> Unit)? = null,
    ): Result<ActiveImageMount> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(filePath)
            val caps = _capabilities.value
            val directlyReadable = file.exists() && file.isFile && file.canRead()
            if (!file.exists() || !file.isFile) {
                val rootExists = if (caps.hasRoot) {
                    if (ensureRootDaemon()) {
                        rootDaemonClient.stat(filePath).getOrNull()?.let { it.exists && !it.isDir } == true
                    } else {
                        runRoot("test -f ${shellQuote(filePath)}", timeoutSec = 5L).isSuccess
                    }
                } else {
                    false
                }
                if (!rootExists) {
                    throw IllegalArgumentException("Image file not found: $filePath")
                }
            }
            val displayName = displayNameOverride ?: file.name
            val lowerName = file.name.lowercase(Locale.ROOT)

            var mountFilePath = filePath
            var effectiveFsTypeHint = fsTypeHint
            var effectiveTempFile = tempExtractedFile
            var createdUnsparseTempFile: File? = null

            // Transparent Android Sparse Image (.simg / sparse .img) support
            if (isAndroidSparseImage(filePath, directlyReadable)) {
                // Fast logical-offset check: redirect sparse super.img containers to SuperImageViewerDialog
                if (isSparseLpSuper(filePath, directlyReadable)) {
                    throw SparseSuperImageException(filePath)
                }

                if (!caps.hasRoot && !(caps.mountManagerAvailable && caps.blockdAvailable)) {
                    throw IllegalStateException("MountManager/BlockD or Root access is required to mount images")
                }

                val rawDir = File(context.cacheDir, "mounted_raw").apply { mkdirs() }
                val rawTempFile = File(
                    rawDir,
                    "${sanitizeMountName(displayName)}_${UUID.randomUUID().toString().take(8)}.raw",
                )
                createdUnsparseTempFile = rawTempFile

                val startNs = System.nanoTime()
                var lastEmitNs = 0L
                var lastBytes = 0L
                var smoothedBps = 0L
                fun reportProgress(done: Long, total: Long, force: Boolean = false) {
                    if (onProgress == null) return
                    val now = System.nanoTime()
                    if (!force && lastEmitNs != 0L && (now - lastEmitNs) < 150_000_000L && done < total) {
                        return
                    }
                    val dtNs = if (lastEmitNs == 0L) (now - startNs) else (now - lastEmitNs)
                    val deltaBytes = (done - lastBytes).coerceAtLeast(0L)
                    if (dtNs > 0L && deltaBytes > 0L) {
                        val instBps = (deltaBytes.toDouble() * 1_000_000_000.0 / dtNs.toDouble()).toLong()
                        smoothedBps = if (smoothedBps == 0L) instBps else (smoothedBps * 7L + instBps * 3L) / 10L
                    } else if (lastEmitNs == 0L && (now - startNs) > 0L && done > 0L) {
                        smoothedBps = (done.toDouble() * 1_000_000_000.0 / (now - startNs).toDouble()).toLong()
                    }
                    lastEmitNs = now
                    lastBytes = done
                    onProgress(done, total, smoothedBps)
                }

                val unsparseResult: RootUnsparseResult = try {
                    var daemonResult: RootUnsparseResult? = null
                    if (caps.hasRoot && ensureRootDaemon()) {
                        val myUid = Process.myUid()
                        val rpc = rootDaemonClient.unsparseImage(
                            srcPath = filePath,
                            dstPath = rawTempFile.absolutePath,
                            chmodMode = 0x1A4,
                            chownUid = myUid,
                            chownGid = myUid,
                            onProgress = { written, total -> reportProgress(written, total) },
                        )
                        val ok = rpc.getOrNull()
                        if (ok != null) {
                            daemonResult = ok
                        } else {
                            val err = rpc.exceptionOrNull()
                            deleteTempFileBestEffort(rawTempFile.absolutePath)
                            if (err is CancellationException) throw err
                            if (!directlyReadable) {
                                throw err ?: IllegalStateException("Failed to unsparse image via root daemon")
                            }
                        }
                    }
                    daemonResult ?: run {
                        if (!directlyReadable) {
                            throw SecurityException("Cannot read sparse image: $filePath")
                        }
                        unsparseFileKotlin(
                            srcFile = file,
                            dstFile = rawTempFile,
                            onProgress = { written, total -> reportProgress(written, total) },
                        )
                    }
                } catch (t: Throwable) {
                    deleteTempFileBestEffort(rawTempFile.absolutePath)
                    throw t
                }

                reportProgress(unsparseResult.totalRawBytes, unsparseResult.totalRawBytes, force = true)

                if (unsparseResult.isLpSuper || unsparseResult.detectedFsType.equals("lp_super", ignoreCase = true)) {
                    deleteTempFileBestEffort(rawTempFile.absolutePath)
                    throw SparseSuperImageException(filePath)
                }

                mountFilePath = rawTempFile.absolutePath
                effectiveFsTypeHint = unsparseResult.detectedFsType.ifBlank { fsTypeHint }
                effectiveTempFile = rawTempFile.absolutePath
            }

            val mountFile = File(mountFilePath)
            val isIso = lowerName.endsWith(".iso") ||
                effectiveFsTypeHint.equals("iso9660", true) ||
                effectiveFsTypeHint.equals("udf", true)
            // Never mount temporary unsparsed/extracted images RW (edits would be silently lost on unmount)
            val effectiveReadOnly = if (createdUnsparseTempFile != null || effectiveTempFile != null) {
                true
            } else {
                readOnly
            }

            try {
                if (!isIso && caps.mountManagerAvailable && caps.blockdAvailable) {
                    val blockdAttempt = runCatching {
                        mountViaBlockD(
                            file = mountFile,
                            displayName = displayName,
                            offsetBytes = 0L,
                            sizeLimitBytes = 0L,
                            readOnly = effectiveReadOnly,
                            fsTypeHint = effectiveFsTypeHint,
                            tempExtractedFile = effectiveTempFile,
                        ).getOrThrow()
                    }
                    if (blockdAttempt.isSuccess) {
                        val mounted = blockdAttempt.getOrThrow()
                        if (createdUnsparseTempFile != null && mounted.sourcePath != filePath) {
                            val updated = mounted.copy(sourcePath = filePath)
                            registerActiveMount(updated)
                            return@runCatching updated
                        }
                        return@runCatching mounted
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

                val mounted = mountViaRootLoop(
                    filePath = mountFilePath,
                    displayName = displayName,
                    offsetBytes = 0L,
                    sizeLimitBytes = 0L,
                    readOnly = effectiveReadOnly,
                    fsTypeHint = effectiveFsTypeHint,
                    isIso = isIso,
                    tempExtractedFile = effectiveTempFile,
                )
                if (createdUnsparseTempFile != null && mounted.sourcePath != filePath) {
                    val updated = mounted.copy(sourcePath = filePath)
                    registerActiveMount(updated)
                    updated
                } else {
                    mounted
                }
            } catch (t: Throwable) {
                createdUnsparseTempFile?.let { deleteTempFileBestEffort(it.absolutePath) }
                throw t
            }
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
                attachRootLoop(
                    filePath = backingPath,
                    offsetBytes = 0L,
                    sizeLimitBytes = 0L,
                    readOnly = true,
                )
            }

            val finalTable = dmTableLines.joinToString("\n") { it.replace("__DEV__", loopDev) }
            val createCmd = "printf '%s\\n' ${shellQuote(finalTable)} | dmsetup create ${shellQuote(dmName)} --readonly"
            val dmRes = runRoot(createCmd, timeoutSec = 20L)
            if (!dmRes.isSuccess) {
                if (!backingIsBlockDevice) detachRootLoop(loopDev)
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
                if (!backingIsBlockDevice) detachRootLoop(loopDev)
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

    private fun lowerStoragePathCandidates(path: String): List<String> {
        if (path.isBlank()) return emptyList()
        if (path == "/sdcard") return listOf("/data/media/0")
        if (path.startsWith("/sdcard/")) return listOf("/data/media/0" + path.substring(7))
        if (path == "/storage/self/primary") return listOf("/data/media/0")
        if (path.startsWith("/storage/self/primary/")) {
            return listOf("/data/media/0" + path.substring("/storage/self/primary".length))
        }
        if (path.startsWith("/storage/emulated/")) {
            val rest = path.substring("/storage/emulated/".length)
            val slash = rest.indexOf('/')
            val userId = if (slash < 0) rest else rest.substring(0, slash)
            if (userId.isNotEmpty() && userId.all { it in '0'..'9' }) {
                val tail = if (slash < 0) "" else rest.substring(slash)
                return listOf("/data/media/$userId$tail")
            }
        }
        if (path.startsWith("/storage/")) {
            val rest = path.substring("/storage/".length)
            val slash = rest.indexOf('/')
            val vol = if (slash < 0) rest else rest.substring(0, slash)
            if (vol.isNotEmpty() && vol != "emulated" && vol != "self") {
                val tail = if (slash < 0) "" else rest.substring(slash)
                return listOf(
                    "/mnt/media_rw/$vol$tail",
                    "/mnt/pass_through/0/$vol$tail",
                )
            }
        }
        return emptyList()
    }

    suspend fun resolveLowerStoragePath(path: String): String {
        if (!_capabilities.value.hasRoot) return path
        val candidates = lowerStoragePathCandidates(path)
        if (candidates.isEmpty()) return path
        if (ensureRootDaemon()) {
            for (cand in candidates) {
                val st = rootDaemonClient.stat(cand).getOrNull()
                if (st != null && st.exists) return cand
            }
            return path
        }
        for (cand in candidates) {
            if (runRoot("[ -e ${shellQuote(cand)} ]", timeoutSec = 5L).isSuccess) {
                return cand
            }
        }
        return path
    }

    private suspend fun attachRootLoop(
        filePath: String,
        offsetBytes: Long = 0L,
        sizeLimitBytes: Long = 0L,
        readOnly: Boolean = true,
    ): String {
        var daemonErr: String? = null
        if (ensureRootDaemon()) {
            val rpc = rootDaemonClient.attachLoop(
                filePath = filePath,
                offsetBytes = offsetBytes,
                sizeLimitBytes = sizeLimitBytes,
                readOnly = readOnly,
            )
            val ok = rpc.getOrNull()
            if (ok != null && ok.first.startsWith("/dev/")) {
                return ok.first
            }
            val err = rpc.exceptionOrNull()
            if (err is CancellationException) throw err
            daemonErr = err?.message
        }

        val resolvedPath = resolveLowerStoragePath(filePath)
        val roFlag = if (readOnly) " -r" else ""
        val offFlag = if (offsetBytes > 0L) " -o $offsetBytes" else ""
        val sizeLimitLong = if (sizeLimitBytes > 0L) " --sizelimit $sizeLimitBytes" else ""
        val sizeLimitShort = if (sizeLimitBytes > 0L) " -S $sizeLimitBytes" else ""

        val script = """
            real_path=${shellQuote(resolvedPath)}
            case "${'$'}real_path" in
              /sdcard)
                [ -e "/data/media/0" ] && real_path="/data/media/0"
                ;;
              /sdcard/*)
                cand="/data/media/0/${'$'}{real_path#/sdcard/}"
                [ -e "${'$'}cand" ] && real_path="${'$'}cand"
                ;;
              /storage/self/primary)
                [ -e "/data/media/0" ] && real_path="/data/media/0"
                ;;
              /storage/self/primary/*)
                cand="/data/media/0/${'$'}{real_path#/storage/self/primary/}"
                [ -e "${'$'}cand" ] && real_path="${'$'}cand"
                ;;
              /storage/emulated/*)
                rest="${'$'}{real_path#/storage/emulated/}"
                uid="${'$'}{rest%%/*}"
                if [ "${'$'}rest" = "${'$'}uid" ]; then
                  cand="/data/media/${'$'}uid"
                else
                  cand="/data/media/${'$'}uid/${'$'}{rest#*/}"
                fi
                [ -e "${'$'}cand" ] && real_path="${'$'}cand"
                ;;
              /storage/*)
                rest="${'$'}{real_path#/storage/}"
                vol="${'$'}{rest%%/*}"
                if [ -n "${'$'}vol" ] && [ "${'$'}vol" != "emulated" ] && [ "${'$'}vol" != "self" ]; then
                  if [ "${'$'}rest" = "${'$'}vol" ]; then
                    tail=""
                  else
                    tail="/${'$'}{rest#*/}"
                  fi
                  if [ -e "/mnt/media_rw/${'$'}vol${'$'}tail" ]; then
                    real_path="/mnt/media_rw/${'$'}vol${'$'}tail"
                  elif [ -e "/mnt/pass_through/0/${'$'}vol${'$'}tail" ]; then
                    real_path="/mnt/pass_through/0/${'$'}vol${'$'}tail"
                  fi
                fi
                ;;
            esac
            fix_loop_node() {
              d="${'$'}1"
              b="${'$'}{d##*/}"
              if [ -r "/sys/block/${'$'}b/dev" ]; then
                mm=$(cat "/sys/block/${'$'}b/dev" 2>/dev/null || true)
                maj="${'$'}{mm%%:*}"
                min="${'$'}{mm#*:}"
                if [ -n "${'$'}maj" ] && [ -n "${'$'}min" ]; then
                  cur=$(stat -c '%t:%T' "${'$'}d" 2>/dev/null || true)
                  exp=$(printf '%x:%x' "${'$'}maj" "${'$'}min" 2>/dev/null || true)
                  if [ ! -b "${'$'}d" ] || { [ -n "${'$'}cur" ] && [ -n "${'$'}exp" ] && [ "${'$'}cur" != "${'$'}exp" ]; }; then
                    rm -f "${'$'}d" 2>/dev/null || true
                    mknod "${'$'}d" b "${'$'}maj" "${'$'}min" 2>/dev/null && chmod 0600 "${'$'}d" 2>/dev/null || true
                  fi
                fi
              fi
            }
            last_err=""
            # 1. Safe two-step attach first: avoids Toybox `losetup -f FILE` EBUSY FD-leak loop
            #    and self-heals any mismatched /dev/block/loopN major:minor node before attaching.
            for attempt in 1 2 3 4; do
              dev=$(losetup -f 2>&1 | head -n 1 | tr -d '\r\n' || true)
              case "${'$'}dev" in
                /dev/*)
                  fix_loop_node "${'$'}dev"
                  if [ -n ${shellQuote(sizeLimitShort)} ]; then
                    err=$(losetup$roFlag$offFlag$sizeLimitShort "${'$'}dev" "${'$'}real_path" 2>&1)
                    if [ ${'$'}? -eq 0 ]; then
                      printf '%s\n' "${'$'}dev"
                      exit 0
                    fi
                    last_err="${'$'}err"
                    err2=$(losetup$roFlag$offFlag$sizeLimitLong "${'$'}dev" "${'$'}real_path" 2>&1)
                    if [ ${'$'}? -eq 0 ]; then
                      printf '%s\n' "${'$'}dev"
                      exit 0
                    fi
                    last_err="${'$'}err2"
                  else
                    err=$(losetup$roFlag$offFlag "${'$'}dev" "${'$'}real_path" 2>&1)
                    if [ ${'$'}? -eq 0 ]; then
                      printf '%s\n' "${'$'}dev"
                      exit 0
                    fi
                    last_err="${'$'}err"
                  fi
                  ;;
                *)
                  last_err="${'$'}dev"
                  break
                  ;;
              esac
            done
            # 2. Fallback: Toybox short flags (-f -s -S) then GNU/util-linux (--show --sizelimit)
            out=$(losetup -f -s$roFlag$offFlag$sizeLimitShort "${'$'}real_path" 2>&1)
            if [ ${'$'}? -eq 0 ]; then
              printf '%s\n' "${'$'}out"
              exit 0
            fi
            [ -z "${'$'}last_err" ] && last_err="${'$'}out"
            out2=$(losetup -f --show$roFlag$offFlag$sizeLimitLong "${'$'}real_path" 2>&1)
            if [ ${'$'}? -eq 0 ]; then
              printf '%s\n' "${'$'}out2"
              exit 0
            fi
            printf '%s\n' "${'$'}{last_err:-${'$'}out2}" >&2
            exit 1
        """.trimIndent()

        val loRes = runRoot(script, timeoutSec = 20L)
        val loopDev = loRes.stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        if (!loRes.isSuccess || !loopDev.startsWith("/dev/")) {
            val detail = buildString {
                append("losetup failed for ")
                append(filePath)
                if (!daemonErr.isNullOrBlank()) {
                    append(" [rootd: ").append(daemonErr).append(']')
                }
                val shellOut = loRes.combinedOutput.trim()
                if (shellOut.isNotBlank()) {
                    append(": ").append(shellOut)
                }
            }
            throw IllegalStateException(detail)
        }
        return loopDev
    }

    private suspend fun detachRootLoop(loopDev: String) {
        if (loopDev.isBlank() || !loopDev.startsWith("/dev/")) return
        if (ensureRootDaemon()) {
            val rpc = rootDaemonClient.detachLoop(loopDev)
            if (rpc.isSuccess) return
            if (rpc.exceptionOrNull() is CancellationException) throw rpc.exceptionOrNull()!!
        }
        runRoot("losetup -d ${shellQuote(loopDev)} 2>/dev/null || true", timeoutSec = 10L)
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

        val loopDev = attachRootLoop(
            filePath = filePath,
            offsetBytes = offsetBytes,
            sizeLimitBytes = sizeLimitBytes,
            readOnly = readOnly,
        )

        val mountRes = mountBlockDeviceAt(loopDev, mountPoint, readOnly, fsTypeHint, isIso)
        if (mountRes.isFailure) {
            detachRootLoop(loopDev)
            runRoot("rmdir ${shellQuote(mountPoint)} 2>/dev/null || true", timeoutSec = 5L)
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
        val qBase = shellQuote(MOUNT_BASE_DIR)
        val cleanHint = if (fsTypeHint.isNotBlank() && !fsTypeHint.equals("auto", true)) {
            fsTypeHint.trim().lowercase(Locale.ROOT)
        } else {
            ""
        }
        val candidates = if (isIso) {
            listOf("iso9660", "udf", "erofs", "ext4", "f2fs", "exfat", "vfat", "ntfs", "squashfs")
        } else {
            listOf("erofs", "ext4", "f2fs", "exfat", "vfat", "ntfs", "squashfs", "iso9660", "udf")
        }
        val candSpace = candidates.joinToString(" ")
        val roFlag = if (readOnly) "ro" else "rw"

        val isExplicitHint = cleanHint.isNotEmpty()
        val isIsoFlag = if (isIso) "1" else "0"
        val explicitHintFlag = if (isExplicitHint) "1" else "0"

        // Single batched root script: verified mkdir + /proc/filesystems ISO check + umask=0000 for FAT/exFAT/NTFS + strict hint handling
        val script = """
            DEV=$qDev
            MNT=$qMnt
            if ! mkdir -p $qBase "${'$'}MNT" 2>&1; then
              printf '__AVIUM_MOUNT_ERR__:Failed to create mount point %s\n' "${'$'}MNT"
              exit 1
            fi
            chmod 0755 $qBase "${'$'}MNT" 2>/dev/null || true
            if [ "$isIsoFlag" = "1" ]; then
              if ! grep -Eq '(^|[[:space:]])(iso9660|udf)$' /proc/filesystems 2>/dev/null; then
                printf '__AVIUM_MOUNT_ERR__:Kernel does not support iso9660/udf mount; use '\''Open as Archive'\'' to browse ISO directly\n'
                rmdir "${'$'}MNT" 2>/dev/null || true
                exit 1
              fi
            fi
            DET=${shellQuote(cleanHint)}
            EXPLICIT=$explicitHintFlag
            if [ -z "${'$'}DET" ]; then
              DET=$(blkid -s TYPE -o value "${'$'}DEV" 2>/dev/null | head -n 1 | tr 'A-Z' 'a-z' | tr -d ' \t\r\n' || true)
            fi
            FIRST_ERR=""
            ROFLAG=$roFlag
            try_fs() {
              fs="${'$'}1"
              opts="${'$'}2"
              [ -n "${'$'}fs" ] || return 1
              case "${'$'}fs" in
                erofs|iso9660|udf|squashfs) opts="ro" ;;
              esac
              if [ "${'$'}fs" = "ntfs" ] || [ "${'$'}fs" = "ntfs3" ]; then
                out=$(mount -t ntfs3 -o "${'$'}opts,umask=0000" "${'$'}DEV" "${'$'}MNT" 2>&1 || mount -t ntfs3 -o "${'$'}opts" "${'$'}DEV" "${'$'}MNT" 2>&1 || mount -t ntfs -o "${'$'}opts,umask=0000" "${'$'}DEV" "${'$'}MNT" 2>&1 || mount -t ntfs -o "${'$'}opts" "${'$'}DEV" "${'$'}MNT" 2>&1 || mount.ntfs -o "${'$'}opts,umask=0000" "${'$'}DEV" "${'$'}MNT" 2>&1 || mount.ntfs -o "${'$'}opts" "${'$'}DEV" "${'$'}MNT" 2>&1)
                rc=${'$'}?
              elif [ "${'$'}fs" = "vfat" ] || [ "${'$'}fs" = "exfat" ] || [ "${'$'}fs" = "msdos" ]; then
                out=$(mount -t "${'$'}fs" -o "${'$'}opts,umask=0000" "${'$'}DEV" "${'$'}MNT" 2>&1)
                rc=${'$'}?
                if [ ${'$'}rc -ne 0 ]; then
                  out=$(mount -t "${'$'}fs" -o "${'$'}opts" "${'$'}DEV" "${'$'}MNT" 2>&1)
                  rc=${'$'}?
                fi
              elif [ "${'$'}opts" = "ro" ] && { [ "${'$'}fs" = "ext4" ] || [ "${'$'}fs" = "ext3" ]; }; then
                out=$(mount -t "${'$'}fs" -o ro,noload "${'$'}DEV" "${'$'}MNT" 2>&1)
                rc=${'$'}?
                if [ ${'$'}rc -ne 0 ]; then
                  out=$(mount -t "${'$'}fs" -o ro "${'$'}DEV" "${'$'}MNT" 2>&1)
                  rc=${'$'}?
                fi
              elif [ "${'$'}opts" = "ro" ] && [ "${'$'}fs" = "ext2" ]; then
                out=$(mount -t ext2 -o ro "${'$'}DEV" "${'$'}MNT" 2>&1)
                rc=${'$'}?
                if [ ${'$'}rc -ne 0 ]; then
                  out=$(mount -t ext2 -o ro,noload "${'$'}DEV" "${'$'}MNT" 2>&1)
                  rc=${'$'}?
                fi
              elif [ "${'$'}opts" = "ro" ] && [ "${'$'}fs" = "f2fs" ]; then
                out=$(mount -t f2fs -o ro "${'$'}DEV" "${'$'}MNT" 2>&1)
                rc=${'$'}?
                if [ ${'$'}rc -ne 0 ]; then
                  out=$(mount -t f2fs -o ro,norecovery "${'$'}DEV" "${'$'}MNT" 2>&1)
                  rc=${'$'}?
                fi
              else
                out=$(mount -t "${'$'}fs" -o "${'$'}opts" "${'$'}DEV" "${'$'}MNT" 2>&1)
                rc=${'$'}?
              fi
              if [ ${'$'}rc -eq 0 ]; then
                printf '__AVIUM_MOUNT_OK__:%s\n' "${'$'}fs"
                return 0
              fi
              if [ -z "${'$'}FIRST_ERR" ]; then
                FIRST_ERR="${'$'}fs: ${'$'}out"
              fi
              return 1
            }
            if [ "${'$'}EXPLICIT" = "1" ]; then
              try_fs "${'$'}DET" "${'$'}ROFLAG" && exit 0
              printf '__AVIUM_MOUNT_ERR__:%s\n' "${'$'}FIRST_ERR"
              rmdir "${'$'}MNT" 2>/dev/null || true
              exit 1
            fi
            if [ -n "${'$'}DET" ]; then
              try_fs "${'$'}DET" "${'$'}ROFLAG" && exit 0
            fi
            for c in $candSpace; do
              [ "${'$'}c" = "${'$'}DET" ] && continue
              try_fs "${'$'}c" "${'$'}ROFLAG" && exit 0
            done
            out=$(mount -o "${'$'}ROFLAG" "${'$'}DEV" "${'$'}MNT" 2>&1)
            if [ ${'$'}? -eq 0 ]; then
              printf '__AVIUM_MOUNT_OK__:%s\n' "${'$'}{DET:-auto}"
              exit 0
            fi
            printf '__AVIUM_MOUNT_ERR__:%s\n' "${'$'}{FIRST_ERR:-${'$'}out}"
            rmdir "${'$'}MNT" 2>/dev/null || true
            exit 1
        """.trimIndent()
        val res = runRoot(script, timeoutSec = 30L)
        for (line in res.stdout.lineSequence()) {
            if (line.startsWith("__AVIUM_MOUNT_OK__:")) {
                val fs = line.removePrefix("__AVIUM_MOUNT_OK__:").trim()
                return@runCatching fs.ifBlank { cleanHint.ifBlank { "auto" } }
            }
        }
        val errLine = res.stdout.lineSequence()
            .firstOrNull { it.startsWith("__AVIUM_MOUNT_ERR__:") }
            ?.removePrefix("__AVIUM_MOUNT_ERR__:")
            ?.trim()
            ?.take(200)
            ?: res.combinedOutput.take(200)
        throw IllegalStateException("Mount failed: $errLine")
    }

    private suspend fun isAndroidSparseImage(filePath: String, directlyReadable: Boolean): Boolean {
        val header = readHeaderBytes(filePath, directlyReadable, 4) ?: return false
        return header.size >= 4 &&
            (header[0].toInt() and 0xFF) == 0x3A &&
            (header[1].toInt() and 0xFF) == 0xFF &&
            (header[2].toInt() and 0xFF) == 0x26 &&
            (header[3].toInt() and 0xFF) == 0xED
    }

    private suspend fun readHeaderBytes(
        filePath: String,
        directlyReadable: Boolean,
        maxBytes: Int,
    ): ByteArray? {
        if (directlyReadable) {
            return runCatching {
                FileInputStream(File(filePath)).use { input ->
                    val buf = ByteArray(maxBytes)
                    var off = 0
                    while (off < maxBytes) {
                        val n = input.read(buf, off, maxBytes - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off == maxBytes) buf else buf.copyOf(off)
                }
            }.getOrNull()
        }
        if (_capabilities.value.hasRoot) {
            if (ensureRootDaemon()) {
                val daemonData = rootDaemonClient.readFile(filePath, 0L, maxBytes).getOrNull()?.data
                if (daemonData != null) return daemonData
            }
            val hex = runRoot(
                "dd if=${shellQuote(filePath)} bs=${maxBytes.coerceAtMost(65_536)} count=1 status=none 2>/dev/null | od -An -tx1 -v | tr -d ' \\t\\r\\n'",
                timeoutSec = 10L,
            ).stdout.trim()
            if (hex.length >= 2) {
                val byteLen = minOf(hex.length / 2, maxBytes)
                val out = ByteArray(byteLen)
                for (i in 0 until byteLen) {
                    val hi = Character.digit(hex[i * 2], 16)
                    val lo = Character.digit(hex[i * 2 + 1], 16)
                    out[i] = if (hi >= 0 && lo >= 0) ((hi shl 4) or lo).toByte() else 0
                }
                return out
            }
        }
        return null
    }

    /**
     * Fast logical-offset check on an Android sparse image header + initial chunks
     * to detect dynamic `super.img` (`LP_METADATA_GEOMETRY_MAGIC` at logical 0x1000 or 0x2000).
     */
    private suspend fun isSparseLpSuper(filePath: String, directlyReadable: Boolean): Boolean {
        if (directlyReadable) {
            return runCatching {
                RandomAccessFile(File(filePath), "r").use { raf ->
                    checkSparseLpSuperRaf(raf)
                }
            }.getOrDefault(false)
        }
        val prefix = readHeaderBytes(filePath, directlyReadable = false, maxBytes = 65_536) ?: return false
        return runCatching { checkSparseLpSuperBytes(prefix) }.getOrDefault(false)
    }

    private fun checkSparseLpSuperRaf(raf: RandomAccessFile): Boolean {
        val fileLen = raf.length()
        if (fileLen < 28L) return false
        val hdr = ByteArray(28)
        raf.seek(0L)
        raf.readFully(hdr)
        if (readIntLE(hdr, 0) != SPARSE_HEADER_MAGIC) return false
        val fileHdrSz = readU16LE(hdr, 8).toLong()
        val chunkHdrSz = readU16LE(hdr, 10).toLong()
        val blkSz = readU32LE(hdr, 12)
        val totalChunks = readU32LE(hdr, 20)
        if (fileHdrSz < 28L || chunkHdrSz < 12L || blkSz == 0L || (blkSz and 3L) != 0L) return false

        var filePos = fileHdrSz
        var logicalPos = 0L
        val chunkHdr = ByteArray(12)
        val probe4 = ByteArray(4)
        val targetOffsets = longArrayOf(0x1000L, 0x2000L)
        val maxCheckEnd = 0x2004L

        for (i in 0L until totalChunks) {
            if (logicalPos >= maxCheckEnd) break
            if (filePos + 12L > fileLen) break
            raf.seek(filePos)
            raf.readFully(chunkHdr)
            val chunkType = readU16LE(chunkHdr, 0)
            val chunkSz = readU32LE(chunkHdr, 4)
            val totalSz = readU32LE(chunkHdr, 8)
            if (totalSz < chunkHdrSz || filePos + totalSz > fileLen) break

            val chunkOutBytes = chunkSz * blkSz
            val chunkEnd = logicalPos + chunkOutBytes
            val dataStart = filePos + chunkHdrSz

            when (chunkType) {
                SPARSE_CHUNK_RAW -> {
                    for (tOff in targetOffsets) {
                        if (tOff >= logicalPos && tOff + 4L <= chunkEnd) {
                            val rel = tOff - logicalPos
                            if (dataStart + rel + 4L <= filePos + totalSz) {
                                raf.seek(dataStart + rel)
                                raf.readFully(probe4)
                                if (readIntLE(probe4, 0) == LP_METADATA_GEOMETRY_MAGIC) return true
                            }
                        }
                    }
                    logicalPos = chunkEnd
                }
                SPARSE_CHUNK_FILL -> {
                    if (dataStart + 4L <= filePos + totalSz) {
                        raf.seek(dataStart)
                        raf.readFully(probe4)
                        val fillVal = readIntLE(probe4, 0)
                        for (tOff in targetOffsets) {
                            if (tOff >= logicalPos && tOff + 4L <= chunkEnd && fillVal == LP_METADATA_GEOMETRY_MAGIC) {
                                return true
                            }
                        }
                    }
                    logicalPos = chunkEnd
                }
                SPARSE_CHUNK_DONT_CARE -> {
                    logicalPos = chunkEnd
                }
                SPARSE_CHUNK_CRC32 -> Unit
                else -> break
            }
            filePos += totalSz
        }
        return false
    }

    private fun checkSparseLpSuperBytes(data: ByteArray): Boolean {
        if (data.size < 28) return false
        if (readIntLE(data, 0) != SPARSE_HEADER_MAGIC) return false
        val fileHdrSz = readU16LE(data, 8).toLong()
        val chunkHdrSz = readU16LE(data, 10).toLong()
        val blkSz = readU32LE(data, 12)
        val totalChunks = readU32LE(data, 20)
        if (fileHdrSz < 28L || chunkHdrSz < 12L || blkSz == 0L || (blkSz and 3L) != 0L) return false

        var filePos = fileHdrSz
        var logicalPos = 0L
        val targetOffsets = longArrayOf(0x1000L, 0x2000L)
        val maxCheckEnd = 0x2004L

        for (i in 0L until totalChunks) {
            if (logicalPos >= maxCheckEnd) break
            if (filePos + 12L > data.size.toLong()) break
            val p = filePos.toInt()
            val chunkType = readU16LE(data, p)
            val chunkSz = readU32LE(data, p + 4)
            val totalSz = readU32LE(data, p + 8)
            if (totalSz < chunkHdrSz) break

            val chunkOutBytes = chunkSz * blkSz
            val chunkEnd = logicalPos + chunkOutBytes
            val dataStart = filePos + chunkHdrSz

            when (chunkType) {
                SPARSE_CHUNK_RAW -> {
                    for (tOff in targetOffsets) {
                        if (tOff >= logicalPos && tOff + 4L <= chunkEnd) {
                            val pos = dataStart + (tOff - logicalPos)
                            if (pos + 4L <= data.size.toLong() && readIntLE(data, pos.toInt()) == LP_METADATA_GEOMETRY_MAGIC) {
                                return true
                            }
                        }
                    }
                    logicalPos = chunkEnd
                }
                SPARSE_CHUNK_FILL -> {
                    if (dataStart + 4L <= data.size.toLong()) {
                        val fillVal = readIntLE(data, dataStart.toInt())
                        for (tOff in targetOffsets) {
                            if (tOff >= logicalPos && tOff + 4L <= chunkEnd && fillVal == LP_METADATA_GEOMETRY_MAGIC) {
                                return true
                            }
                        }
                    }
                    logicalPos = chunkEnd
                }
                SPARSE_CHUNK_DONT_CARE -> {
                    logicalPos = chunkEnd
                }
                SPARSE_CHUNK_CRC32 -> Unit
                else -> break
            }
            filePos += totalSz
        }
        return false
    }

    /**
     * Pure-Kotlin Android sparse image decoder writing sparse holes via `RandomAccessFile.seek()`
     * for `DONT_CARE` (0xCAC3) and zero `FILL` (0xCAC2) chunks so zero extra disk blocks are allocated.
     */
    private suspend fun unsparseFileKotlin(
        srcFile: File,
        dstFile: File,
        onProgress: ((writtenBytes: Long, totalRawBytes: Long) -> Unit)? = null,
    ): RootUnsparseResult {
        dstFile.parentFile?.mkdirs()
        return try {
            BufferedInputStream(FileInputStream(srcFile), 1024 * 1024).use { input ->
                val hdr = ByteArray(28)
                readFullyStream(input, hdr, 0, 28)
                if (readIntLE(hdr, 0) != SPARSE_HEADER_MAGIC) {
                    throw IllegalArgumentException("Not a valid Android sparse image")
                }
                val majorVersion = readU16LE(hdr, 4)
                if (majorVersion != 1) {
                    throw IllegalArgumentException("Unsupported Android sparse major version: $majorVersion")
                }
                val fileHdrSz = readU16LE(hdr, 8).toLong()
                val chunkHdrSz = readU16LE(hdr, 10).toLong()
                val blkSz = readU32LE(hdr, 12)
                val totalBlks = readU32LE(hdr, 16)
                val totalChunks = readU32LE(hdr, 20)
                if (fileHdrSz < 28L || chunkHdrSz < 12L || blkSz == 0L || (blkSz and 3L) != 0L) {
                    throw IllegalArgumentException("Malformed Android sparse header")
                }
                if (fileHdrSz > 28L) {
                    skipFullyStream(input, fileHdrSz - 28L)
                }

                val totalRawBytes = totalBlks * blkSz
                val chunkHdr = ByteArray(12)
                val ioBuf = ByteArray(1024 * 1024)
                val fillPattern = ByteArray(4)

                RandomAccessFile(dstFile, "rw").use { out ->
                    out.setLength(0L)
                    var outPos = 0L

                    for (chunkIdx in 0L until totalChunks) {
                        coroutineContext.ensureActive()
                        readFullyStream(input, chunkHdr, 0, 12)
                        if (chunkHdrSz > 12L) {
                            skipFullyStream(input, chunkHdrSz - 12L)
                        }
                        val chunkType = readU16LE(chunkHdr, 0)
                        val chunkSz = readU32LE(chunkHdr, 4)
                        val totalSz = readU32LE(chunkHdr, 8)
                        if (totalSz < chunkHdrSz) {
                            throw IllegalStateException("Malformed sparse chunk size at chunk $chunkIdx")
                        }
                        val dataSz = totalSz - chunkHdrSz
                        val chunkOutBytes = chunkSz * blkSz

                        when (chunkType) {
                            SPARSE_CHUNK_RAW -> {
                                if (dataSz != chunkOutBytes) {
                                    throw IllegalStateException(
                                        "Sparse RAW chunk size mismatch: payload=$dataSz expected=$chunkOutBytes",
                                    )
                                }
                                var remaining = dataSz
                                while (remaining > 0L) {
                                    coroutineContext.ensureActive()
                                    val want = minOf(remaining, ioBuf.size.toLong()).toInt()
                                    val n = input.read(ioBuf, 0, want)
                                    if (n < 0) throw EOFException("Unexpected EOF in sparse RAW chunk")
                                    out.write(ioBuf, 0, n)
                                    outPos += n.toLong()
                                    remaining -= n.toLong()
                                    onProgress?.invoke(outPos, totalRawBytes)
                                }
                            }
                            SPARSE_CHUNK_FILL -> {
                                if (dataSz < 4L) {
                                    throw IllegalStateException("Truncated sparse FILL chunk at chunk $chunkIdx")
                                }
                                readFullyStream(input, fillPattern, 0, 4)
                                if (dataSz > 4L) {
                                    skipFullyStream(input, dataSz - 4L)
                                }
                                val isZeroFill = fillPattern[0] == 0.toByte() &&
                                    fillPattern[1] == 0.toByte() &&
                                    fillPattern[2] == 0.toByte() &&
                                    fillPattern[3] == 0.toByte()
                                if (isZeroFill) {
                                    outPos += chunkOutBytes
                                    out.seek(outPos)
                                } else {
                                    var i = 0
                                    while (i + 4 <= ioBuf.size) {
                                        ioBuf[i] = fillPattern[0]
                                        ioBuf[i + 1] = fillPattern[1]
                                        ioBuf[i + 2] = fillPattern[2]
                                        ioBuf[i + 3] = fillPattern[3]
                                        i += 4
                                    }
                                    var remaining = chunkOutBytes
                                    while (remaining > 0L) {
                                        coroutineContext.ensureActive()
                                        val writeLen = minOf(remaining, ioBuf.size.toLong()).toInt()
                                        out.write(ioBuf, 0, writeLen)
                                        outPos += writeLen.toLong()
                                        remaining -= writeLen.toLong()
                                        onProgress?.invoke(outPos, totalRawBytes)
                                    }
                                }
                                onProgress?.invoke(outPos, totalRawBytes)
                            }
                            SPARSE_CHUNK_DONT_CARE -> {
                                if (dataSz > 0L) {
                                    skipFullyStream(input, dataSz)
                                }
                                outPos += chunkOutBytes
                                out.seek(outPos)
                                onProgress?.invoke(outPos, totalRawBytes)
                            }
                            SPARSE_CHUNK_CRC32 -> {
                                if (dataSz > 0L) {
                                    skipFullyStream(input, dataSz)
                                }
                            }
                            else -> {
                                throw IllegalStateException(
                                    "Unsupported Android sparse chunk type: 0x${chunkType.toString(16)}",
                                )
                            }
                        }
                    }

                    val finalSize = maxOf(totalRawBytes, outPos)
                    out.setLength(finalSize)
                    val (detectedFs, isSuper) = detectFsAndSuperFromRaf(out, finalSize)
                    RootUnsparseResult(
                        totalRawBytes = finalSize,
                        detectedFsType = detectedFs,
                        isLpSuper = isSuper,
                    )
                }
            }
        } catch (t: Throwable) {
            runCatching { dstFile.delete() }
            throw t
        }
    }

    private fun detectFsFromMagicBytes(buf: ByteArray): String {
        val len = buf.size
        if (len < 4) return ""
        if (readIntLE(buf, 0) == SQUASHFS_MAGIC) return "squashfs"
        if (len >= 1028) {
            val m1024 = readIntLE(buf, 1024)
            if (m1024 == EROFS_SUPER_MAGIC) return "erofs"
            if (m1024 == F2FS_SUPER_MAGIC) return "f2fs"
        }
        if (len >= 1082 && readU16LE(buf, 1080) == EXT_SUPER_MAGIC) {
            return "ext4"
        }
        if (len >= 11) {
            val oem = String(buf, 3, 8, Charsets.US_ASCII)
            if (oem == "EXFAT   ") return "exfat"
            if (oem == "NTFS    ") return "ntfs"
        }
        if (len >= 90) {
            val fat32 = String(buf, 82, 8, Charsets.US_ASCII)
            if (fat32.startsWith("FAT32")) return "vfat"
        }
        if (len >= 62) {
            val fat16 = String(buf, 54, 8, Charsets.US_ASCII)
            if (fat16.startsWith("FAT12") || fat16.startsWith("FAT16")) return "vfat"
        }
        return ""
    }

    private fun detectFsAndSuperFromRaf(raf: RandomAccessFile, fileSize: Long): Pair<String, Boolean> {
        val probe4 = ByteArray(4)
        if (fileSize >= 0x1004L) {
            raf.seek(0x1000L)
            if (raf.read(probe4) == 4 && readIntLE(probe4, 0) == LP_METADATA_GEOMETRY_MAGIC) {
                return "lp_super" to true
            }
        }
        if (fileSize >= 0x2004L) {
            raf.seek(0x2000L)
            if (raf.read(probe4) == 4 && readIntLE(probe4, 0) == LP_METADATA_GEOMETRY_MAGIC) {
                return "lp_super" to true
            }
        }
        val headLen = minOf(fileSize, 2048L).toInt()
        if (headLen >= 4) {
            val buf = ByteArray(headLen)
            raf.seek(0L)
            raf.readFully(buf)
            return detectFsFromMagicBytes(buf) to false
        }
        return "" to false
    }

    private fun readFullyStream(input: InputStream, buf: ByteArray, off: Int, len: Int) {
        var pos = 0
        while (pos < len) {
            val n = input.read(buf, off + pos, len - pos)
            if (n < 0) throw EOFException("Unexpected EOF while reading Android sparse image")
            pos += n
        }
    }

    private fun skipFullyStream(input: InputStream, count: Long) {
        var remaining = count
        val scratch = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val n = input.read(scratch, 0, minOf(remaining, scratch.size.toLong()).toInt())
                if (n < 0) throw EOFException("Unexpected EOF while skipping Android sparse image")
                remaining -= n.toLong()
            }
        }
    }

    private fun readU16LE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readIntLE(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)

    private fun readU32LE(buf: ByteArray, off: Int): Long =
        readIntLE(buf, off).toLong() and 0xFFFFFFFFL

    private suspend fun deleteTempFileBestEffort(path: String) {
        val f = File(path)
        val deleted = runCatching { f.delete() }.getOrDefault(false)
        if (!deleted && runCatching { f.exists() }.getOrDefault(true)) {
            if (_capabilities.value.hasRoot) {
                if (ensureRootDaemon()) {
                    val res = rootDaemonClient.fileOp(RootDaemonClient.FILE_OP_DELETE_RECURSIVE, path)
                    if (res.isSuccess) return
                }
                runCatching { runRoot("rm -f ${shellQuote(path)} 2>/dev/null || true", timeoutSec = 10L) }
            }
        }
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
            } else if (mount.backend == "MountManager-DSU-Userdata") {
                val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
                val spec = mount.sourcePath.removePrefix("dsu://")
                val slot = spec.substringBefore('/', "")
                if (slot.isNotBlank()) {
                    runCatching { svc.unmountDsuUserdataExternal(slot) }
                }
            } else if (mount.backend == "MountManager-DSU") {
                val svc = ensureMountManager() ?: throw IllegalStateException("MountManagerService unavailable")
                val spec = mount.sourcePath.removePrefix("dsu://")
                val slot = spec.substringBefore('/', "")
                val part = spec.substringAfter('/', "")
                if (slot.isNotBlank() && part.isNotBlank()) {
                    runCatching { svc.unmountDsuPartition(slot, part) }
                }
            } else {
                val qMnt = shellQuote(mount.mountPoint)
                val cmds = buildString {
                    append("(umount $qMnt 2>/dev/null || umount -f $qMnt 2>/dev/null || umount -l $qMnt 2>/dev/null || true); ")
                    if (!mount.dmName.isNullOrBlank()) {
                        append("dmsetup remove ${shellQuote(mount.dmName)} 2>/dev/null || true; ")
                    }
                    append("rmdir $qMnt 2>/dev/null || true")
                }
                runRoot(cmds, timeoutSec = 20L)
                if (mount.loopDev.startsWith("/dev/")) {
                    detachRootLoop(mount.loopDev)
                }
                if (mount.backend == "Root-DSU" || mount.backend == "Root-DSU-Userdata") {
                    rootDsuMountMap.entries.removeIf { it.value == mount.mountPoint }
                    if (mount.loopDev.startsWith("/dev/")) {
                        rootDsuLoopMap.entries.removeIf { it.value == mount.loopDev }
                    }
                    mount.tempExtractedFile?.let { tmp ->
                        rootDsuTempRawMap.entries.removeIf { it.value == tmp }
                    }
                }
            }
            mount.tempExtractedFile?.let { tmp ->
                deleteTempFileBestEffort(tmp)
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

    private data class ProcMountEntry(
        val device: String,
        val mountPoint: String,
        val fsType: String,
        val readOnly: Boolean,
    )

    private fun dsuKey(slot: String, partitionName: String): String =
        "${slot.ifBlank { "gsi" }}/$partitionName"

    private fun isUserdataPartitionName(name: String): Boolean {
        val lower = name.trim().lowercase(Locale.ROOT)
        return lower == "userdata" || lower == "userdata_gsi" || lower.startsWith("userdata_")
    }

    private fun normalizeLoopDevVariants(devPath: String): List<String> {
        if (devPath.isBlank()) return emptyList()
        return when {
            devPath.startsWith("/dev/block/loop") -> {
                val base = devPath.substringAfterLast('/')
                listOf(devPath, "/dev/$base")
            }
            devPath.startsWith("/dev/loop") -> {
                val base = devPath.substringAfterLast('/')
                listOf(devPath, "/dev/block/$base")
            }
            else -> listOf(devPath)
        }
    }

    private suspend fun isBlockDevPresentRoot(devPath: String): Boolean {
        if (devPath.isBlank() || !devPath.startsWith("/dev/")) return false
        if (ensureRootDaemon()) {
            val st = rootDaemonClient.stat(devPath).getOrNull()
            if (st != null) return st.exists && st.isBlockDev
        }
        val res = runRoot("[ -b ${shellQuote(devPath)} ]", timeoutSec = 5L)
        return res.isSuccess
    }

    private suspend fun isDsuDeviceAttachedRoot(devPath: String): Boolean {
        if (!isBlockDevPresentRoot(devPath)) return false
        val base = devPath.substringAfterLast('/')
        if (base.startsWith("loop")) {
            val backing = readSmallRootText("/sys/block/$base/loop/backing_file")
            return backing.isNotBlank()
        }
        return true
    }

    private suspend fun readSmallRootText(path: String): String {
        if (ensureRootDaemon()) {
            val res = rootDaemonClient.readFile(path, 0L, 256).getOrNull()
            if (res != null) return String(res.data, Charsets.UTF_8).trim()
        }
        return runRoot("cat ${shellQuote(path)} 2>/dev/null || true", timeoutSec = 5L).stdout.trim()
    }

    private suspend fun readProcMountEntries(): List<ProcMountEntry> {
        val text = if (ensureRootDaemon()) {
            rootDaemonClient.readFile("/proc/mounts", 0L, 256 * 1024).getOrNull()
                ?.let { String(it.data, Charsets.UTF_8) }
                ?: runRoot("cat /proc/mounts 2>/dev/null || true", timeoutSec = 5L).stdout
        } else {
            runRoot("cat /proc/mounts 2>/dev/null || true", timeoutSec = 5L).stdout
        }
        val entries = ArrayList<ProcMountEntry>(64)
        for (line in text.lineSequence()) {
            val parts = line.split(' ')
            if (parts.size < 4) continue
            val dev = parts[0]
            val mnt = parts[1].replace("\\040", " ")
            val fs = parts[2]
            val opts = parts[3].split(',')
            val ro = opts.any { it == "ro" }
            if (dev.isNotBlank() && mnt.isNotBlank()) {
                entries.add(ProcMountEntry(device = dev, mountPoint = mnt, fsType = fs, readOnly = ro))
            }
        }
        return entries
    }

    private suspend fun scanAttachedLoopBackingsRoot(): Map<String, String> {
        val map = HashMap<String, String>()
        if (ensureRootDaemon()) {
            val entries = rootDaemonClient.listDir("/sys/block", includeHidden = false).getOrNull()
            if (entries != null) {
                for (e in entries) {
                    if (!e.name.startsWith("loop")) continue
                    val backing = readSmallRootText("/sys/block/${e.name}/loop/backing_file")
                    if (backing.isBlank()) continue
                    val devBlock = "/dev/block/${e.name}"
                    val devPlain = "/dev/${e.name}"
                    val dev = when {
                        rootDaemonClient.stat(devBlock).getOrNull()?.let { it.exists && it.isBlockDev } == true -> devBlock
                        rootDaemonClient.stat(devPlain).getOrNull()?.let { it.exists && it.isBlockDev } == true -> devPlain
                        else -> devBlock
                    }
                    map.putIfAbsent(backing, dev)
                }
                return map
            }
        }
        val script = """
            for bf in /sys/block/loop*/loop/backing_file; do
              [ -r "${'$'}bf" ] || continue
              b=$(cat "${'$'}bf" 2>/dev/null | head -n 1 | tr -d '\r\n' || true)
              [ -n "${'$'}b" ] || continue
              rest="${'$'}{bf#/sys/block/}"
              lname="${'$'}{rest%%/*}"
              if [ -b "/dev/block/${'$'}lname" ]; then
                printf '%s|%s\n' "${'$'}b" "/dev/block/${'$'}lname"
              else
                printf '%s|%s\n' "${'$'}b" "/dev/${'$'}lname"
              fi
            done
        """.trimIndent()
        val res = runRoot(script, timeoutSec = 8L)
        for (line in res.stdout.lineSequence()) {
            val sep = line.lastIndexOf('|')
            if (sep <= 0 || sep >= line.length - 1) continue
            val backing = line.substring(0, sep).trim()
            val dev = line.substring(sep + 1).trim()
            if (backing.isNotBlank() && dev.startsWith("/dev/")) {
                map.putIfAbsent(backing, dev)
            }
        }
        return map
    }

    private suspend fun probeBlockSizeRoot(devPath: String): Long {
        if (devPath.isBlank()) return 0L
        val base = devPath.substringAfterLast('/')
        if (base.isNotBlank()) {
            val sectors = readSmallRootText("/sys/class/block/$base/size").toLongOrNull() ?: 0L
            if (sectors > 0L) return sectors * 512L
        }
        val out = runRoot("blockdev --getsize64 ${shellQuote(devPath)} 2>/dev/null || echo 0", timeoutSec = 5L)
            .stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        return out.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
    }

    private suspend fun probeBlockFsTypeRoot(devPath: String): String {
        if (devPath.isBlank()) return ""
        val header = readHeaderBytes(devPath, directlyReadable = false, maxBytes = 65_536)
        if (header != null && header.isNotEmpty()) {
            val fromMagic = detectFsFromMagicBytes(header)
            if (fromMagic.isNotBlank()) return fromMagic
        }
        return runRoot("blkid -s TYPE -o value ${shellQuote(devPath)} 2>/dev/null | head -n 1 || true", timeoutSec = 8L)
            .stdout.trim().lineSequence().firstOrNull().orEmpty().trim().lowercase(Locale.ROOT)
    }

    private fun syncDsuActiveMountIfMissing(
        id: String,
        sourcePath: String,
        displayName: String,
        mountPoint: String,
        loopDev: String,
        fsType: String,
        readOnly: Boolean,
        backend: String,
        tempExtractedFile: String? = null,
    ) {
        if (mountPoint.isBlank()) return
        val current = _activeMounts.value
        if (current.any { it.mountPoint == mountPoint || it.id == id }) return
        registerActiveMount(
            ActiveImageMount(
                id = id,
                sourcePath = sourcePath,
                displayName = displayName,
                mountPoint = mountPoint,
                loopDev = loopDev,
                dmName = null,
                fsType = fsType.ifBlank { "auto" },
                readOnly = readOnly,
                backend = backend,
                tempExtractedFile = tempExtractedFile,
            ),
        )
    }

    suspend fun listDsuSlots(): Result<List<DsuSlotUi>> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (caps.mountManagerAvailable && caps.dsuAvailable) {
                val mmSlots = runCatching {
                    val svc = ensureMountManager() ?: return@runCatching null
                    val slots = svc.listDsuSlots()?.toList().orEmpty()
                    slots.map { s ->
                        val slotName = s.slot.orEmpty()
                        val parts = s.partitions?.map { p ->
                            val partName = p.name.orEmpty()
                            val partMnt = p.mountPath.orEmpty()
                            if (partMnt.isNotBlank()) {
                                syncDsuActiveMountIfMissing(
                                    id = "dsu_${sanitizeMountName(slotName)}_${sanitizeMountName(partName)}",
                                    sourcePath = "dsu://$slotName/$partName",
                                    displayName = "DSU $slotName · $partName",
                                    mountPoint = partMnt,
                                    loopDev = p.blockDevice.orEmpty(),
                                    fsType = p.fsType.orEmpty().ifBlank { "auto" },
                                    readOnly = p.readOnly,
                                    backend = "MountManager-DSU",
                                )
                            }
                            DsuPartitionUi(
                                slot = p.slot.orEmpty().ifBlank { slotName },
                                name = partName,
                                mapped = p.mapped,
                                blockDevice = p.blockDevice.orEmpty(),
                                verityDevice = p.verityDevice.orEmpty(),
                                mountPath = partMnt,
                                fsType = p.fsType.orEmpty(),
                                sizeBytes = p.sizeBytes,
                                readOnly = p.readOnly,
                                hasAvbHashtree = p.hasAvbHashtree,
                                inUseByRunningDsu = p.inUseByRunningDsu,
                            )
                        }.orEmpty()
                        val extMounted = s.userdataExternalMounted
                        val extPath = s.userdataExternalPath.orEmpty()
                        if (extMounted && extPath.isNotBlank()) {
                            syncDsuActiveMountIfMissing(
                                id = "dsu_userdata_${sanitizeMountName(slotName)}",
                                sourcePath = "dsu://$slotName/userdata_gsi",
                                displayName = "DSU $slotName · userdata",
                                mountPoint = extPath,
                                loopDev = "",
                                fsType = "fbe",
                                readOnly = true,
                                backend = "MountManager-DSU-Userdata",
                            )
                        }
                        DsuSlotUi(
                            slot = slotName,
                            active = s.active,
                            running = s.running,
                            enabled = s.enabled,
                            partitions = parts,
                            userdataExternalMounted = extMounted,
                            userdataExternalPath = extPath,
                            isRootFallback = false,
                        )
                    }
                }.getOrNull()
                if (!mmSlots.isNullOrEmpty()) {
                    return@runCatching mmSlots
                }
                if (!caps.hasRoot) {
                    return@runCatching mmSlots.orEmpty()
                }
            }

            if (caps.hasRoot) {
                val procMounts = readProcMountEntries()
                val mountByDev = HashMap<String, ProcMountEntry>(procMounts.size * 2)
                val mountByPoint = HashMap<String, ProcMountEntry>(procMounts.size)
                for (m in procMounts) {
                    mountByPoint.putIfAbsent(m.mountPoint, m)
                    for (variant in normalizeLoopDevVariants(m.device)) {
                        mountByDev.putIfAbsent(variant, m)
                    }
                }
                val loopByBacking = scanAttachedLoopBackingsRoot()

                suspend fun resolveMountedEntry(
                    slot: String,
                    partName: String,
                    devCandidates: List<String>,
                    hintMountPath: String,
                ): ProcMountEntry? {
                    if (hintMountPath.isNotBlank()) {
                        mountByPoint[hintMountPath]?.let { return it }
                    }
                    for (dev in devCandidates) {
                        for (v in normalizeLoopDevVariants(dev)) {
                            mountByDev[v]?.let { return it }
                        }
                    }
                    val slotMnt = "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partName)}"
                    mountByPoint[slotMnt]?.let { return it }
                    val legacyMnt = "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(partName)}"
                    mountByPoint[legacyMnt]?.let { return it }
                    val tracked = rootDsuMountMap[dsuKey(slot, partName)].orEmpty()
                    if (tracked.isNotBlank()) {
                        mountByPoint[tracked]?.let { return it }
                    }
                    return null
                }

                // Path A: Persistent root daemon fast discovery
                if (ensureRootDaemon()) {
                    val rpc = rootDaemonClient.listDsu()
                    val daemonDsu = rpc.getOrNull()
                    if (daemonDsu != null && daemonDsu.isNotEmpty()) {
                        val activeSlot = readSmallRootText("/metadata/gsi/dsu/active")
                        val bootedSlot = readSmallRootText("/metadata/gsi/dsu/booted")
                        val bySlot = LinkedHashMap<String, LinkedHashMap<String, DsuPartitionUi>>()

                        for (d in daemonDsu) {
                            val hasSlotPrefix = d.name.contains('/')
                            val slot = if (hasSlotPrefix) {
                                d.name.substringBefore('/').ifBlank { activeSlot.ifBlank { "dsu" } }
                            } else {
                                activeSlot.ifBlank { "gsi" }
                            }
                            val partName = if (hasSlotPrefix) {
                                d.name.substringAfter('/')
                            } else {
                                d.name
                            }
                            if (partName.isBlank()) continue
                            val key = dsuKey(slot, partName)
                            val isBlockDev = d.devicePath.startsWith("/dev/")
                            val slotMap = bySlot.getOrPut(slot) { LinkedHashMap() }
                            val existing = slotMap[partName]

                            if (isBlockDev) {
                                val devPath = d.devicePath.ifBlank { "/dev/block/mapper/$partName" }
                                val realDev = d.realPath.ifBlank { devPath }
                                val mountEntry = resolveMountedEntry(
                                    slot = slot,
                                    partName = partName,
                                    devCandidates = listOf(realDev, devPath),
                                    hintMountPath = d.mountPoint,
                                )
                                val mnt = mountEntry?.mountPoint.orEmpty()
                                if (mnt.isNotBlank()) {
                                    rootDsuMountMap[key] = mnt
                                } else {
                                    rootDsuMountMap.remove(key)
                                }
                                val resolvedSize = when {
                                    d.sizeBytes > 0L -> d.sizeBytes
                                    existing != null && existing.sizeBytes > 0L -> existing.sizeBytes
                                    else -> probeBlockSizeRoot(realDev)
                                }
                                val resolvedFs = (mountEntry?.fsType?.takeIf { it.isNotBlank() }
                                    ?: d.fsType.ifBlank { existing?.fsType.orEmpty() })
                                    .ifBlank { probeBlockFsTypeRoot(realDev) }
                                val isRo = mountEntry?.readOnly ?: d.readOnly
                                if (mnt.isNotBlank() && mnt != "/") {
                                    syncDsuActiveMountIfMissing(
                                        id = "dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partName)}",
                                        sourcePath = devPath,
                                        displayName = "DSU $slot · $partName",
                                        mountPoint = mnt,
                                        loopDev = if (devPath.contains("loop")) devPath else "",
                                        fsType = resolvedFs,
                                        readOnly = isRo,
                                        backend = "Root-DSU",
                                    )
                                }
                                slotMap[partName] = DsuPartitionUi(
                                    slot = slot,
                                    name = partName,
                                    mapped = true,
                                    blockDevice = devPath,
                                    verityDevice = "",
                                    mountPath = mnt,
                                    fsType = resolvedFs,
                                    sizeBytes = resolvedSize,
                                    readOnly = isRo,
                                    hasAvbHashtree = false,
                                    inUseByRunningDsu = slot.isNotBlank() && slot == bootedSlot && mnt == "/",
                                )
                            } else {
                                // Backing image file on disk (/data/gsi/dsu/<slot>/<part>)
                                val backingPath = d.devicePath.ifBlank { d.realPath }
                                if (backingPath.isNotBlank()) {
                                    rootDsuBackingMap[key] = backingPath
                                }
                                if (existing != null && existing.mapped) continue

                                val trackedFromMap = rootDsuLoopMap[key]?.takeIf { isDsuDeviceAttachedRoot(it) }
                                val trackedFromSys = trackedFromMap
                                    ?: loopByBacking[backingPath]
                                    ?: loopByBacking[d.realPath]
                                    ?: rootDsuTempRawMap[key]?.let { loopByBacking[it] }
                                val trackedLoop = trackedFromSys?.takeIf { isDsuDeviceAttachedRoot(it) }
                                if (trackedLoop != null) {
                                    rootDsuLoopMap[key] = trackedLoop
                                } else {
                                    rootDsuLoopMap.remove(key)
                                }

                                val mountEntry = resolveMountedEntry(
                                    slot = slot,
                                    partName = partName,
                                    devCandidates = listOfNotNull(trackedLoop),
                                    hintMountPath = d.mountPoint,
                                )
                                val mnt = mountEntry?.mountPoint.orEmpty()
                                val effectiveLoop = trackedLoop
                                    ?: mountEntry?.device?.takeIf { it.startsWith("/dev/") && isDsuDeviceAttachedRoot(it) }
                                if (effectiveLoop != null) {
                                    rootDsuLoopMap[key] = effectiveLoop
                                }
                                if (mnt.isNotBlank()) {
                                    rootDsuMountMap[key] = mnt
                                } else {
                                    rootDsuMountMap.remove(key)
                                }

                                var resolvedSize = d.sizeBytes.coerceAtLeast(0L)
                                if (effectiveLoop != null && (resolvedSize <= 0L || rootDsuTempRawMap.containsKey(key))) {
                                    val probedSz = probeBlockSizeRoot(effectiveLoop)
                                    if (probedSz > 0L) resolvedSize = probedSz
                                }
                                var resolvedFs = mountEntry?.fsType?.takeIf { it.isNotBlank() }
                                    ?: d.fsType
                                if (effectiveLoop != null && resolvedFs.isBlank()) {
                                    resolvedFs = probeBlockFsTypeRoot(effectiveLoop)
                                }
                                val isRo = mountEntry?.readOnly ?: d.readOnly
                                if (mnt.isNotBlank()) {
                                    syncDsuActiveMountIfMissing(
                                        id = "dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partName)}",
                                        sourcePath = backingPath.ifBlank { effectiveLoop.orEmpty() },
                                        displayName = "DSU $slot · $partName",
                                        mountPoint = mnt,
                                        loopDev = effectiveLoop?.takeIf { it.contains("loop") }.orEmpty(),
                                        fsType = resolvedFs,
                                        readOnly = isRo,
                                        backend = "Root-DSU",
                                        tempExtractedFile = rootDsuTempRawMap[key],
                                    )
                                }

                                slotMap[partName] = DsuPartitionUi(
                                    slot = slot,
                                    name = partName,
                                    mapped = effectiveLoop != null,
                                    blockDevice = effectiveLoop.orEmpty(),
                                    verityDevice = "",
                                    mountPath = mnt,
                                    fsType = resolvedFs,
                                    sizeBytes = resolvedSize,
                                    readOnly = isRo,
                                    hasAvbHashtree = false,
                                    inUseByRunningDsu = false,
                                )
                            }
                        }

                        if (bySlot.isNotEmpty()) {
                            return@runCatching bySlot.entries.map { (slotName, partMap) ->
                                val parts = partMap.values.sortedBy { it.name.lowercase(Locale.ROOT) }
                                val mountedUserdata = parts.firstOrNull {
                                    isUserdataPartitionName(it.name) && it.mountPath.isNotBlank()
                                }
                                DsuSlotUi(
                                    slot = slotName,
                                    active = slotName == activeSlot || (activeSlot.isBlank() && bySlot.size == 1),
                                    running = slotName.isNotBlank() && slotName == bootedSlot,
                                    enabled = true,
                                    partitions = parts,
                                    userdataExternalMounted = mountedUserdata != null,
                                    userdataExternalPath = mountedUserdata?.mountPath.orEmpty(),
                                    isRootFallback = true,
                                )
                            }
                        }
                    } else if (rpc.exceptionOrNull() is CancellationException) {
                        throw rpc.exceptionOrNull()!!
                    }
                }

                // Path B: Upgraded single-round-trip shell fallback scanning /metadata/gsi/dsu,
                // /data/gsi/dsu/<slot>/*, /dev/block/mapper/*_gsi*, and /proc/mounts
                val script = """
                    ACTIVE=$(cat /metadata/gsi/dsu/active 2>/dev/null | tr -d ' \t\r\n' || true)
                    BOOTED=$(cat /metadata/gsi/dsu/booted 2>/dev/null | tr -d ' \t\r\n' || true)
                    printf 'META|%s|%s\n' "${'$'}ACTIVE" "${'$'}BOOTED"
                    for dev in /dev/block/mapper/*_gsi*; do
                      [ -e "${'$'}dev" ] || continue
                      n="${'$'}{dev##*/}"
                      real=$(readlink -f "${'$'}dev" 2>/dev/null || echo "${'$'}dev")
                      base="${'$'}{real##*/}"
                      sz="B0"
                      if [ -r "/sys/class/block/${'$'}base/size" ] && read sec < "/sys/class/block/${'$'}base/size" 2>/dev/null; then
                        sz="S${'$'}sec"
                      else
                        sz="B$(blockdev --getsize64 "${'$'}real" 2>/dev/null || echo 0)"
                      fi
                      fs=$(blkid -s TYPE -o value "${'$'}real" 2>/dev/null | head -n 1 | tr -d ' \t\r\n' || true)
                      printf 'M|%s|%s|%s|%s|%s\n' "${'$'}n" "${'$'}dev" "${'$'}real" "${'$'}sz" "${'$'}fs"
                    done
                    if [ -d /data/gsi/dsu ]; then
                      for sdir in /data/gsi/dsu/*; do
                        [ -d "${'$'}sdir" ] || continue
                        slot="${'$'}{sdir##*/}"
                        for f in "${'$'}sdir"/*; do
                          [ -f "${'$'}f" ] || continue
                          fname="${'$'}{f##*/}"
                          case "${'$'}fname" in
                            *.pb|*.txt|*.json|install_status*|metadata*) continue ;;
                          esac
                          sz=$(stat -c '%s' "${'$'}f" 2>/dev/null || echo 0)
                          [ "${'$'}{sz:-0}" -lt 1048576 ] 2>/dev/null && continue
                          printf 'F|%s|%s|%s|B%s\n' "${'$'}slot" "${'$'}fname" "${'$'}f" "${'$'}sz"
                        done
                      done
                    fi
                    if [ -d /metadata/gsi/dsu ]; then
                      for mdir in /metadata/gsi/dsu/*; do
                        [ -d "${'$'}mdir" ] || continue
                        printf 'S|%s\n' "${'$'}{mdir##*/}"
                      done
                    fi
                """.trimIndent()
                val res = runRoot(script, timeoutSec = 15L)

                var activeSlot = ""
                var bootedSlot = ""
                val mappedRows = ArrayList<Array<String>>()
                val fileRows = ArrayList<Array<String>>()

                for (line in res.stdout.lineSequence()) {
                    when {
                        line.startsWith("META|") -> {
                            val cols = line.split('|')
                            activeSlot = cols.getOrNull(1).orEmpty().trim()
                            bootedSlot = cols.getOrNull(2).orEmpty().trim()
                        }
                        line.startsWith("M|") -> {
                            val cols = line.split('|')
                            if (cols.size >= 6) {
                                mappedRows.add(arrayOf(cols[1], cols[2], cols[3], cols[4], cols[5]))
                            }
                        }
                        line.startsWith("F|") -> {
                            val cols = line.split('|')
                            if (cols.size >= 5) {
                                fileRows.add(arrayOf(cols[1], cols[2], cols[3], cols[4]))
                            }
                        }
                    }
                }

                fun parseRawSize(rawSize: String): Long {
                    val trimmed = rawSize.trim()
                    return when {
                        trimmed.startsWith("S") -> (trimmed.substring(1).trim().toLongOrNull() ?: 0L) * 512L
                        trimmed.startsWith("B") -> trimmed.substring(1).trim().toLongOrNull() ?: 0L
                        else -> trimmed.toLongOrNull() ?: 0L
                    }
                }

                val bySlot = LinkedHashMap<String, LinkedHashMap<String, DsuPartitionUi>>()
                val defaultSlot = activeSlot.ifBlank { "gsi" }

                for (row in mappedRows) {
                    val name = row[0]
                    val blockDev = row[1]
                    val realDev = row[2]
                    val size = parseRawSize(row[3])
                    val fs = row[4].trim()
                    val key = dsuKey(defaultSlot, name)
                    val mountEntry = resolveMountedEntry(
                        slot = defaultSlot,
                        partName = name,
                        devCandidates = listOf(realDev, blockDev),
                        hintMountPath = "",
                    )
                    val mnt = mountEntry?.mountPoint.orEmpty()
                    if (mnt.isNotBlank()) {
                        rootDsuMountMap[key] = mnt
                    } else {
                        rootDsuMountMap.remove(key)
                    }
                    val resolvedFs = (mountEntry?.fsType?.takeIf { it.isNotBlank() } ?: fs)
                        .ifBlank { probeBlockFsTypeRoot(realDev) }
                    val isRo = mountEntry?.readOnly ?: true
                    if (mnt.isNotBlank() && mnt != "/") {
                        syncDsuActiveMountIfMissing(
                            id = "dsu_${sanitizeMountName(defaultSlot)}_${sanitizeMountName(name)}",
                            sourcePath = blockDev,
                            displayName = "DSU $defaultSlot · $name",
                            mountPoint = mnt,
                            loopDev = if (blockDev.contains("loop")) blockDev else "",
                            fsType = resolvedFs,
                            readOnly = isRo,
                            backend = "Root-DSU",
                        )
                    }
                    val slotMap = bySlot.getOrPut(defaultSlot) { LinkedHashMap() }
                    slotMap[name] = DsuPartitionUi(
                        slot = defaultSlot,
                        name = name,
                        mapped = true,
                        blockDevice = blockDev,
                        verityDevice = "",
                        mountPath = mnt,
                        fsType = resolvedFs,
                        sizeBytes = if (size > 0L) size else probeBlockSizeRoot(realDev),
                        readOnly = isRo,
                        hasAvbHashtree = false,
                        inUseByRunningDsu = defaultSlot == bootedSlot && mnt == "/",
                    )
                }

                for (row in fileRows) {
                    val slot = row[0].ifBlank { "dsu" }
                    val rawName = row[1]
                    val partName = if (rawName.endsWith(".img") && rawName.length > 4) {
                        rawName.removeSuffix(".img")
                    } else {
                        rawName
                    }
                    val backingPath = row[2]
                    var size = parseRawSize(row[3])
                    if (partName.isBlank()) continue
                    val key = dsuKey(slot, partName)
                    rootDsuBackingMap[key] = backingPath
                    val slotMap = bySlot.getOrPut(slot) { LinkedHashMap() }
                    val existing = slotMap[partName]
                    if (existing != null && existing.mapped) continue

                    val trackedFromMap = rootDsuLoopMap[key]?.takeIf { isDsuDeviceAttachedRoot(it) }
                    val trackedFromSys = trackedFromMap
                        ?: loopByBacking[backingPath]
                        ?: rootDsuTempRawMap[key]?.let { loopByBacking[it] }
                    val trackedLoop = trackedFromSys?.takeIf { isDsuDeviceAttachedRoot(it) }
                    if (trackedLoop != null) {
                        rootDsuLoopMap[key] = trackedLoop
                    } else {
                        rootDsuLoopMap.remove(key)
                    }
                    val mountEntry = resolveMountedEntry(
                        slot = slot,
                        partName = partName,
                        devCandidates = listOfNotNull(trackedLoop),
                        hintMountPath = "",
                    )
                    val mnt = mountEntry?.mountPoint.orEmpty()
                    val effectiveLoop = trackedLoop
                        ?: mountEntry?.device?.takeIf { it.startsWith("/dev/") && isDsuDeviceAttachedRoot(it) }
                    if (effectiveLoop != null) {
                        rootDsuLoopMap[key] = effectiveLoop
                    }
                    if (mnt.isNotBlank()) {
                        rootDsuMountMap[key] = mnt
                    } else {
                        rootDsuMountMap.remove(key)
                    }
                    if (effectiveLoop != null && (size <= 0L || rootDsuTempRawMap.containsKey(key))) {
                        val probedSz = probeBlockSizeRoot(effectiveLoop)
                        if (probedSz > 0L) size = probedSz
                    }
                    val resolvedFs = mountEntry?.fsType?.takeIf { it.isNotBlank() }
                        ?: if (effectiveLoop != null) probeBlockFsTypeRoot(effectiveLoop) else ""
                    val isRo = mountEntry?.readOnly ?: true
                    if (mnt.isNotBlank()) {
                        syncDsuActiveMountIfMissing(
                            id = "dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partName)}",
                            sourcePath = backingPath,
                            displayName = "DSU $slot · $partName",
                            mountPoint = mnt,
                            loopDev = effectiveLoop?.takeIf { it.contains("loop") }.orEmpty(),
                            fsType = resolvedFs,
                            readOnly = isRo,
                            backend = "Root-DSU",
                            tempExtractedFile = rootDsuTempRawMap[key],
                        )
                    }
                    slotMap[partName] = DsuPartitionUi(
                        slot = slot,
                        name = partName,
                        mapped = effectiveLoop != null,
                        blockDevice = effectiveLoop.orEmpty(),
                        verityDevice = "",
                        mountPath = mnt,
                        fsType = resolvedFs,
                        sizeBytes = size,
                        readOnly = isRo,
                        hasAvbHashtree = false,
                        inUseByRunningDsu = false,
                    )
                }

                return@runCatching bySlot.entries.map { (slotName, partMap) ->
                    val parts = partMap.values.sortedBy { it.name.lowercase(Locale.ROOT) }
                    val mountedUserdata = parts.firstOrNull {
                        isUserdataPartitionName(it.name) && it.mountPath.isNotBlank()
                    }
                    DsuSlotUi(
                        slot = slotName,
                        active = slotName == activeSlot || (activeSlot.isBlank() && bySlot.size == 1),
                        running = slotName.isNotBlank() && slotName == bootedSlot,
                        enabled = true,
                        partitions = parts,
                        userdataExternalMounted = mountedUserdata != null,
                        userdataExternalPath = mountedUserdata?.mountPath.orEmpty(),
                        isRootFallback = true,
                    )
                }
            }
            emptyList()
        }
    }

    private suspend fun findDsuBackingImageRoot(slot: String, partitionName: String): String? {
        val key = dsuKey(slot, partitionName)
        val cached = rootDsuBackingMap[key]
        val candidates = LinkedHashSet<String>()
        if (!cached.isNullOrBlank()) candidates.add(cached)
        if (partitionName.startsWith("/")) candidates.add(partitionName)
        if (slot.isNotBlank()) {
            candidates.add("/data/gsi/dsu/$slot/$partitionName")
            candidates.add("/data/gsi/dsu/$slot/$partitionName.img")
            if (partitionName.endsWith("_gsi")) {
                val stem = partitionName.removeSuffix("_gsi")
                candidates.add("/data/gsi/dsu/$slot/$stem")
                candidates.add("/data/gsi/dsu/$slot/$stem.img")
            }
        }
        if (ensureRootDaemon()) {
            for (cand in candidates) {
                val st = rootDaemonClient.stat(cand).getOrNull()
                if (st != null && st.exists && !st.isDir) {
                    rootDsuBackingMap[key] = cand
                    return cand
                }
            }
        } else {
            val probe = candidates.joinToString("\n") { c ->
                "if [ -f ${shellQuote(c)} ]; then printf '%s\\n' ${shellQuote(c)}; exit 0; fi"
            }
            val res = runRoot(probe, timeoutSec = 10L)
            val found = res.stdout.trim().lineSequence().firstOrNull()?.trim().orEmpty()
            if (found.isNotEmpty()) {
                rootDsuBackingMap[key] = found
                return found
            }
        }
        return null
    }

    private suspend fun mapDsuPartitionRoot(
        slot: String,
        partitionName: String,
        readOnly: Boolean,
    ): String {
        val key = dsuKey(slot, partitionName)
        rootDsuLoopMap[key]?.let { existing ->
            if (isDsuDeviceAttachedRoot(existing)) return existing
            rootDsuLoopMap.remove(key)
        }

        // 1. Check already-mapped device-mapper nodes
        val mapperCandidates = buildList {
            add("/dev/block/mapper/$partitionName")
            if (!partitionName.endsWith("_gsi")) {
                add("/dev/block/mapper/${partitionName}_gsi")
            }
        }
        for (dmDev in mapperCandidates) {
            if (isBlockDevPresentRoot(dmDev)) {
                rootDsuLoopMap[key] = dmDev
                return dmDev
            }
        }

        // 2. Locate backing image file under /data/gsi/dsu/<slot>/
        val backingPath = findDsuBackingImageRoot(slot, partitionName)
            ?: throw IllegalStateException("DSU backing image not found for $slot/$partitionName")

        // 3. Transparently unsparse if backing file is Android sparse (0xED26FF3A)
        var loopSource = backingPath
        var createdRawTemp: File? = null
        val directReadable = runCatching {
            val f = File(backingPath)
            f.exists() && f.isFile && f.canRead()
        }.getOrDefault(false)

        if (isAndroidSparseImage(backingPath, directReadable)) {
            val rawDir = File(context.cacheDir, "dsu_raw").apply { mkdirs() }
            val rawTemp = File(
                rawDir,
                "dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}_${UUID.randomUUID().toString().take(8)}.raw",
            )
            createdRawTemp = rawTemp
            try {
                var daemonOk = false
                if (ensureRootDaemon()) {
                    val myUid = Process.myUid()
                    val rpc = rootDaemonClient.unsparseImage(
                        srcPath = backingPath,
                        dstPath = rawTemp.absolutePath,
                        chmodMode = 0x1A4,
                        chownUid = myUid,
                        chownGid = myUid,
                    )
                    if (rpc.isSuccess) {
                        daemonOk = true
                    } else {
                        val err = rpc.exceptionOrNull()
                        deleteTempFileBestEffort(rawTemp.absolutePath)
                        if (err is CancellationException) throw err
                        if (!directReadable) {
                            throw err ?: IllegalStateException("Failed to unsparse DSU image $backingPath")
                        }
                    }
                }
                if (!daemonOk) {
                    if (!directReadable) {
                        throw SecurityException("Root daemon required to unsparse $backingPath")
                    }
                    unsparseFileKotlin(File(backingPath), rawTemp)
                }
                loopSource = rawTemp.absolutePath
            } catch (t: Throwable) {
                deleteTempFileBestEffort(rawTemp.absolutePath)
                throw t
            }
        }

        // 4. Attach loop device via native rootd ioctl (with lower-FS + losetup fallback)
        val loopDev = try {
            attachRootLoop(
                filePath = loopSource,
                offsetBytes = 0L,
                sizeLimitBytes = 0L,
                readOnly = readOnly,
            )
        } catch (t: Throwable) {
            createdRawTemp?.let { deleteTempFileBestEffort(it.absolutePath) }
            throw t
        }

        rootDsuLoopMap[key] = loopDev
        if (createdRawTemp != null) {
            rootDsuTempRawMap[key] = createdRawTemp.absolutePath
        }
        return loopDev
    }

    private fun removeDsuFromActiveMounts(slot: String, partitionName: String, mountPath: String) {
        val id = "dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}"
        val userdataId = "dsu_userdata_${sanitizeMountName(slot)}"
        val isUserdata = isUserdataPartitionName(partitionName)
        val legacyMnt = "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(partitionName)}"
        val slotMnt = "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}"
        _activeMounts.value = _activeMounts.value.filterNot { m ->
            m.id == id ||
                (isUserdata && m.id == userdataId) ||
                (mountPath.isNotBlank() && m.mountPoint == mountPath) ||
                m.mountPoint == slotMnt ||
                m.mountPoint == legacyMnt
        }
    }

    suspend fun mapDsuPartition(
        slot: String,
        partitionName: String,
        enableVerity: Boolean = false,
        readOnly: Boolean = true,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val caps = _capabilities.value
            if (caps.mountManagerAvailable && caps.dsuAvailable) {
                val svc = ensureMountManager()
                if (svc != null) {
                    val mmAttempt = runCatching {
                        svc.mapDsuPartition(slot, partitionName, enableVerity, readOnly)
                    }
                    if (mmAttempt.isSuccess) return@runCatching
                    if (!caps.hasRoot) throw mmAttempt.exceptionOrNull()!!
                } else if (!caps.hasRoot) {
                    throw IllegalStateException("MountManagerService unavailable")
                }
            }
            if (caps.hasRoot) {
                mapDsuPartitionRoot(slot, partitionName, readOnly)
                return@runCatching
            }
            throw IllegalStateException("MountManager or Root required")
        }
    }

    suspend fun unmapDsuPartition(slot: String, partitionName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val caps = _capabilities.value
                if (caps.mountManagerAvailable && caps.dsuAvailable) {
                    val svc = ensureMountManager()
                    if (svc != null) {
                        val mmAttempt = runCatching {
                            runCatching { svc.unmountDsuPartition(slot, partitionName) }
                            svc.unmapDsuPartition(slot, partitionName)
                        }
                        if (mmAttempt.isSuccess) {
                            removeDsuFromActiveMounts(slot, partitionName, "")
                            return@runCatching
                        }
                        if (!caps.hasRoot) throw mmAttempt.exceptionOrNull()!!
                    } else if (!caps.hasRoot) {
                        throw IllegalStateException("MountManagerService unavailable")
                    }
                }
                if (caps.hasRoot) {
                    val key = dsuKey(slot, partitionName)
                    val trackedMnt = rootDsuMountMap.remove(key).orEmpty()
                    val mntCandidates = LinkedHashSet<String>().apply {
                        if (trackedMnt.isNotBlank()) add(trackedMnt)
                        add("$MOUNT_BASE_DIR/dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}")
                        add("$MOUNT_BASE_DIR/dsu_${sanitizeMountName(partitionName)}")
                    }
                    val loopDev = rootDsuLoopMap.remove(key)
                    val cmds = buildString {
                        for (m in mntCandidates) {
                            val qm = shellQuote(m)
                            append("(umount $qm 2>/dev/null || umount -f $qm 2>/dev/null || umount -l $qm 2>/dev/null || true); rmdir $qm 2>/dev/null || true; ")
                        }
                        append("true")
                    }
                    runRoot(cmds, timeoutSec = 20L)
                    if (!loopDev.isNullOrBlank() && loopDev.contains("loop")) {
                        detachRootLoop(loopDev)
                    }
                    rootDsuTempRawMap.remove(key)?.let { tmp ->
                        deleteTempFileBestEffort(tmp)
                    }
                    removeDsuFromActiveMounts(slot, partitionName, trackedMnt)
                    return@runCatching
                }
                throw IllegalStateException("MountManager or Root required")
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
                val svc = ensureMountManager()
                if (svc != null) {
                    val mmAttempt = runCatching {
                        try {
                            svc.mountDsuPartition(slot, partitionName, fsType, readOnly).orEmpty()
                        } catch (firstErr: Throwable) {
                            val msg = (firstErr.message ?: firstErr.toString()).lowercase(Locale.ROOT)
                            val needsMap = msg.contains("not mapped") ||
                                msg.contains("unmapped") ||
                                msg.contains("enoent") ||
                                msg.contains("no such file") ||
                                msg.contains("not found")
                            if (needsMap) {
                                svc.mapDsuPartition(slot, partitionName, false, readOnly)
                                svc.mountDsuPartition(slot, partitionName, fsType, readOnly).orEmpty()
                            } else {
                                throw firstErr
                            }
                        }
                    }
                    if (mmAttempt.isSuccess) {
                        val mntPath = mmAttempt.getOrThrow()
                        if (mntPath.isNotBlank()) {
                            registerActiveMount(
                                ActiveImageMount(
                                    id = "dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}",
                                    sourcePath = "dsu://$slot/$partitionName",
                                    displayName = "DSU $slot · $partitionName",
                                    mountPoint = mntPath,
                                    loopDev = "",
                                    dmName = null,
                                    fsType = fsType.ifBlank { "auto" },
                                    readOnly = readOnly,
                                    backend = "MountManager-DSU",
                                ),
                            )
                        }
                        return@runCatching mntPath
                    }
                    if (!caps.hasRoot) throw mmAttempt.exceptionOrNull()!!
                } else if (!caps.hasRoot) {
                    throw IllegalStateException("MountManagerService unavailable")
                }
            }
            if (caps.hasRoot) {
                val key = dsuKey(slot, partitionName)
                val dev = mapDsuPartitionRoot(slot, partitionName, readOnly)
                val mnt = "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}"
                val mountAttempt = mountBlockDeviceAt(
                    blockDev = dev,
                    mountPoint = mnt,
                    readOnly = readOnly,
                    fsTypeHint = fsType,
                    isIso = false,
                )
                if (mountAttempt.isFailure) {
                    val err = mountAttempt.exceptionOrNull()!!
                    if (isUserdataPartitionName(partitionName)) {
                        val probedFs = probeBlockFsTypeRoot(dev)
                        val msg = (err.message ?: err.toString()).lowercase(Locale.ROOT)
                        val looksEncrypted = (probedFs != "ext4" && probedFs != "f2fs") ||
                            msg.contains("invalid argument") ||
                            msg.contains("einval") ||
                            msg.contains("wrong fs") ||
                            msg.contains("bad superblock") ||
                            msg.contains("mount failed")
                        if (looksEncrypted) {
                            throw IllegalStateException(
                                "DSU userdata_gsi is FBE/metadata encrypted; open AviumMountManager or use system-signed AviumFiles to decrypt & mount as external storage",
                            )
                        }
                    }
                    throw err
                }
                val mountedFs = mountAttempt.getOrThrow()
                rootDsuMountMap[key] = mnt
                registerActiveMount(
                    ActiveImageMount(
                        id = "dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}",
                        sourcePath = rootDsuBackingMap[key] ?: dev,
                        displayName = "DSU $slot · $partitionName",
                        mountPoint = mnt,
                        loopDev = if (dev.contains("loop")) dev else "",
                        dmName = null,
                        fsType = mountedFs,
                        readOnly = readOnly,
                        backend = "Root-DSU",
                        tempExtractedFile = rootDsuTempRawMap[key],
                    ),
                )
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
                val svc = ensureMountManager()
                if (svc != null) {
                    val mmAttempt = runCatching { svc.unmountDsuPartition(slot, partitionName) }
                    if (mmAttempt.isSuccess) {
                        removeDsuFromActiveMounts(slot, partitionName, mountPath)
                        return@runCatching
                    }
                    if (!caps.hasRoot) throw mmAttempt.exceptionOrNull()!!
                } else if (!caps.hasRoot) {
                    throw IllegalStateException("MountManagerService unavailable")
                }
            }
            if (caps.hasRoot) {
                val key = dsuKey(slot, partitionName)
                val trackedMnt = rootDsuMountMap.remove(key).orEmpty()
                val targets = LinkedHashSet<String>().apply {
                    if (mountPath.isNotBlank()) add(mountPath)
                    if (trackedMnt.isNotBlank()) add(trackedMnt)
                    add("$MOUNT_BASE_DIR/dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partitionName)}")
                    add("$MOUNT_BASE_DIR/dsu_${sanitizeMountName(partitionName)}")
                }
                val cmd = targets.joinToString("; ") { t ->
                    val qt = shellQuote(t)
                    "(umount $qt 2>/dev/null || umount -f $qt 2>/dev/null || umount -l $qt 2>/dev/null || true); rmdir $qt 2>/dev/null || true"
                }
                runRoot(cmd, timeoutSec = 15L)
                removeDsuFromActiveMounts(slot, partitionName, mountPath.ifBlank { trackedMnt })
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
            val svc = ensureMountManager()
            if (svc != null) {
                val path = svc.mountDsuUserdataAsExternal(slot, userId, secret, readOnly).orEmpty()
                if (path.isNotBlank()) {
                    registerActiveMount(
                        ActiveImageMount(
                            id = "dsu_userdata_${sanitizeMountName(slot)}",
                            sourcePath = "dsu://$slot/userdata_gsi",
                            displayName = "DSU $slot · userdata",
                            mountPoint = path,
                            loopDev = "",
                            dmName = null,
                            fsType = "fbe",
                            readOnly = readOnly,
                            backend = "MountManager-DSU-Userdata",
                        ),
                    )
                }
                return@runCatching path
            }

            // Standalone / Root fallback: if userdata_gsi is unencrypted ext4/f2fs, mount directly!
            val caps = _capabilities.value
            if (caps.hasRoot) {
                val partName = when {
                    findDsuBackingImageRoot(slot, "userdata_gsi") != null -> "userdata_gsi"
                    isBlockDevPresentRoot("/dev/block/mapper/userdata_gsi") -> "userdata_gsi"
                    findDsuBackingImageRoot(slot, "userdata") != null -> "userdata"
                    else -> null
                }
                if (partName != null) {
                    val dev = runCatching { mapDsuPartitionRoot(slot, partName, readOnly) }.getOrNull()
                    if (!dev.isNullOrBlank()) {
                        val probedFs = probeBlockFsTypeRoot(dev)
                        if (probedFs == "ext4" || probedFs == "f2fs") {
                            val mnt = "$MOUNT_BASE_DIR/dsu_${sanitizeMountName(slot)}_${sanitizeMountName(partName)}"
                            val directMount = mountBlockDeviceAt(
                                blockDev = dev,
                                mountPoint = mnt,
                                readOnly = readOnly,
                                fsTypeHint = probedFs,
                                isIso = false,
                            )
                            if (directMount.isSuccess) {
                                val mountedFs = directMount.getOrThrow()
                                val key = dsuKey(slot, partName)
                                rootDsuMountMap[key] = mnt
                                registerActiveMount(
                                    ActiveImageMount(
                                        id = "dsu_userdata_${sanitizeMountName(slot)}",
                                        sourcePath = rootDsuBackingMap[key] ?: dev,
                                        displayName = "DSU $slot · userdata",
                                        mountPoint = mnt,
                                        loopDev = if (dev.contains("loop")) dev else "",
                                        dmName = null,
                                        fsType = mountedFs,
                                        readOnly = readOnly,
                                        backend = "Root-DSU-Userdata",
                                        tempExtractedFile = rootDsuTempRawMap[key],
                                    ),
                                )
                                return@runCatching mnt
                            }
                        }
                    }
                }
            }

            if (!isMountManagerInstalled()) {
                throw IllegalStateException(
                    "AviumMountManager ($MM_PACKAGE) is not installed; decrypting FBE/metadata-encrypted DSU userdata requires AviumMountManager",
                )
            }
            throw IllegalStateException(
                "Cannot bind AviumMountManager ($MM_PACKAGE) — standalone APK lacks platform signature; open AviumMountManager or use system-signed AviumFiles to decrypt & mount encrypted DSU userdata",
            )
        }
    }

    suspend fun unmountDsuUserdataExternal(slot: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val userdataId = "dsu_userdata_${sanitizeMountName(slot)}"
            val svc = ensureMountManager()
            if (svc != null) {
                svc.unmountDsuUserdataExternal(slot)
                _activeMounts.value = _activeMounts.value.filterNot { it.id == userdataId }
                return@runCatching
            }
            if (_capabilities.value.hasRoot) {
                runCatching { unmountDsuPartition(slot, "userdata_gsi") }
                runCatching { unmountDsuPartition(slot, "userdata") }
                _activeMounts.value = _activeMounts.value.filterNot { it.id == userdataId }
                return@runCatching
            }
            throw IllegalStateException("MountManagerService unavailable")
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
                    val resolvedVolDev = resolveVolumeBlockDev(volId)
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
                        blockDevPath = resolvedVolDev,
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
                    isPublicApiFallback = false,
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
                blockDevPath = "",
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
                isPublicApiFallback = true,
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

    private suspend fun resolveBlockMajorMinor(devPath: String): Pair<Int, Int>? {
        val qDev = shellQuote(devPath)
        val out = runRoot(
            "stat -L -c '%t %T' $qDev 2>/dev/null || true",
            timeoutSec = 5L,
        ).stdout.trim()
        val parts = out.split(Regex("\\s+"))
        if (parts.size >= 2) {
            val maj = parts[0].toIntOrNull(16)
            val min = parts[1].toIntOrNull(16)
            if (maj != null && min != null) return maj to min
        }
        return null
    }

    private suspend fun findMountPointForTarget(targetPath: String, isBlockDev: Boolean): String? {
        val mounts = listKernelMounts().getOrDefault(emptyList())
        if (mounts.isEmpty()) return null

        if (isBlockDev) {
            val qTarget = shellQuote(targetPath)
            val probe = runRoot(
                "rp=$(readlink -f $qTarget 2>/dev/null || echo $qTarget); " +
                    "mm=$(stat -L -c '%t %T' $qTarget 2>/dev/null || stat -L -c '%t %T' \"${'$'}rp\" 2>/dev/null || true); " +
                    "printf '%s|%s\\n' \"${'$'}rp\" \"${'$'}mm\"",
                timeoutSec = 8L,
            ).stdout.trim().lineSequence().lastOrNull().orEmpty()
            val probeParts = probe.split('|', limit = 2)
            val realPath = probeParts.getOrNull(0)?.trim().orEmpty().ifBlank { targetPath }
            val mmParts = probeParts.getOrNull(1)?.trim().orEmpty().split(Regex("\\s+"))
            val major = mmParts.getOrNull(0)?.toIntOrNull(16)
            val minor = mmParts.getOrNull(1)?.toIntOrNull(16)

            val exactCandidates = HashSet<String>(6).apply {
                add(targetPath)
                add(realPath)
                if (major != null && minor != null) {
                    add("/dev/block/vold/public:$major,$minor")
                    add("/dev/block/vold/private:$major,$minor")
                }
            }
            for (m in mounts) {
                if (m.source in exactCandidates) {
                    return m.mountPoint
                }
                if (major != null && minor != null &&
                    m.source.startsWith("/dev/block/vold/") &&
                    m.source.endsWith(":$major,$minor")
                ) {
                    return m.mountPoint
                }
            }
            return null
        }

        // Regular .img file: resolve lower storage path and match against mounted loop backing files
        val lowerPath = resolveLowerStoragePath(targetPath)
        val pathCandidates = HashSet<String>(4).apply {
            add(targetPath)
            add(lowerPath)
            runCatching { File(targetPath).canonicalPath }.getOrNull()?.let { add(it) }
            runCatching { File(lowerPath).canonicalPath }.getOrNull()?.let { add(it) }
        }
        for (m in mounts) {
            if (m.loopBackingFile.isNotBlank() && m.loopBackingFile in pathCandidates) {
                return m.mountPoint
            }
        }
        // Double-check /sys/block/loop*/loop/backing_file directly
        val attachedLoops = scanAttachedLoopBackingsRoot()
        val matchingLoopDevs = HashSet<String>()
        for ((backing, loopDev) in attachedLoops) {
            if (backing in pathCandidates) {
                matchingLoopDevs.addAll(normalizeLoopDevVariants(loopDev))
            }
        }
        if (matchingLoopDevs.isNotEmpty()) {
            for (m in mounts) {
                if (m.source in matchingLoopDevs) {
                    return m.mountPoint
                }
            }
        }
        return null
    }

    private suspend fun unmountAllPartitionsOnDisk(diskBlockDev: String) {
        val base = diskBlockDev.substringAfterLast('/')
        val mounts = listKernelMounts().getOrDefault(emptyList())
        if (mounts.isEmpty()) return

        // Gather exact (major, minor) pairs for this disk and all of its child partitions from sysfs
        val devPairsOut = runRoot(
            "for f in /sys/class/block/$base/dev /sys/class/block/$base/${base}*/dev; do " +
                "[ -r \"${'$'}f\" ] && cat \"${'$'}f\" 2>/dev/null; done; true",
            timeoutSec = 8L,
        ).stdout
        val exactMajMin = HashSet<String>()
        for (line in devPairsOut.lineSequence()) {
            val clean = line.trim().replace(':', ',')
            if (clean.contains(',')) exactMajMin.add(clean)
        }
        val diskMajMin = resolveBlockMajorMinor(diskBlockDev)
        val diskMajorPrefix = diskMajMin?.first?.let { "$it," }

        val mountPointsToUnmount = LinkedHashSet<String>()
        for (m in mounts) {
            val src = m.source
            val matchesBlockPrefix = src == diskBlockDev ||
                (src.startsWith("/dev/block/$base") && src.length > "/dev/block/$base".length &&
                    (src["/dev/block/$base".length].isDigit() || src["/dev/block/$base".length] == 'p'))
            val matchesVold = if (src.startsWith("/dev/block/vold/")) {
                val afterColon = src.substringAfter(':', "")
                if (exactMajMin.isNotEmpty()) {
                    afterColon in exactMajMin
                } else {
                    diskMajorPrefix != null && afterColon.startsWith(diskMajorPrefix)
                }
            } else {
                false
            }
            if ((matchesBlockPrefix || matchesVold) && !isProtectedSystemMount(m.mountPoint)) {
                mountPointsToUnmount.add(m.mountPoint)
            }
        }

        if (mountPointsToUnmount.isEmpty()) return
        // Unmount deepest mount points first
        val sorted = mountPointsToUnmount.sortedByDescending { it.length }
        val cmd = sorted.joinToString("; ") { mp ->
            val qm = shellQuote(mp)
            "(umount $qm 2>/dev/null || umount -f $qm 2>/dev/null || umount -l $qm 2>/dev/null || true)"
        }
        runRoot("$cmd; true", timeoutSec = 20L)
    }

    suspend fun deleteExternalPartition(blockDev: String, partNum: Int): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (partNum <= 0) throw IllegalArgumentException("Invalid partition number: $partNum")
                val safeDev = verifyRemovableExternalDisk(blockDev)
                unmountAllPartitionsOnDisk(safeDev)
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
            unmountAllPartitionsOnDisk(safeDev)
            val qDev = shellQuote(safeDev)
            val res = runRoot(
                "sgdisk --zap-all $qDev 2>&1 && sgdisk -o $qDev 2>&1 && (blockdev --rereadpt $qDev 2>/dev/null || true)",
                timeoutSec = 30L,
            )
            if (!res.isSuccess) throw IllegalStateException(res.combinedOutput.ifBlank { "GPT init failed" })
            res.combinedOutput
        }
    }

    suspend fun formatPartitionWithRoot(
        blockDev: String,
        fsType: String,
        label: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (!_capabilities.value.hasRoot) {
                throw SecurityException("Root access required to format partitions")
            }
            val cleanDev = blockDev.trim()
            val partMatch = Regex("^/dev/block/(sd[a-z]+)([0-9]*)$").matchEntire(cleanDev)
                ?: Regex("^/dev/block/(mmcblk[0-9]+)(?:p([0-9]+))?$").matchEntire(cleanDev)
                ?: throw SecurityException("Refusing to format non-removable or unrecognized device: $cleanDev")
            val parentDisk = "/dev/block/${partMatch.groupValues[1]}"
            verifyRemovableExternalDisk(parentDisk)

            // Unmount target partition if currently mounted (including vold mounts)
            findMountPointForTarget(cleanDev, isBlockDev = true)?.let { mnt ->
                if (isProtectedSystemMount(mnt)) {
                    throw SecurityException("Refusing to format protected system mount: $mnt ($cleanDev)")
                }
                val qm = shellQuote(mnt)
                runRoot("(umount $qm 2>/dev/null || umount -f $qm 2>/dev/null || umount -l $qm 2>/dev/null || true)", timeoutSec = 15L)
            }

            val fs = fsType.trim().lowercase(Locale.ROOT)
            val cleanLabel = label.trim().replace(Regex("[\\r\\n\\t/\\\\:*?\"<>|]"), "")
            val qDev = shellQuote(cleanDev)
            val script = when (fs) {
                "exfat" -> {
                    val lbl = cleanLabel.take(15)
                    val qLbl = shellQuote(lbl)
                    if (lbl.isNotEmpty()) {
                        """
                            if command -v mkfs.exfat >/dev/null 2>&1; then
                              mkfs.exfat -L $qLbl $qDev 2>&1 || mkfs.exfat -n $qLbl $qDev 2>&1
                            else
                              echo 'mkfs.exfat not found on this device' >&2
                              exit 127
                            fi
                        """.trimIndent()
                    } else {
                        """
                            if command -v mkfs.exfat >/dev/null 2>&1; then
                              mkfs.exfat $qDev 2>&1
                            else
                              echo 'mkfs.exfat not found on this device' >&2
                              exit 127
                            fi
                        """.trimIndent()
                    }
                }
                "vfat", "fat32", "fat" -> {
                    val lbl = cleanLabel.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_ -]"), "").take(11)
                    val qLbl = shellQuote(lbl)
                    val vfatLblFlag = if (lbl.isNotEmpty()) "-n $qLbl " else ""
                    val msdosLblFlag = if (lbl.isNotEmpty()) "-L $qLbl " else ""
                    """
                        if command -v mkfs.vfat >/dev/null 2>&1; then
                          mkfs.vfat -F 32 $vfatLblFlag$qDev 2>&1
                        elif command -v newfs_msdos >/dev/null 2>&1; then
                          newfs_msdos -F 32 $msdosLblFlag$qDev 2>&1
                        else
                          echo 'mkfs.vfat / newfs_msdos not found on this device' >&2
                          exit 127
                        fi
                    """.trimIndent()
                }
                "ext4" -> {
                    val lbl = cleanLabel.take(16)
                    val qLbl = shellQuote(lbl)
                    val lblFlag = if (lbl.isNotEmpty()) "-L $qLbl " else ""
                    """
                        if command -v mke2fs >/dev/null 2>&1; then
                          mke2fs -t ext4 -F $lblFlag$qDev 2>&1
                        elif command -v mkfs.ext4 >/dev/null 2>&1; then
                          mkfs.ext4 -F $lblFlag$qDev 2>&1
                        else
                          echo 'mke2fs / mkfs.ext4 not found on this device' >&2
                          exit 127
                        fi
                    """.trimIndent()
                }
                "f2fs" -> {
                    val lbl = cleanLabel.take(16)
                    val qLbl = shellQuote(lbl)
                    val lblFlag = if (lbl.isNotEmpty()) "-l $qLbl " else ""
                    """
                        if command -v mkfs.f2fs >/dev/null 2>&1; then
                          mkfs.f2fs -f $lblFlag$qDev 2>&1
                        elif command -v make_f2fs >/dev/null 2>&1; then
                          make_f2fs -f $lblFlag$qDev 2>&1
                        else
                          echo 'mkfs.f2fs / make_f2fs not found on this device' >&2
                          exit 127
                        fi
                    """.trimIndent()
                }
                else -> throw IllegalArgumentException("Unsupported filesystem for format: $fsType")
            }

            val res = runRoot(script, timeoutSec = 180L)
            if (!res.isSuccess) {
                throw IllegalStateException(res.combinedOutput.ifBlank { "Format ($fs) failed on $cleanDev" })
            }
            res.combinedOutput.ifBlank { "Formatted $cleanDev as $fs" }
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
            if (!isBlockDev) {
                val targetFile = File(cleanTarget)
                val directlyReadable = targetFile.exists() && targetFile.isFile && targetFile.canRead()
                if (isAndroidSparseImage(cleanTarget, directlyReadable)) {
                    throw IllegalArgumentException(
                        "Sparse image (.simg) cannot be fsck'd directly; mount or convert to raw image first",
                    )
                }
            }

            var loopDev: String? = null
            val liveMountPoint = findMountPointForTarget(cleanTarget, isBlockDev)
            if (liveMountPoint != null) {
                if (isProtectedSystemMount(liveMountPoint)) {
                    throw SecurityException("Refusing fsck on active system mount: $liveMountPoint ($cleanTarget)")
                }
                if (mode != FsRepairMode.CHECK_ONLY) {
                    throw IllegalStateException(
                        "Target is currently mounted at $liveMountPoint — please unmount it first before repairing",
                    )
                }
            }
            val workTarget = if (isBlockDev) {
                cleanTarget
            } else {
                // Check raw .img directly (resolved to lower-FS path to bypass FUSE) without losetup
                resolveLowerStoragePath(cleanTarget)
            }

            try {
                val qInitial = shellQuote(workTarget)
                var resolvedFs = if (fsType.isBlank() || fsType.equals("auto", true)) {
                    runRoot("blkid -s TYPE -o value $qInitial 2>/dev/null || true", timeoutSec = 10L)
                        .stdout.trim().lineSequence().firstOrNull().orEmpty().trim().lowercase(Locale.ROOT)
                } else {
                    fsType.lowercase(Locale.ROOT)
                }
                if (resolvedFs.isBlank()) {
                    // Fallback: inspect filesystem magic bytes directly (handles stripped toybox blkid)
                    val targetFile = File(cleanTarget)
                    val directRead = !isBlockDev && targetFile.exists() && targetFile.isFile && targetFile.canRead()
                    val headerBytes = readHeaderBytes(
                        filePath = if (directRead) cleanTarget else workTarget,
                        directlyReadable = directRead,
                        maxBytes = 4096,
                    )
                    if (headerBytes != null && headerBytes.isNotEmpty()) {
                        resolvedFs = detectFsFromMagicBytes(headerBytes)
                    }
                }
                if (resolvedFs.isBlank()) {
                    throw IllegalStateException("Unable to detect filesystem type on $cleanTarget; please select FS type manually")
                }

                fun buildFsckScript(fs: String, target: String): String {
                    val qDev = shellQuote(target)
                    return when (fs) {
                        "ext4", "ext3", "ext2" -> {
                            val flags = when (mode) {
                                FsRepairMode.CHECK_ONLY -> "-n -f"
                                FsRepairMode.AUTO_REPAIR -> "-p -f"
                                FsRepairMode.DEEP_REPAIR -> "-y -f"
                            }
                            """
                                if command -v e2fsck >/dev/null 2>&1; then
                                  e2fsck $flags $qDev 2>&1
                                elif command -v fsck.ext4 >/dev/null 2>&1; then
                                  fsck.ext4 $flags $qDev 2>&1
                                else
                                  echo '__AVIUM_MISSING_TOOL__'
                                  exit 127
                                fi
                            """.trimIndent()
                        }
                        "f2fs" -> {
                            val flags = when (mode) {
                                FsRepairMode.CHECK_ONLY -> "--dry-run"
                                FsRepairMode.AUTO_REPAIR -> "-p"
                                FsRepairMode.DEEP_REPAIR -> "-f -a"
                            }
                            """
                                if command -v fsck.f2fs >/dev/null 2>&1; then
                                  fsck.f2fs $flags $qDev 2>&1
                                else
                                  echo '__AVIUM_MISSING_TOOL__'
                                  exit 127
                                fi
                            """.trimIndent()
                        }
                        "exfat" -> {
                            val flags = when (mode) {
                                FsRepairMode.CHECK_ONLY -> "-n"
                                FsRepairMode.AUTO_REPAIR -> "-p"
                                FsRepairMode.DEEP_REPAIR -> "-y"
                            }
                            """
                                if command -v fsck.exfat >/dev/null 2>&1; then
                                  fsck.exfat $flags $qDev 2>&1
                                elif command -v exfatfsck >/dev/null 2>&1; then
                                  exfatfsck $flags $qDev 2>&1
                                else
                                  echo '__AVIUM_MISSING_TOOL__'
                                  exit 127
                                fi
                            """.trimIndent()
                        }
                        "vfat", "fat", "fat32", "fat16", "msdos" -> {
                            val flags = when (mode) {
                                FsRepairMode.CHECK_ONLY -> "-n"
                                FsRepairMode.AUTO_REPAIR -> "-p"
                                FsRepairMode.DEEP_REPAIR -> "-y"
                            }
                            """
                                if command -v fsck_msdos >/dev/null 2>&1; then
                                  fsck_msdos $flags $qDev 2>&1
                                elif command -v fsck.vfat >/dev/null 2>&1; then
                                  fsck.vfat $flags $qDev 2>&1
                                elif command -v dosfsck >/dev/null 2>&1; then
                                  dosfsck $flags $qDev 2>&1
                                else
                                  echo '__AVIUM_MISSING_TOOL__'
                                  exit 127
                                fi
                            """.trimIndent()
                        }
                        "ntfs", "ntfs3" -> when (mode) {
                            FsRepairMode.CHECK_ONLY -> """
                                if command -v fsck.ntfs >/dev/null 2>&1; then
                                  fsck.ntfs -n $qDev 2>&1
                                elif command -v ntfsfix >/dev/null 2>&1; then
                                  ntfsfix -n $qDev 2>&1
                                else
                                  echo '__AVIUM_MISSING_TOOL__'
                                  exit 127
                                fi
                            """.trimIndent()
                            FsRepairMode.AUTO_REPAIR, FsRepairMode.DEEP_REPAIR -> """
                                if command -v fsck.ntfs >/dev/null 2>&1; then
                                  fsck.ntfs -d $qDev 2>&1
                                elif command -v ntfsfix >/dev/null 2>&1; then
                                  ntfsfix $qDev 2>&1
                                else
                                  echo '__AVIUM_MISSING_TOOL__'
                                  exit 127
                                fi
                            """.trimIndent()
                        }
                        "erofs" -> """
                            if command -v fsck.erofs >/dev/null 2>&1; then
                              fsck.erofs $qDev 2>&1
                            else
                              echo '__AVIUM_MISSING_TOOL__'
                              exit 127
                            fi
                        """.trimIndent()
                        else -> throw IllegalArgumentException("Unsupported filesystem for check/repair: $fs")
                    }
                }

                var res = runRoot(buildFsckScript(resolvedFs, workTarget), timeoutSec = 300L)
                if (!isBlockDev && res.exitCode != 0 && !(res.exitCode == 127 && res.stdout.contains("__AVIUM_MISSING_TOOL__"))) {
                    val outLower = res.combinedOutput.lowercase(Locale.ROOT)
                    val needsBlockDev = outLower.contains("not a block special") ||
                        outLower.contains("not a block device") ||
                        outLower.contains("block special device") ||
                        outLower.contains("is not a block") ||
                        outLower.contains("enotblk")
                    if (needsBlockDev) {
                        val dev = attachRootLoop(
                            filePath = workTarget,
                            offsetBytes = 0L,
                            sizeLimitBytes = 0L,
                            readOnly = (mode == FsRepairMode.CHECK_ONLY),
                        )
                        loopDev = dev
                        res = runRoot(buildFsckScript(resolvedFs, dev), timeoutSec = 300L)
                    }
                }
                if (res.exitCode == 127 && res.stdout.contains("__AVIUM_MISSING_TOOL__")) {
                    return@runCatching FsRepairResult(
                        exitCode = 127,
                        fsType = resolvedFs,
                        target = cleanTarget,
                        mode = mode,
                        output = "Missing tool: no fsck binary found for $resolvedFs on this device",
                    )
                }
                FsRepairResult(
                    exitCode = res.exitCode,
                    fsType = resolvedFs,
                    target = cleanTarget,
                    mode = mode,
                    output = res.combinedOutput.ifBlank { "(exit code ${res.exitCode})" },
                )
            } finally {
                loopDev?.let { dev ->
                    detachRootLoop(dev)
                }
            }
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private suspend fun resolveVolumeBlockDev(volId: String): String {
        val rawMajMin = when {
            volId.startsWith("public:") -> volId.removePrefix("public:")
            volId.startsWith("private:") -> volId.removePrefix("private:")
            else -> return ""
        }
        val parts = rawMajMin.split(',')
        if (parts.size != 2 || parts[0].toIntOrNull() == null || parts[1].toIntOrNull() == null) {
            return ""
        }
        val majMin = "${parts[0]}:${parts[1]}"
        val sysNode = "/sys/dev/block/$majMin"
        val directName = runCatching { File(sysNode).canonicalFile.name }.getOrNull()
        if (!directName.isNullOrBlank() && directName != majMin) {
            return "/dev/block/$directName"
        }
        if (_capabilities.value.hasRoot) {
            if (ensureRootDaemon()) {
                val rp = rootDaemonClient.stat(sysNode).getOrNull()?.realPath.orEmpty()
                val base = rp.trimEnd('/').substringAfterLast('/')
                if (base.isNotBlank() && base != majMin) {
                    return "/dev/block/$base"
                }
            }
            val resolved = runRoot("readlink -f ${shellQuote(sysNode)} 2>/dev/null || true", timeoutSec = 5L)
                .stdout.trim().trimEnd('/').substringAfterLast('/')
            if (resolved.isNotBlank() && resolved != majMin) {
                return "/dev/block/$resolved"
            }
        }
        return ""
    }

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
        const val MOUNT_BASE_DIR = "/data/local/tmp/avium_mounts"

        private const val SPARSE_HEADER_MAGIC = 0xED26FF3A.toInt()
        private const val SPARSE_CHUNK_RAW = 0xCAC1
        private const val SPARSE_CHUNK_FILL = 0xCAC2
        private const val SPARSE_CHUNK_DONT_CARE = 0xCAC3
        private const val SPARSE_CHUNK_CRC32 = 0xCAC4
        private const val LP_METADATA_GEOMETRY_MAGIC = 0x616C4467
        private const val EROFS_SUPER_MAGIC = 0xE0F5E1E2.toInt()
        private const val F2FS_SUPER_MAGIC = 0xF2F52010.toInt()
        private const val EXT_SUPER_MAGIC = 0xEF53
        private const val SQUASHFS_MAGIC = 0x73717368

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
