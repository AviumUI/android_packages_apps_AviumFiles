// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0

package org.avium.files.data

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Process
import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile

data class RootDaemonInfo(
    val connected: Boolean = false,
    val pid: Int = 0,
    val version: Int = 0,
    val selinuxContext: String = "",
    val startTimeMs: Long = 0L,
)

data class RootDirEntry(
    val name: String,
    val isDir: Boolean,
    val isSymlink: Boolean,
    val symlinkTargetIsDir: Boolean,
    val size: Long,
    val mtimeSec: Long,
    val mode: Int,
    val uid: Int,
    val gid: Int,
    val symlinkTarget: String,
)

data class RootStatInfo(
    val exists: Boolean,
    val isDir: Boolean,
    val isSymlink: Boolean,
    val isBlockDev: Boolean,
    val size: Long,
    val mtimeSec: Long,
    val mode: Int,
    val uid: Int,
    val gid: Int,
    val realPath: String,
)

data class RootReadResult(
    val totalSize: Long,
    val truncated: Boolean,
    val data: ByteArray,
)

data class RootPartitionEntry(
    val name: String,
    val byNamePath: String,
    val realPath: String,
    val sizeBytes: Long,
    val mountPoint: String,
    val fsType: String,
    val readOnly: Boolean,
)

data class RootDsuEntry(
    val name: String,
    val devicePath: String,
    val realPath: String,
    val sizeBytes: Long,
    val fsType: String,
    val mountPoint: String,
    val readOnly: Boolean,
)

data class RootSuperMapperEntry(
    val name: String,
    val realPath: String,
    val sizeBytes: Long,
    val fsType: String,
    val mountPoint: String,
)

data class RootSuperProbeResult(
    val resolvedDev: String,
    val deviceSizeBytes: Long,
    val headerBytes: ByteArray,
    val mappers: List<RootSuperMapperEntry>,
)

data class RootUnsparseResult(
    val totalRawBytes: Long,
    val detectedFsType: String,
    val isLpSuper: Boolean,
)

data class RootExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

data class KernelMountEntry(
    val source: String,
    val mountPoint: String,
    val fsType: String,
    val options: String,
    val readOnly: Boolean,
    val loopBackingFile: String,
)

class RootDaemonException(
    val errnoVal: Int,
    override val message: String,
) : IOException(if (errnoVal != 0) "$message (errno=$errnoVal)" else message)

/**
 * Persistent background root daemon (`aviumfiles_rootd`) RPC client.
 *
 * Uses SELinux-safe abstract `LocalServerSocket` reverse-connect with per-session
 * 256-bit random token authentication and `SO_PEERCRED` uid=0 verification:
 *  - Phase 1: Zero-`su` re-attach to an already-running `aviumfiles_rootd` in < 2 ms.
 *  - Phase 2: One-shot `su -c` bootstrap that double-forks `aviumfiles_rootd` into
 *    the background so subsequent commands and app restarts require zero `su` forks.
 */
class RootDaemonClient(
    private val context: Context,
    private val onStateChanged: ((RootDaemonInfo) -> Unit)? = null,
) {
    private data class Frame(
        val reqId: Int,
        val opcode: Int,
        val flags: Int,
        val payload: ByteArray,
    )

    private data class HelloInfo(
        val version: Int,
        val pid: Int,
        val uid: Int,
        val token: String,
        val selinuxCtx: String,
        val startTimeMs: Long,
    )

    private class PendingCall(
        val deferred: CompletableDeferred<Frame>,
        val onStreamChunk: ((ByteArray) -> Unit)? = null,
    )

    private class Connection(
        val socket: LocalSocket,
        val input: InputStream,
        val output: OutputStream,
        val writeLock: Any = Any(),
        val closed: AtomicBoolean = AtomicBoolean(false),
        @Volatile var readerJob: Job? = null,
    )

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()
    private val nextReqId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, PendingCall>()
    private val secureRandom = SecureRandom()

    @Volatile
    private var activeConnection: Connection? = null

    private val _info = MutableStateFlow(RootDaemonInfo())
    val info: StateFlow<RootDaemonInfo> = _info.asStateFlow()

    val isConnected: Boolean
        get() {
            val conn = activeConnection ?: return false
            return !conn.closed.get() && conn.readerJob?.isActive == true && _info.value.connected
        }

    private fun updateInfo(newInfo: RootDaemonInfo) {
        _info.value = newInfo
        runCatching { onStateChanged?.invoke(newInfo) }
    }

    private fun ensureCtlDir(): File {
        val dir = File(context.cacheDir, CTL_DIR_NAME)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        runCatching { Os.chmod(dir.absolutePath, 0x1C0) } // 0700
        return dir
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(byteCount * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    private fun currentApkStamp(): String {
        val src = runCatching { File(context.applicationInfo.sourceDir) }.getOrNull()
        return if (src != null && src.exists()) {
            "${src.lastModified()}:${src.length()}"
        } else {
            "unknown"
        }
    }

    /**
     * Resolves or extracts the `aviumfiles_rootd` binary into app cache.
     * Priority:
     *  1. APK asset `aviumfiles_rootd`
     *  2. Extracted native library `libaviumfiles_rootd.so`
     *  3. Zip entry `lib/<abi>/libaviumfiles_rootd.so` in APK
     *  4. System prebuilt `/system_ext/bin/aviumfiles_rootd`
     */
    private fun resolveDaemonBinary(): File? {
        val staged = File(context.cacheDir, STAGED_BIN_NAME)
        val stampFile = File(context.cacheDir, STAGED_STAMP_NAME)
        val apkStamp = currentApkStamp()

        // 1. Asset extraction (cached by APK stamp)
        val hasAsset = runCatching {
            context.assets.open(ASSET_BIN_NAME).use { true }
        }.getOrDefault(false)
        if (hasAsset) {
            val wantStamp = "asset:$apkStamp"
            if (staged.exists() && staged.length() > 0L &&
                runCatching { stampFile.readText().trim() }.getOrNull() == wantStamp
            ) {
                return staged
            }
            val tmp = File(context.cacheDir, "$STAGED_BIN_NAME.tmp")
            val ok = runCatching {
                context.assets.open(ASSET_BIN_NAME).use { input ->
                    FileOutputStream(tmp).use { out -> input.copyTo(out) }
                }
                Os.chmod(tmp.absolutePath, 0x1C0) // 0700
                if (!tmp.renameTo(staged)) {
                    staged.delete()
                    tmp.renameTo(staged)
                }
                stampFile.writeText(wantStamp)
                staged.exists() && staged.length() > 0L
            }.getOrDefault(false)
            if (ok) return staged
            runCatching { tmp.delete() }
        }

        // 2. Native library dir (Gradle / embedded jniLibs)
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        if (!nativeLibDir.isNullOrBlank()) {
            val jniBin = File(nativeLibDir, JNI_LIB_NAME)
            if (jniBin.exists() && jniBin.length() > 0L) {
                return jniBin
            }
        }

        // 3. Extract lib/<abi>/libaviumfiles_rootd.so directly from APK zip
        val sourceDir = context.applicationInfo.sourceDir
        if (!sourceDir.isNullOrBlank() && File(sourceDir).exists()) {
            val abis = Build.SUPPORTED_ABIS.ifEmpty { arrayOf("arm64-v8a") }
            val wantStamp = "apklib:$apkStamp"
            if (staged.exists() && staged.length() > 0L &&
                runCatching { stampFile.readText().trim() }.getOrNull() == wantStamp
            ) {
                return staged
            }
            val extracted = runCatching {
                ZipFile(sourceDir).use { zip ->
                    var matchedEntry = abis.firstNotNullOfOrNull { abi ->
                        zip.getEntry("lib/$abi/$JNI_LIB_NAME")
                    }
                    if (matchedEntry == null) {
                        matchedEntry = zip.getEntry("lib/arm64-v8a/$JNI_LIB_NAME")
                    }
                    if (matchedEntry == null) return@use false
                    val tmp = File(context.cacheDir, "$STAGED_BIN_NAME.tmp")
                    zip.getInputStream(matchedEntry).use { input ->
                        FileOutputStream(tmp).use { out -> input.copyTo(out) }
                    }
                    Os.chmod(tmp.absolutePath, 0x1C0)
                    if (!tmp.renameTo(staged)) {
                        staged.delete()
                        tmp.renameTo(staged)
                    }
                    stampFile.writeText(wantStamp)
                    staged.exists() && staged.length() > 0L
                }
            }.getOrDefault(false)
            if (extracted) return staged
        }

        // 4. System-ext prebuilt fallback
        val sysBin = File(SYSTEM_EXT_BIN_PATH)
        if (sysBin.exists() && sysBin.length() > 0L) {
            return sysBin
        }
        return null
    }

    /**
     * Ensures an active authenticated connection to `aviumfiles_rootd`.
     *
     * @param suPath Path to `su` binary for Phase 2 bootstrap, or `null` to attempt
     *               only Phase 1 (zero-`su` re-attach to an already-running daemon).
     * @param forceBootstrap Skip Phase 1 re-attach and launch a fresh daemon via `--replace`.
     */
    suspend fun ensureConnected(
        suPath: String? = null,
        forceBootstrap: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!forceBootstrap && isConnected) {
            return@withContext true
        }
        connectMutex.withLock {
            if (!forceBootstrap && isConnected) {
                return@withLock true
            }
            if (forceBootstrap) {
                closeConnectionInternal(activeConnection)
            }

            val ctlDir = ensureCtlDir()

            // Phase 1: Zero-su fast re-attach to already running background daemon
            if (!forceBootstrap && tryPhase1Reattach(ctlDir)) {
                return@withLock true
            }

            // Phase 2: One-shot su bootstrap (double-forks into background)
            if (suPath.isNullOrBlank()) {
                return@withLock false
            }
            tryPhase2Bootstrap(ctlDir, suPath)
        }
    }

    private fun parsePidFile(pidFile: File): Pair<Int, Int>? {
        if (!pidFile.exists() || !pidFile.isFile) return null
        val text = runCatching { pidFile.readText(Charsets.UTF_8) }.getOrNull()?.trim().orEmpty()
        if (text.isEmpty()) return null
        val ints = ArrayList<Int>(2)
        for (token in text.split(Regex("\\s+"))) {
            val cleaned = token.substringAfter('=').trim()
            cleaned.toIntOrNull()?.let { ints.add(it) }
            if (ints.size >= 2) break
        }
        if (ints.isEmpty()) return null
        val pid = ints[0]
        if (pid <= 1) return null
        val version = if (ints.size >= 2) ints[1] else EXPECTED_VERSION
        return pid to version
    }

    private suspend fun tryPhase1Reattach(ctlDir: File): Boolean {
        val pidFile = File(ctlDir, "rootd.pid")
        val (_, version) = parsePidFile(pidFile) ?: return false
        if (version != EXPECTED_VERSION) return false

        val abstractName = "aviumfiles_rd_${Process.myPid()}_${randomHex(8)}"
        val token = randomHex(32)

        val serverSocket = runCatching { LocalServerSocket(abstractName) }.getOrNull() ?: return false
        val attachReq = File(ctlDir, "attach.req")
        val attachTmp = File(ctlDir, "attach.tmp")

        val accepted = acceptWithTrigger(
            serverSocket = serverSocket,
            abstractName = abstractName,
            expectedToken = token,
            timeoutMs = PHASE1_ACCEPT_TIMEOUT_MS,
            trigger = {
                val payload = "$abstractName\n$token\n${Process.myPid()}\n"
                FileOutputStream(attachTmp).use { out ->
                    out.write(payload.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                runCatching { Os.chmod(attachTmp.absolutePath, 0x180) } // 0600
                if (!attachTmp.renameTo(attachReq)) {
                    attachReq.delete()
                    attachTmp.renameTo(attachReq)
                }
            },
        )
        if (accepted == null) {
            runCatching { attachReq.delete() }
            runCatching { attachTmp.delete() }
            return false
        }
        activateConnection(accepted.first, accepted.second)
        return true
    }

    private suspend fun tryPhase2Bootstrap(ctlDir: File, suPath: String): Boolean {
        val stagedBin = resolveDaemonBinary() ?: return false
        val abstractName = "aviumfiles_rd_${Process.myPid()}_${randomHex(8)}"
        val token = randomHex(32)

        val serverSocket = runCatching { LocalServerSocket(abstractName) }.getOrNull() ?: return false
        val myUid = Process.myUid()
        val qStaged = shellQuote(stagedBin.absolutePath)
        val qCtlDir = shellQuote(ctlDir.absolutePath)
        val qSocket = shellQuote(abstractName)
        val qToken = shellQuote(token)
        val dstTmp = "/data/local/tmp/.aviumfiles_rootd_$myUid"
        val dstAdb = "/data/adb/.aviumfiles_rootd_$myUid"

        val launchScript = """
            BIN=""
            install_to() {
              dst="${'$'}1"
              dir="${'$'}{dst%/*}"
              [ -d "${'$'}dir" ] || return 1
              cat $qStaged > "${'$'}dst.tmp" 2>/dev/null || return 1
              chmod 0700 "${'$'}dst.tmp" 2>/dev/null || { rm -f "${'$'}dst.tmp"; return 1; }
              mv -f "${'$'}dst.tmp" "${'$'}dst" 2>/dev/null || { rm -f "${'$'}dst.tmp"; return 1; }
              BIN="${'$'}dst"
              return 0
            }
            install_to ${shellQuote(dstTmp)} || install_to ${shellQuote(dstAdb)} || BIN=$qStaged
            exec "${'$'}BIN" --uid $myUid --ctl-dir $qCtlDir --socket $qSocket --token $qToken --idle-sec $DEFAULT_IDLE_SEC --replace
        """.trimIndent()

        var suProcess: java.lang.Process? = null
        val suFailedEarly = CompletableDeferred<Boolean>()

        val accepted = acceptWithTrigger(
            serverSocket = serverSocket,
            abstractName = abstractName,
            expectedToken = token,
            timeoutMs = PHASE2_ACCEPT_TIMEOUT_MS,
            earlyAbort = suFailedEarly,
            trigger = {
                val proc = ProcessBuilder(suPath, "-c", launchScript)
                    .redirectErrorStream(true)
                    .start()
                suProcess = proc
                Thread({
                    runCatching {
                        proc.inputStream.use { it.readBytes() }
                        val finished = proc.waitFor(PHASE2_ACCEPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                        if (finished && proc.exitValue() != 0) {
                            // Give a tiny window in case daemon already connected before exit
                            Thread.sleep(150L)
                            suFailedEarly.complete(true)
                        } else if (!finished) {
                            proc.destroyForcibly()
                        }
                    }
                }, "avium-rootd-su").apply {
                    isDaemon = true
                    start()
                }
            },
        )
        runCatching {
            suProcess?.let { p ->
                if (p.isAlive) p.destroyForcibly()
            }
        }
        if (accepted == null) {
            return false
        }
        activateConnection(accepted.first, accepted.second)
        return true
    }

    /**
     * Runs `serverSocket.accept()` on a dedicated daemon thread, triggers the daemon
     * attach/launch action, verifies `peerCredentials.uid == 0` and the `OP_HELLO`
     * frame (token + protocol version), and cleanly unblocks `accept()` on timeout
     * or cancellation via a local wakeup connection.
     */
    private suspend fun acceptWithTrigger(
        serverSocket: LocalServerSocket,
        abstractName: String,
        expectedToken: String,
        timeoutMs: Long,
        earlyAbort: CompletableDeferred<Boolean>? = null,
        trigger: () -> Unit,
    ): Pair<LocalSocket, HelloInfo>? {
        val cancelled = AtomicBoolean(false)
        val resultDeferred = CompletableDeferred<Pair<LocalSocket, HelloInfo>?>()

        val acceptThread = Thread({
            try {
                while (!cancelled.get()) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    if (cancelled.get()) {
                        runCatching { client.close() }
                        break
                    }
                    val peerUid = runCatching { client.peerCredentials.uid }.getOrDefault(-1)
                    if (peerUid != 0) {
                        runCatching { client.close() }
                        continue
                    }
                    val hello = runCatching {
                        client.soTimeout = HANDSHAKE_READ_TIMEOUT_MS
                        val frame = readFrame(client.inputStream)
                        if (frame.opcode != OP_HELLO || (frame.flags and FLAG_ERROR) != 0) {
                            null
                        } else {
                            parseHelloPayload(frame.payload)
                        }
                    }.getOrNull()

                    if (hello != null &&
                        hello.uid == 0 &&
                        hello.version == EXPECTED_VERSION &&
                        constantTimeEquals(hello.token, expectedToken)
                    ) {
                        runCatching { client.soTimeout = 0 }
                        if (!resultDeferred.complete(client to hello)) {
                            runCatching { client.close() }
                        }
                        return@Thread
                    } else {
                        runCatching { client.close() }
                    }
                }
            } finally {
                resultDeferred.complete(null)
                runCatching { serverSocket.close() }
            }
        }, "avium-rootd-accept").apply {
            isDaemon = true
            start()
        }

        val triggerOk = runCatching { trigger() }.isSuccess
        if (!triggerOk) {
            wakeAndCloseServer(cancelled, serverSocket, abstractName)
            return null
        }

        val outcome = try {
            withTimeoutOrNull(timeoutMs) {
                if (earlyAbort == null) {
                    resultDeferred.await()
                } else {
                    val abortJob = ioScope.launch {
                        if (earlyAbort.await()) {
                            resultDeferred.complete(null)
                        }
                    }
                    try {
                        resultDeferred.await()
                    } finally {
                        abortJob.cancel()
                    }
                }
            }
        } catch (ce: CancellationException) {
            wakeAndCloseServer(cancelled, serverSocket, abstractName)
            throw ce
        }

        if (outcome == null) {
            wakeAndCloseServer(cancelled, serverSocket, abstractName)
            runCatching { acceptThread.join(100L) }
            return null
        }
        runCatching { serverSocket.close() }
        return outcome
    }

    private fun wakeAndCloseServer(
        cancelled: AtomicBoolean,
        serverSocket: LocalServerSocket,
        abstractName: String,
    ) {
        cancelled.set(true)
        // Wake blocking Linux/Bionic accept() immediately with a dummy local connect
        runCatching {
            LocalSocket().use { dummy ->
                dummy.connect(LocalSocketAddress(abstractName))
            }
        }
        runCatching { serverSocket.close() }
    }

    private fun activateConnection(socket: LocalSocket, hello: HelloInfo) {
        val oldConn = activeConnection
        val conn = Connection(
            socket = socket,
            input = socket.inputStream,
            output = socket.outputStream,
        )
        activeConnection = conn
        if (oldConn != null && oldConn !== conn) {
            closeConnectionInternal(oldConn, clearActiveIfMatch = false)
        }
        updateInfo(
            RootDaemonInfo(
                connected = true,
                pid = hello.pid,
                version = hello.version,
                selinuxContext = hello.selinuxCtx,
                startTimeMs = hello.startTimeMs,
            ),
        )
        conn.readerJob = ioScope.launch {
            runReaderLoop(conn)
        }
    }

    private fun runReaderLoop(conn: Connection) {
        try {
            while (!conn.closed.get()) {
                val frame = readFrame(conn.input)
                val call = pending[frame.reqId] ?: continue
                val isError = (frame.flags and FLAG_ERROR) != 0
                val isStream = (frame.flags and FLAG_STREAM_CHUNK) != 0
                val isFinal = (frame.flags and FLAG_FINAL) != 0
                if (isError) {
                    pending.remove(frame.reqId)
                    call.deferred.complete(frame)
                } else if (isStream && !isFinal) {
                    runCatching { call.onStreamChunk?.invoke(frame.payload) }
                } else {
                    pending.remove(frame.reqId)
                    call.deferred.complete(frame)
                }
            }
        } catch (_: Throwable) {
            // EOF or broken pipe -> handled in finally
        } finally {
            closeConnectionInternal(conn, clearActiveIfMatch = true)
        }
    }

    private fun closeConnectionInternal(
        conn: Connection?,
        clearActiveIfMatch: Boolean = true,
    ) {
        if (conn == null) return
        if (!conn.closed.compareAndSet(false, true)) return
        runCatching { conn.socket.shutdownInput() }
        runCatching { conn.socket.shutdownOutput() }
        runCatching { conn.socket.close() }
        if (clearActiveIfMatch && activeConnection === conn) {
            activeConnection = null
            updateInfo(RootDaemonInfo())
            val err = IOException("Root daemon connection closed")
            val keys = pending.keys.toList()
            for (k in keys) {
                pending.remove(k)?.deferred?.completeExceptionally(err)
            }
        }
    }

    /**
     * Closes ONLY the local client socket, leaving the background `aviumfiles_rootd`
     * daemon alive so subsequent app starts re-attach in < 2 ms without `su`.
     */
    fun disconnect() {
        closeConnectionInternal(activeConnection, clearActiveIfMatch = true)
    }

    /**
     * Sends `OP_SHUTDOWN` to cleanly terminate the background daemon process and
     * closes the local client socket.
     */
    suspend fun shutdown(): Boolean = withContext(Dispatchers.IO) {
        val conn = activeConnection
        if (conn == null || conn.closed.get()) {
            // Try a quick zero-su re-attach just to send OP_SHUTDOWN if daemon is still resident
            if (!ensureConnected(suPath = null, forceBootstrap = false)) {
                updateInfo(RootDaemonInfo())
                return@withContext true
            }
        }
        val ok = runCatching {
            sendRpc(OP_SHUTDOWN, EMPTY_BYTES, timeoutMs = 2000L)
            true
        }.getOrDefault(false)
        disconnect()
        ok
    }

    suspend fun ping(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val frame = sendRpc(OP_PING, EMPTY_BYTES, timeoutMs = 2000L)
            val r = PayloadReader(frame.payload)
            val pid = r.readInt()
            pid > 0
        }.getOrDefault(false)
    }

    suspend fun listDir(path: String, includeHidden: Boolean): Result<List<RootDirEntry>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val w = PayloadWriter()
                w.writeString(path)
                w.writeU8(if (includeHidden) 1 else 0)
                val frame = sendRpc(OP_LIST_DIR, w.toByteArray(), timeoutMs = DEFAULT_RPC_TIMEOUT_MS)
                val r = PayloadReader(frame.payload)
                val count = r.readInt().coerceAtLeast(0)
                val entries = ArrayList<RootDirEntry>(count.coerceAtMost(4096))
                for (i in 0 until count) {
                    val name = r.readString()
                    val isDir = r.readU8() != 0
                    val isSymlink = r.readU8() != 0
                    val symlinkTargetIsDir = r.readU8() != 0
                    val size = r.readLong()
                    val mtimeSec = r.readLong()
                    val mode = r.readInt()
                    val uid = r.readInt()
                    val gid = r.readInt()
                    val symlinkTarget = r.readString()
                    entries.add(
                        RootDirEntry(
                            name = name,
                            isDir = isDir,
                            isSymlink = isSymlink,
                            symlinkTargetIsDir = symlinkTargetIsDir,
                            size = size,
                            mtimeSec = mtimeSec,
                            mode = mode,
                            uid = uid,
                            gid = gid,
                            symlinkTarget = symlinkTarget,
                        ),
                    )
                }
                entries
            }
        }

    suspend fun stat(path: String): Result<RootStatInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(path)
            val frame = sendRpc(OP_STAT, w.toByteArray(), timeoutMs = DEFAULT_RPC_TIMEOUT_MS)
            val r = PayloadReader(frame.payload)
            RootStatInfo(
                exists = r.readU8() != 0,
                isDir = r.readU8() != 0,
                isSymlink = r.readU8() != 0,
                isBlockDev = r.readU8() != 0,
                size = r.readLong(),
                mtimeSec = r.readLong(),
                mode = r.readInt(),
                uid = r.readInt(),
                gid = r.readInt(),
                realPath = r.readString(),
            )
        }
    }

    suspend fun readFile(path: String, offset: Long, maxBytes: Int): Result<RootReadResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val w = PayloadWriter()
                w.writeString(path)
                w.writeLong(offset)
                w.writeInt(maxBytes.coerceAtLeast(0))
                val frame = sendRpc(OP_READ_FILE, w.toByteArray(), timeoutMs = DEFAULT_RPC_TIMEOUT_MS)
                val r = PayloadReader(frame.payload)
                val totalSize = r.readLong()
                val truncated = r.readU8() != 0
                val data = r.readBytes()
                RootReadResult(totalSize = totalSize, truncated = truncated, data = data)
            }
        }

    suspend fun copyFile(
        srcPath: String,
        dstPath: String,
        srcOffset: Long = 0L,
        length: Long = -1L,
        chmodMode: Int = 0,
        chownUid: Int = -1,
        chownGid: Int = -1,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(srcPath)
            w.writeString(dstPath)
            w.writeLong(srcOffset)
            w.writeLong(length)
            w.writeInt(chmodMode)
            w.writeInt(chownUid)
            w.writeInt(chownGid)
            val frame = sendRpc(
                opcode = OP_COPY_FILE,
                payload = w.toByteArray(),
                timeoutMs = 0L, // unbounded for large multi-GB partition dumps; cancellable via coroutine
                onStreamChunk = if (onProgress != null) {
                    { chunkPayload ->
                        val cr = PayloadReader(chunkPayload)
                        val copied = cr.readLong()
                        val total = cr.readLong()
                        onProgress(copied, total)
                    }
                } else {
                    null
                },
            )
            val r = PayloadReader(frame.payload)
            val copied = r.readLong()
            val total = r.readLong()
            onProgress?.invoke(copied, total)
            copied
        }
    }

    suspend fun fileOp(
        subOp: Int,
        path1: String,
        path2: String = "",
        mode: Int = 0,
        timeoutMs: Long = DEFAULT_RPC_TIMEOUT_MS,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeU8(subOp)
            w.writeString(path1)
            w.writeString(path2)
            w.writeInt(mode)
            sendRpc(OP_FILE_OP, w.toByteArray(), timeoutMs = timeoutMs)
            Unit
        }
    }

    suspend fun writeFile(
        path: String,
        data: ByteArray,
        chmodMode: Int = 0,
        chownUid: Int = -1,
        chownGid: Int = -1,
    ): Result<Long> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter(path.length + data.size + 32)
            w.writeString(path)
            w.writeBytes(data)
            w.writeInt(chmodMode)
            w.writeInt(chownUid)
            w.writeInt(chownGid)
            val frame = sendRpc(
                opcode = OP_WRITE_FILE.toInt() and 0xFFFF,
                payload = w.toByteArray(),
                timeoutMs = DEFAULT_RPC_TIMEOUT_MS,
            )
            PayloadReader(frame.payload).readLong()
        }
    }

    suspend fun chown(
        path: String,
        uid: Int,
        gid: Int,
        recursive: Boolean = false,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(path)
            w.writeInt(uid)
            w.writeInt(gid)
            w.writeU8(if (recursive) 1 else 0)
            sendRpc(
                opcode = OP_CHOWN.toInt() and 0xFFFF,
                payload = w.toByteArray(),
                timeoutMs = if (recursive) 120_000L else DEFAULT_RPC_TIMEOUT_MS,
            )
            Unit
        }
    }

    suspend fun chmodRecursive(
        path: String,
        mode: Int,
    ): Result<Unit> = fileOp(
        subOp = FILE_OP_CHMOD_RECURSIVE,
        path1 = path,
        path2 = "",
        mode = mode,
        timeoutMs = 120_000L,
    )

    suspend fun setSelinuxContext(
        path: String,
        ctx: String,
    ): Result<Unit> = fileOp(
        subOp = FILE_OP_SET_SELINUX,
        path1 = path,
        path2 = ctx,
        mode = 0,
    )

    suspend fun createSymlink(
        target: String,
        linkPath: String,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(target)
            w.writeString(linkPath)
            sendRpc(
                opcode = OP_SYMLINK.toInt() and 0xFFFF,
                payload = w.toByteArray(),
                timeoutMs = DEFAULT_RPC_TIMEOUT_MS,
            )
            Unit
        }
    }

    suspend fun listMounts(): Result<List<KernelMountEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val frame = sendRpc(
                opcode = OP_LIST_MOUNTS.toInt() and 0xFFFF,
                payload = EMPTY_BYTES,
                timeoutMs = DEFAULT_RPC_TIMEOUT_MS,
            )
            val r = PayloadReader(frame.payload)
            val count = r.readInt().coerceAtLeast(0)
            val list = ArrayList<KernelMountEntry>(count.coerceAtMost(512))
            for (i in 0 until count) {
                list.add(
                    KernelMountEntry(
                        source = r.readString(),
                        mountPoint = r.readString(),
                        fsType = r.readString(),
                        options = r.readString(),
                        readOnly = r.readU8() != 0,
                        loopBackingFile = r.readString(),
                    ),
                )
            }
            list
        }
    }

    suspend fun listPartitions(): Result<List<RootPartitionEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val frame = sendRpc(OP_LIST_PARTITIONS, EMPTY_BYTES, timeoutMs = DEFAULT_RPC_TIMEOUT_MS)
            val r = PayloadReader(frame.payload)
            val count = r.readInt().coerceAtLeast(0)
            val list = ArrayList<RootPartitionEntry>(count.coerceAtMost(512))
            for (i in 0 until count) {
                list.add(
                    RootPartitionEntry(
                        name = r.readString(),
                        byNamePath = r.readString(),
                        realPath = r.readString(),
                        sizeBytes = r.readLong(),
                        mountPoint = r.readString(),
                        fsType = r.readString(),
                        readOnly = r.readU8() != 0,
                    ),
                )
            }
            list
        }
    }

    suspend fun listDsu(): Result<List<RootDsuEntry>> = withContext(Dispatchers.IO) {
        runCatching {
            val frame = sendRpc(OP_LIST_DSU, EMPTY_BYTES, timeoutMs = DEFAULT_RPC_TIMEOUT_MS)
            val r = PayloadReader(frame.payload)
            val count = r.readInt().coerceAtLeast(0)
            val list = ArrayList<RootDsuEntry>(count.coerceAtMost(128))
            for (i in 0 until count) {
                list.add(
                    RootDsuEntry(
                        name = r.readString(),
                        devicePath = r.readString(),
                        realPath = r.readString(),
                        sizeBytes = r.readLong(),
                        fsType = r.readString(),
                        mountPoint = r.readString(),
                        readOnly = r.readU8() != 0,
                    ),
                )
            }
            list
        }
    }

    suspend fun probeSuper(
        superDevPath: String,
        headerReadBytes: Long,
    ): Result<RootSuperProbeResult> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(superDevPath)
            w.writeLong(headerReadBytes)
            val frame = sendRpc(OP_PROBE_SUPER, w.toByteArray(), timeoutMs = DEFAULT_RPC_TIMEOUT_MS)
            val r = PayloadReader(frame.payload)
            val resolvedDev = r.readString()
            val deviceSizeBytes = r.readLong()
            val headerBytes = r.readBytes()
            val mapperCount = r.readInt().coerceAtLeast(0)
            val mappers = ArrayList<RootSuperMapperEntry>(mapperCount.coerceAtMost(256))
            for (i in 0 until mapperCount) {
                mappers.add(
                    RootSuperMapperEntry(
                        name = r.readString(),
                        realPath = r.readString(),
                        sizeBytes = r.readLong(),
                        fsType = r.readString(),
                        mountPoint = r.readString(),
                    ),
                )
            }
            RootSuperProbeResult(
                resolvedDev = resolvedDev,
                deviceSizeBytes = deviceSizeBytes,
                headerBytes = headerBytes,
                mappers = mappers,
            )
        }
    }

    suspend fun unsparseImage(
        srcPath: String,
        dstPath: String,
        chmodMode: Int = 0x1A4,
        chownUid: Int = -1,
        chownGid: Int = -1,
        onProgress: ((Long, Long) -> Unit)? = null,
    ): Result<RootUnsparseResult> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(srcPath)
            w.writeString(dstPath)
            w.writeInt(chmodMode)
            w.writeInt(chownUid)
            w.writeInt(chownGid)
            val frame = sendRpc(
                opcode = OP_UNSPARSE_IMAGE.toInt() and 0xFFFF,
                payload = w.toByteArray(),
                timeoutMs = 0L, // unbounded for large multi-GB sparse images; cancellable via OP_CANCEL
                onStreamChunk = if (onProgress != null) {
                    { chunkPayload ->
                        val cr = PayloadReader(chunkPayload)
                        val writtenBytes = cr.readLong()
                        val totalRawBytes = cr.readLong()
                        onProgress(writtenBytes, totalRawBytes)
                    }
                } else {
                    null
                },
            )
            val r = PayloadReader(frame.payload)
            val totalRawBytes = r.readLong()
            val detectedFsType = r.readString()
            val isLpSuper = r.readU8() != 0
            onProgress?.invoke(totalRawBytes, totalRawBytes)
            RootUnsparseResult(
                totalRawBytes = totalRawBytes,
                detectedFsType = detectedFsType,
                isLpSuper = isLpSuper,
            )
        }
    }

    suspend fun attachLoop(
        filePath: String,
        offsetBytes: Long = 0L,
        sizeLimitBytes: Long = 0L,
        readOnly: Boolean = true,
    ): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(filePath)
            w.writeLong(offsetBytes)
            w.writeLong(sizeLimitBytes)
            w.writeU8(if (readOnly) 1 else 0)
            val frame = sendRpc(
                opcode = OP_ATTACH_LOOP.toInt() and 0xFFFF,
                payload = w.toByteArray(),
                timeoutMs = DEFAULT_RPC_TIMEOUT_MS,
            )
            val r = PayloadReader(frame.payload)
            val loopDevPath = r.readString()
            val resolvedLowerPath = r.readString()
            loopDevPath to resolvedLowerPath
        }
    }

    suspend fun detachLoop(loopDevPath: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val w = PayloadWriter()
            w.writeString(loopDevPath)
            sendRpc(
                opcode = OP_DETACH_LOOP.toInt() and 0xFFFF,
                payload = w.toByteArray(),
                timeoutMs = DEFAULT_RPC_TIMEOUT_MS,
            )
            Unit
        }
    }

    suspend fun exec(command: String, timeoutSec: Long = 120L): Result<RootExecResult> =
        withContext(Dispatchers.IO) {
            runCatching {
                val clampedSec = timeoutSec.coerceIn(1L, 86_400L)
                val w = PayloadWriter()
                w.writeString(command)
                w.writeInt(clampedSec.toInt())
                val clientTimeoutMs = (clampedSec + 15L) * 1000L
                val frame = sendRpc(OP_EXEC, w.toByteArray(), timeoutMs = clientTimeoutMs)
                val r = PayloadReader(frame.payload)
                val exitCode = r.readInt()
                val stdout = r.readString()
                val stderr = r.readString()
                RootExecResult(exitCode = exitCode, stdout = stdout, stderr = stderr)
            }
        }

    private suspend fun sendRpc(
        opcode: Int,
        payload: ByteArray,
        timeoutMs: Long,
        onStreamChunk: ((ByteArray) -> Unit)? = null,
    ): Frame {
        val conn = activeConnection ?: throw IOException("Root daemon is not connected")
        if (conn.closed.get()) throw IOException("Root daemon connection is closed")

        val reqId = allocateReqId()
        val deferred = CompletableDeferred<Frame>()
        pending[reqId] = PendingCall(deferred = deferred, onStreamChunk = onStreamChunk)

        try {
            writeFrame(conn, reqId, opcode, 0, payload)
        } catch (t: Throwable) {
            pending.remove(reqId)
            closeConnectionInternal(conn, clearActiveIfMatch = true)
            throw IOException("Failed to write frame to root daemon", t)
        }

        val response = try {
            if (timeoutMs > 0L) {
                withTimeoutOrNull(timeoutMs) { deferred.await() }
                    ?: run {
                        pending.remove(reqId)
                        sendCancelAsync(conn, reqId)
                        throw IOException("Root daemon RPC 0x${opcode.toString(16)} timed out after ${timeoutMs}ms")
                    }
            } else {
                deferred.await()
            }
        } catch (ce: CancellationException) {
            pending.remove(reqId)
            sendCancelAsync(conn, reqId)
            throw ce
        }

        if ((response.flags and FLAG_ERROR) != 0) {
            val errReader = PayloadReader(response.payload)
            val errnoVal = runCatching { errReader.readInt() }.getOrDefault(0)
            val msg = runCatching { errReader.readString() }.getOrDefault("Root daemon error")
            throw RootDaemonException(errnoVal, msg.ifBlank { "Root daemon error" })
        }
        return response
    }

    private fun sendCancelAsync(conn: Connection, targetReqId: Int) {
        if (conn.closed.get()) return
        ioScope.launch {
            runCatching {
                val w = PayloadWriter(4)
                w.writeInt(targetReqId)
                writeFrame(conn, allocateReqId(), OP_CANCEL, 0, w.toByteArray())
            }
        }
    }

    private fun allocateReqId(): Int {
        while (true) {
            val id = nextReqId.getAndIncrement() and 0x7FFFFFFF
            if (id != 0) return id
        }
    }

    private fun writeFrame(
        conn: Connection,
        reqId: Int,
        opcode: Int,
        flags: Int,
        payload: ByteArray,
    ) {
        if (payload.size > MAX_PAYLOAD_LEN) {
            throw IOException("Payload too large: ${payload.size}")
        }
        val header = ByteBuffer.allocate(HEADER_SIZE)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(MAGIC)
            .putInt(reqId)
            .putShort((opcode and 0xFFFF).toShort())
            .putShort((flags and 0xFFFF).toShort())
            .putInt(payload.size)
            .array()

        synchronized(conn.writeLock) {
            if (conn.closed.get()) throw IOException("Root daemon connection is closed")
            conn.output.write(header)
            if (payload.isNotEmpty()) {
                conn.output.write(payload)
            }
            conn.output.flush()
        }
    }

    private fun readFrame(input: InputStream): Frame {
        val header = ByteArray(HEADER_SIZE)
        readFully(input, header, 0, HEADER_SIZE)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.int
        if (magic != MAGIC) {
            throw IOException("Invalid rootd frame magic: 0x${magic.toString(16)}")
        }
        val reqId = bb.int
        val opcode = bb.short.toInt() and 0xFFFF
        val flags = bb.short.toInt() and 0xFFFF
        val payloadLen = bb.int
        if (payloadLen < 0 || payloadLen > MAX_PAYLOAD_LEN) {
            throw IOException("Invalid rootd payload length: $payloadLen")
        }
        val payload = if (payloadLen == 0) EMPTY_BYTES else ByteArray(payloadLen)
        if (payloadLen > 0) {
            readFully(input, payload, 0, payloadLen)
        }
        return Frame(reqId = reqId, opcode = opcode, flags = flags, payload = payload)
    }

    private fun readFully(input: InputStream, buf: ByteArray, off: Int, len: Int) {
        var read = 0
        while (read < len) {
            val n = input.read(buf, off + read, len - read)
            if (n < 0) throw EOFException("Unexpected EOF from root daemon")
            read += n
        }
    }

    private fun parseHelloPayload(payload: ByteArray): HelloInfo {
        val r = PayloadReader(payload)
        val version = r.readInt()
        val pid = r.readInt()
        val uid = r.readInt()
        val token = r.readString()
        val selinuxCtx = r.readString()
        val startTimeMs = r.readLong()
        return HelloInfo(
            version = version,
            pid = pid,
            uid = uid,
            token = token,
            selinuxCtx = selinuxCtx,
            startTimeMs = startTimeMs,
        )
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    private fun shellQuote(arg: String): String =
        "'" + arg.replace("'", "'\"'\"'") + "'"

    private class PayloadWriter(initialCapacity: Int = 64) {
        private val out = ByteArrayOutputStream(initialCapacity)
        private val scratch = ByteArray(8)

        fun writeU8(v: Int) {
            out.write(v and 0xFF)
        }

        fun writeInt(v: Int) {
            scratch[0] = (v and 0xFF).toByte()
            scratch[1] = ((v ushr 8) and 0xFF).toByte()
            scratch[2] = ((v ushr 16) and 0xFF).toByte()
            scratch[3] = ((v ushr 24) and 0xFF).toByte()
            out.write(scratch, 0, 4)
        }

        fun writeLong(v: Long) {
            for (i in 0 until 8) {
                scratch[i] = ((v ushr (i * 8)) and 0xFFL).toByte()
            }
            out.write(scratch, 0, 8)
        }

        fun writeBytes(bytes: ByteArray) {
            writeInt(bytes.size)
            if (bytes.isNotEmpty()) {
                out.write(bytes)
            }
        }

        fun writeString(s: String) {
            writeBytes(s.toByteArray(Charsets.UTF_8))
        }

        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private class PayloadReader(private val data: ByteArray) {
        private var pos: Int = 0

        private fun ensureAvailable(n: Int) {
            if (n < 0 || pos + n > data.size) {
                throw EOFException("Truncated rootd payload (need $n bytes at $pos/${data.size})")
            }
        }

        fun readU8(): Int {
            ensureAvailable(1)
            return data[pos++].toInt() and 0xFF
        }

        fun readInt(): Int {
            ensureAvailable(4)
            val v = (data[pos].toInt() and 0xFF) or
                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                ((data[pos + 2].toInt() and 0xFF) shl 16) or
                ((data[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }

        fun readLong(): Long {
            ensureAvailable(8)
            var v = 0L
            for (i in 0 until 8) {
                v = v or ((data[pos + i].toLong() and 0xFFL) shl (i * 8))
            }
            pos += 8
            return v
        }

        fun readBytes(): ByteArray {
            val len = readInt()
            if (len < 0 || len > MAX_PAYLOAD_LEN) {
                throw IOException("Invalid rootd bytes length: $len")
            }
            ensureAvailable(len)
            if (len == 0) return EMPTY_BYTES
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }

        fun readString(): String {
            val bytes = readBytes()
            return if (bytes.isEmpty()) "" else String(bytes, Charsets.UTF_8)
        }
    }

    companion object {
        const val EXPECTED_VERSION = 1

        private const val MAGIC = 0x41565244
        private const val HEADER_SIZE = 16
        private const val MAX_PAYLOAD_LEN = 16 * 1024 * 1024

        private const val FLAG_ERROR = 0x0001
        private const val FLAG_STREAM_CHUNK = 0x0002
        private const val FLAG_FINAL = 0x0004

        private const val OP_HELLO = 0x0001
        private const val OP_PING = 0x0002
        private const val OP_SHUTDOWN = 0x0003
        private const val OP_CANCEL = 0x0004
        private const val OP_LIST_DIR = 0x0010
        private const val OP_STAT = 0x0011
        private const val OP_READ_FILE = 0x0012
        private const val OP_COPY_FILE = 0x0013
        private const val OP_FILE_OP = 0x0014
        const val OP_WRITE_FILE: Short = 0x0015
        const val OP_CHOWN: Short = 0x0016
        const val OP_SYMLINK: Short = 0x0017
        private const val OP_LIST_PARTITIONS = 0x0020
        private const val OP_LIST_DSU = 0x0021
        private const val OP_PROBE_SUPER = 0x0022
        private const val OP_UNSPARSE_IMAGE: Short = 0x0023
        private const val OP_ATTACH_LOOP: Short = 0x0024
        private const val OP_DETACH_LOOP: Short = 0x0025
        const val OP_LIST_MOUNTS: Short = 0x0026
        private const val OP_EXEC = 0x0030

        const val FILE_OP_MKDIR_P = 1
        const val FILE_OP_DELETE_RECURSIVE = 2
        const val FILE_OP_RENAME = 3
        const val FILE_OP_CHMOD = 4
        const val FILE_OP_CHMOD_RECURSIVE = 5
        const val FILE_OP_SET_SELINUX = 6

        private const val CTL_DIR_NAME = "rootd_ctl"
        private const val ASSET_BIN_NAME = "aviumfiles_rootd"
        private const val JNI_LIB_NAME = "libaviumfiles_rootd.so"
        private const val STAGED_BIN_NAME = "aviumfiles_rootd.bin"
        private const val STAGED_STAMP_NAME = "aviumfiles_rootd.stamp"
        private const val SYSTEM_EXT_BIN_PATH = "/system_ext/bin/aviumfiles_rootd"

        private const val PHASE1_ACCEPT_TIMEOUT_MS = 250L
        private const val PHASE2_ACCEPT_TIMEOUT_MS = 4000L
        private const val HANDSHAKE_READ_TIMEOUT_MS = 1000
        private const val DEFAULT_RPC_TIMEOUT_MS = 30_000L
        private const val DEFAULT_IDLE_SEC = 900

        private val EMPTY_BYTES = ByteArray(0)
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
    }
}
