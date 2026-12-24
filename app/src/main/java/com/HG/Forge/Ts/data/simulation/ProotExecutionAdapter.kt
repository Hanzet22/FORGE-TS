package com.HG.Forge.Ts.data.simulation

import android.content.Context
import android.os.SystemClock
import com.HG.Forge.Ts.data.sync.ForgeDiagnostics
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * PRoot command execution uses ProcessBuilder for bounded one-shot commands.
 * Long-lived interactive sessions use the native Bionic PTY bridge so the
 * guest receives a real terminal (controlling TTY, terminal input and resize).
 */
class ProotExecutionAdapter(context: Context) : RuntimeExecutionAdapter {
    private data class PtySession(
        val handle: Long,
        val output: ByteArrayOutputStream,
        val inputLock: Any,
        val readLock: Mutex,
        var droppedOutputBytes: Long = 0L,
        val outputAvailable: Channel<Unit>,
        @Volatile var reader: Thread? = null
    )

    private val appContext = context.applicationContext
    private val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)
    private val dnsLock = Any()
    @Volatile private var lastDnsDiagnosticState: String? = null
    @Volatile private var defaultDnsNetwork: Network? = null
    private val dnsCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            defaultDnsNetwork = network
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (defaultDnsNetwork == network) updateResolverFiles(linkProperties)
        }

        override fun onLost(network: Network) {
            if (defaultDnsNetwork == network) {
                defaultDnsNetwork = null
                clearResolverFiles()
            }
        }
    }
    private val sessions = ConcurrentHashMap<String, PtySession>()
    private val sessionLocks = ConcurrentHashMap<String, Any>()
    override val environmentId = RuntimeEnvironmentId.XFCE_PROOT

    init {
        runCatching { connectivityManager.registerDefaultNetworkCallback(dnsCallback) }
        refreshAllResolverFiles()
    }

    override suspend fun inspect(request: RuntimeAdapterStartRequest): RuntimeAdapterCapability =
        withContext(Dispatchers.IO) {
            if (!NativePtyEngine.available) {
                return@withContext RuntimeAdapterCapability(false,
                    "Native PTY library is unavailable; interactive PRoot cannot start.")
            }
            val paths = resolvePaths(request)
                ?: return@withContext RuntimeAdapterCapability(false,
                    "Missing native PRoot engine/loader or verified rootfs; no process was launched.")
            val (root, engine, loader, logs, tmp) = paths
            val guestShellAvailable =
                RootfsGuestPath.isExecutableGuestFile(root, "/bin/sh") ||
                    RootfsGuestPath.isExecutableGuestFile(root, "/usr/bin/sh")
            if (!guestShellAvailable) {
                return@withContext RuntimeAdapterCapability(false,
                    "Rootfs has no readable executable guest shell at /bin/sh or /usr/bin/sh, or its symlink chain is invalid.")
            }
            val probeLog = runCatching { File.createTempFile("ptrace-probe-", ".log", tmp) }.getOrNull()
                ?: return@withContext RuntimeAdapterCapability(false, "Could not create a private temporary probe output file.")
            try {
                val process = runCatching {
                    ProcessBuilder(command(engine, root, listOf("/bin/sh", "-c", "exit 0")))
                        .directory(root).redirectErrorStream(true).redirectOutput(probeLog)
                        .apply { environment().clear(); environment().putAll(environment(loader, tmp)) }.start()
                }.getOrElse {
                    return@withContext RuntimeAdapterCapability(false,
                        "PRoot disposable-child probe could not launch: " + (it.message ?: "unknown error"))
                }
                val completed = runCatching { process.waitFor(8, TimeUnit.SECONDS) }.getOrDefault(false)
                if (!completed) {
                    process.destroy()
                    if (!runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                        process.destroyForcibly()
                        runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
                    }
                    return@withContext RuntimeAdapterCapability(false, "PRoot disposable-child probe timed out; ptrace is not confirmed.")
                }
                if (process.exitValue() != 0) {
                    return@withContext RuntimeAdapterCapability(false, "PRoot probe exited " + process.exitValue() + ".")
                }
                RuntimeAdapterCapability(true, "PRoot engine, loader, rootfs shell, ptrace probe and native PTY library are available.")
            } finally {
                runCatching { probeLog.delete() }
            }
        }

    override suspend fun start(request: RuntimeAdapterStartRequest): RuntimeAdapterStartResult =
        withContext(Dispatchers.IO) {
            val capability = inspect(request)
            if (!capability.available) return@withContext RuntimeAdapterStartResult(false, false, capability.detail)
            val paths = resolvePaths(request)
                ?: return@withContext RuntimeAdapterStartResult(false, false, "PRoot paths changed after inspection.")
            val (root, engine, loader, logs, tmp) = paths
            val key = request.workspacePath
            val sessionLock = sessionLocks.computeIfAbsent(key) { Any() }
            synchronized(sessionLock) {
            val current = sessions[key]
            if (current != null) {
                val currentStatus = NativePtyEngine.nativeWait(current.handle)
                if (currentStatus == 0) {
                    return@withContext RuntimeAdapterStartResult(false, true, "A native PTY PRoot session is already active for this workspace.")
                }
                if (currentStatus < 0) {
                    return@withContext RuntimeAdapterStartResult(false, true,
                        "Existing native PTY session status could not be verified (errno=" + (-currentStatus) + "); refusing to replace it.")
                }
                // Do not replace an exited session until its reader has closed
                // the notification channel and readInteractive() has delivered
                // the remaining buffered bytes to the terminal.
                return@withContext RuntimeAdapterStartResult(false, true,
                    "The previous PRoot PTY session has exited; drain its remaining terminal output before restarting.")
            }

            val traceId = ForgeDiagnostics.newTraceId()
            val startedAt = SystemClock.elapsedRealtime()
            ForgeDiagnostics.log(appContext, "INFO", "Pty", "runtime.pty.start.requested", traceId = traceId)
            val argv = command(engine, root, listOf("/bin/sh", "-l")).toTypedArray()
            val envp = environment(loader, tmp).map { (name, value) -> "$name=$value" }.toTypedArray()
            val handle = NativePtyEngine.nativeStart(argv, envp, root.absolutePath, 24, 80)
            if (handle <= 0L) {
                ForgeDiagnostics.log(appContext, "ERROR", "Pty", "runtime.pty.start.failed", traceId = traceId)
                return@withContext RuntimeAdapterStartResult(false, false,
                    "Native PTY could not launch PRoot (errno ${-handle}).")
            }

            val session = PtySession(handle, ByteArrayOutputStream(), Any(), Mutex(), 0L, Channel(Channel.CONFLATED))
            sessions[key] = session
            session.reader = Thread({
                val bytes = ByteArray(8192)
                try {
                    var consecutiveEofSignals = 0
                    var consecutivePostExitIdlePolls = 0
                    while (true) {
                            val count = NativePtyEngine.nativeRead(handle, bytes, 250)
                            when {
                                count > 0 -> {
                                    consecutiveEofSignals = 0
                                    consecutivePostExitIdlePolls = 0
                                    synchronized(session.output) {
                                        session.output.write(bytes, 0, count)
                                        if (session.output.size() > 262144) {
                                            val buffered = session.output.toByteArray()
                                            session.output.reset()
                                            val dropped = buffered.size - 262144
                                            session.droppedOutputBytes += dropped.toLong()
                                            session.output.write(buffered, dropped, 262144)
                                        }
                                    }
                                    session.outputAvailable.trySend(Unit)
                                }
                                count == 0 -> {
                                    // A poll timeout is not EOF while the leader
                                    // is running. After leader exit, allow a bounded
                                    // quiet-drain window for descendants' final output.
                                    val processStatus = NativePtyEngine.nativeWait(handle)
                                    when {
                                        processStatus > 0 -> {
                                            consecutivePostExitIdlePolls++
                                            if (consecutivePostExitIdlePolls >= 10) break
                                        }
                                        processStatus == 0 -> consecutivePostExitIdlePolls = 0
                                        else -> break
                                    }
                                    continue
                                }
                                count == -5 -> {
                                    // Linux PTYs may briefly report EIO while the
                                    // slave line discipline is still flushing data.
                                    val processStatus = NativePtyEngine.nativeWait(handle)
                                    when {
                                        processStatus > 0 -> {
                                            consecutiveEofSignals++
                                            if (consecutiveEofSignals >= 10) break
                                        }
                                        processStatus == 0 -> consecutiveEofSignals = 0
                                        else -> break
                                    }
                                    Thread.sleep(10)
                                }
                                count < 0 -> break
                            }
                    }
                } catch (_: Exception) {
                    // Session shutdown closes the PTY master and ends this reader.
                } finally {
                    session.outputAvailable.close()
                    ForgeDiagnostics.log(appContext, "INFO", "Pty", "runtime.pty.reader.closed", traceId = traceId)
                }
            }, "forge-proot-pty-${key.hashCode()}").apply {
                isDaemon = true
                start()
            }

            Thread.sleep(150)
            val status = NativePtyEngine.nativeWait(handle)
            if (status < 0) {
                NativePtyEngine.nativeClose(handle, true)
                sessions.remove(key, session)
                runCatching { session.reader?.join(750) }
                ForgeDiagnostics.log(appContext, "ERROR", "Pty", "runtime.pty.start.verification_failed", traceId = traceId)
                return@withContext RuntimeAdapterStartResult(false, false,
                    "Could not verify PRoot shell startup status (errno=" + (-status) + "); review the terminal output and runtime diagnostics.")
            }
            if (status > 0) {
                NativePtyEngine.nativeClose(handle, true)
                sessions.remove(key, session)
                runCatching { session.reader?.join(750) }
                ForgeDiagnostics.log(appContext, "WARNING", "Pty", "runtime.pty.start.exited_early", traceId = traceId)
                return@withContext RuntimeAdapterStartResult(false, false,
                    "PRoot shell exited during PTY startup (status=" + status + "); review the terminal output and runtime diagnostics.")
            }
            ForgeDiagnostics.log(appContext, "INFO", "Pty", "runtime.pty.start.confirmed", traceId = traceId)
            val durationMs = (SystemClock.elapsedRealtime() - startedAt).coerceAtMost(60000L)
            ForgeDiagnostics.log(appContext, "INFO", "Pty", "runtime.pty.start.duration_${durationMs}ms", traceId = traceId)
            RuntimeAdapterStartResult(true, true,
                "PRoot is running in a native PTY session (24x80). Terminal job control and resize are now backed by the PTY.")
            }
        }

    override suspend fun execute(
        request: RuntimeAdapterStartRequest,
        arguments: List<String>,
        timeoutSeconds: Long
    ): RuntimeCommandResult = withContext(Dispatchers.IO) {
        if (arguments.isEmpty() || arguments.size > 64 ||
            arguments.any { it.isEmpty() || it.length > 4096 || it.indexOf('\u0000') >= 0 } ||
            timeoutSeconds !in 1L..1800L) {
            return@withContext RuntimeCommandResult(false, null, "", "Command arguments or timeout are outside the supported bounds.")
        }
        val paths = resolvePaths(request)
            ?: return@withContext RuntimeCommandResult(false, null, "", "PRoot engine, loader, or selected rootfs is unavailable.")
        val (root, engine, loader, _, tmp) = paths
        val outputFile = runCatching { File.createTempFile("forge-command-", ".log", tmp) }.getOrNull()
            ?: return@withContext RuntimeCommandResult(false, null, "", "Could not create a private temporary command output file.")
        try {
            val process = runCatching {
                ProcessBuilder(command(engine, root, arguments))
                    .directory(root)
                    .redirectErrorStream(true)
                    .redirectOutput(outputFile)
                    .apply { environment().clear(); environment().putAll(environment(loader, tmp)) }
                    .start()
            }.getOrElse {
                return@withContext RuntimeCommandResult(false, null, "", "Guest command launch failed: ${it.message ?: "unknown error"}")
            }
            val completed = runCatching { process.waitFor(timeoutSeconds, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!completed) {
                process.destroy()
                if (!runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
                    process.destroyForcibly()
                    runCatching { process.waitFor(500, TimeUnit.MILLISECONDS) }
                }
                val partial = runCatching { readBoundedOutput(outputFile) }.getOrDefault("")
                return@withContext RuntimeCommandResult(false, null, partial, "Guest command timed out after $timeoutSeconds seconds.")
            }
            val output = runCatching { readBoundedOutput(outputFile) }.getOrDefault("")
            val code = process.exitValue()
            RuntimeCommandResult(true, code, output, if (code == 0) "Guest command completed." else "Guest command exited with code $code.")
        } finally {
            // Command output can contain user data; never retain it in the distro workspace.
            runCatching { outputFile.delete() }
        }
    }

    override suspend fun writeInteractive(request: RuntimeAdapterStartRequest, input: String): RuntimeInteractiveResult =
        writeInteractiveBytes(request, input.toByteArray(Charsets.UTF_8))

    override suspend fun writeInteractiveBytes(
        request: RuntimeAdapterStartRequest,
        input: ByteArray
    ): RuntimeInteractiveResult = withContext(Dispatchers.IO) {
        if (input.isEmpty() || input.size > 16384 || input.any { it == 0.toByte() }) {
            return@withContext RuntimeInteractiveResult(false, message = "Input is empty or exceeds the 16 KiB session limit.")
        }
        val key = request.workspacePath
        val sessionLock = sessionLocks.computeIfAbsent(key) { Any() }
        synchronized(sessionLock) {
            val session = sessions[key]
                ?: return@withContext RuntimeInteractiveResult(false, message = "No active native PTY session exists.")
            val processStatus = NativePtyEngine.nativeWait(session.handle)
            if (processStatus > 0) return@withContext RuntimeInteractiveResult(false, message = "PRoot PTY session has exited.")
            if (processStatus < 0) return@withContext RuntimeInteractiveResult(false,
                message = "Could not verify PRoot PTY process status (errno=" + (-processStatus) + ").")
            val bytes = input.copyOf()
            try {
                synchronized(session.inputLock) {
                    var offset = 0
                    var retries = 0
                    while (offset < bytes.size) {
                        val written = NativePtyEngine.nativeWrite(session.handle, bytes, offset, bytes.size - offset)
                        when {
                            written > 0 -> { offset += written; retries = 0 }
                            written == -11 -> {
                                if (retries >= 50) return@withContext RuntimeInteractiveResult(false,
                                    message = "PTY remained backpressured after " + offset + " of " + bytes.size + " bytes.")
                                retries++
                                Thread.sleep(2)
                            }
                            else -> return@withContext RuntimeInteractiveResult(false,
                                message = "PTY input failed after " + offset + " of " + bytes.size + " bytes (errno=" + (-written) + ").")
                        }
                    }
                }
                RuntimeInteractiveResult(true, message = "Input delivered through the native PTY master.")
            } catch (error: Exception) {
                RuntimeInteractiveResult(false, message = "Could not write to the guest PTY: " + (error.message ?: "I/O error"))
            }
        }
    }

    override suspend fun readInteractive(request: RuntimeAdapterStartRequest): RuntimeInteractiveResult =
        withContext(Dispatchers.IO) {
            val session = sessions[request.workspacePath]
                ?: return@withContext RuntimeInteractiveResult(false, message = "No active native PTY session exists.")
            // Mutex acquisition is cancellable, so switching distributions or
            // disposing the terminal UI cannot strand a blocked reader.
            session.readLock.withLock {
                val signal = session.outputAvailable.receiveCatching()
                val (bytes, droppedOutputBytes) = synchronized(session.output) {
                    val value = session.output.toByteArray()
                    val dropped = session.droppedOutputBytes
                    session.output.reset()
                    session.droppedOutputBytes = 0L
                    value to dropped
                }
                val streamOpen = !signal.isClosed
                if (!streamOpen) {
                    val key = request.workspacePath
                    val sessionLock = sessionLocks.computeIfAbsent(key) { Any() }
                    synchronized(sessionLock) {
                        if (sessions.remove(key, session)) {
                            NativePtyEngine.nativeClose(session.handle, true)
                            runCatching { session.reader?.join(750) }
                        }
                    }
                }
                val message = when {
                    !streamOpen && droppedOutputBytes > 0L ->
                        "PRoot PTY output drained; session resources released. " +
                            "Terminal output buffer reached its 256 KiB limit; " +
                            droppedOutputBytes + " older bytes were omitted."
                    !streamOpen -> "PRoot PTY output drained; session resources released."
                    droppedOutputBytes > 0L ->
                        "Terminal output buffer reached its 256 KiB limit; " +
                        droppedOutputBytes + " older bytes were omitted."
                    else -> "Native PTY output read."
                }
                RuntimeInteractiveResult(streamOpen, String(bytes, Charsets.UTF_8), message, bytes)
            }
        }

    override suspend fun resizeInteractive(
        request: RuntimeAdapterStartRequest,
        rows: Int,
        columns: Int
    ): RuntimeInteractiveResult = withContext(Dispatchers.IO) {
        if (rows !in 1..1000 || columns !in 1..1000) {
            return@withContext RuntimeInteractiveResult(false, message = "Terminal dimensions must be between 1 and 1000.")
        }
        val key = request.workspacePath
        val sessionLock = sessionLocks.computeIfAbsent(key) { Any() }
        synchronized(sessionLock) {
            val session = sessions[key]
                ?: return@withContext RuntimeInteractiveResult(false, message = "No active native PTY session exists.")
            val processStatus = NativePtyEngine.nativeWait(session.handle)
            if (processStatus > 0) return@withContext RuntimeInteractiveResult(false, message = "PRoot PTY session has exited.")
            if (processStatus < 0) return@withContext RuntimeInteractiveResult(false,
                message = "Could not verify PRoot PTY process status (errno=" + (-processStatus) + ").")
            val resized = NativePtyEngine.nativeResize(session.handle, rows, columns)
            RuntimeInteractiveResult(resized,
                message = if (resized) "PTY window size updated to " + rows + "x" + columns + "."
                else "Native PTY rejected the window-size update.")
        }
    }

    override suspend fun stop(request: RuntimeAdapterStartRequest): RuntimeAdapterStopResult =
        withContext(Dispatchers.IO) {
            val key = request.workspacePath
            val sessionLock = sessionLocks.computeIfAbsent(key) { Any() }
            synchronized(sessionLock) {
                val session = sessions.remove(key)
                    ?: return@withContext RuntimeAdapterStopResult(false, "No adapter-owned native PTY session exists for this workspace.")
                val closed = NativePtyEngine.nativeClose(session.handle, true)
                runCatching { session.reader?.join(750) }
                RuntimeAdapterStopResult(closed,
                    if (closed) "PRoot PTY session received SIGHUP, was reaped, and its PTY master was closed."
                    else "Native PTY session could not be closed; manual recovery is required.")
            }
        }

    /** Read at most the same 32 KiB-character result limit without loading an
     * arbitrarily large command-output file into memory first.
     */
    private fun readBoundedOutput(file: File, maxChars: Int = 32768): String = runCatching {
        file.reader().use { reader ->
            val result = StringBuilder(minOf(maxChars, 4096))
            val buffer = CharArray(4096)
            while (result.length < maxChars) {
                val count = reader.read(buffer, 0, minOf(buffer.size, maxChars - result.length))
                if (count <= 0) break
                result.append(buffer, 0, count)
            }
            result.toString()
        }
    }.getOrDefault("")

    private data class Paths(
        val root: File,
        val engine: File,
        val loader: File,
        val logs: File,
        val tmp: File
    )

    private fun resolvePaths(request: RuntimeAdapterStartRequest): Paths? {
        if (request.environmentId != environmentId) return null
        val appFiles = appContext.filesDir.canonicalFile
        val workspace = File(request.workspacePath).canonicalFile
        if (!workspace.path.startsWith(appFiles.path + File.separator) || !workspace.isDirectory) return null
        val distro = request.instanceId ?: return null
        if (distro !in setOf("debian", "ubuntu", "alpine")) return null
        if (workspace != File(appFiles, "forge-runtime/proot/" + distro).canonicalFile) return null
        val root = File(workspace, "rootfs").canonicalFile
        if (!root.path.startsWith(workspace.path + File.separator) || !root.isDirectory) return null
        val nativeDir = File(appContext.applicationInfo.nativeLibraryDir).canonicalFile
        val engine = File(nativeDir, "libproot.so")
        val loader = File(nativeDir, "libproot_loader.so")
        if (!engine.isFile || !engine.canExecute() || !loader.isFile || !loader.canRead()) return null
        val logs = File(workspace, "logs").canonicalFile
        if (!logs.path.startsWith(workspace.path + File.separator) ||
            !(logs.isDirectory || logs.mkdirs()) || !logs.canWrite()) return null
        val tmp = File(workspace, "tmp").canonicalFile
        if (!tmp.path.startsWith(workspace.path + File.separator) ||
            !(tmp.isDirectory || tmp.mkdirs()) || !tmp.canWrite()) return null
        return Paths(root, engine, loader, logs, tmp)
    }

    /**
     * Expose only the baseline Linux pseudo-filesystems. Android storage,
     * /system, /data and Termux paths remain outside the guest boundary.
     */
    private fun command(engine: File, root: File, guest: List<String>): List<String> {
        val args = mutableListOf(
            engine.absolutePath,
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", root.absolutePath,
            "-w", "/"
        )
        listOf("/dev", "/proc", "/sys").forEach { hostPath ->
            val source = File(hostPath)
            if (source.isDirectory && source.canRead() && source.canExecute()) {
                args += "--bind=$hostPath"
            }
        }
        val workspace = root.parentFile
        if (workspace != null) {
            val resolverFile = refreshResolverFile(workspace)
            if (resolverFile != null) args += "--bind=${resolverFile.absolutePath}:/etc/resolv.conf"
        }
        args += guest
        return args
    }

    /**
     * Linux guests need /etc/resolv.conf, but Android Private DNS must not be
     * bypassed by sending plaintext DNS directly to LinkProperties DNS servers.
     * In that mode (or while offline), expose an empty resolver file instead.
     * Record the state without logging resolver addresses or guest traffic.
     */
    private fun refreshResolverFile(workspace: File): File? {
        val network = runCatching { connectivityManager.activeNetwork }.getOrNull()
        val linkProperties = network?.let { runCatching { connectivityManager.getLinkProperties(it) }.getOrNull() }
        return writeResolverFile(workspace, linkProperties)
    }

    private fun refreshAllResolverFiles() {
        val network = runCatching { connectivityManager.activeNetwork }.getOrNull()
        defaultDnsNetwork = network
        val linkProperties = network?.let { runCatching { connectivityManager.getLinkProperties(it) }.getOrNull() }
        updateResolverFiles(linkProperties)
    }

    private fun updateResolverFiles(linkProperties: LinkProperties?) {
        val runtimeRoot = File(appContext.filesDir, "forge-runtime/proot")
        listOf("alpine", "debian", "ubuntu").forEach { distro ->
            val workspace = File(runtimeRoot, distro)
            if (workspace.isDirectory) writeResolverFile(workspace, linkProperties)
        }
    }

    private fun clearResolverFiles() {
        updateResolverFiles(null)
    }

    private fun writeResolverFile(workspace: File, linkProperties: LinkProperties?): File? {
        val appFiles = runCatching { appContext.filesDir.canonicalFile }.getOrNull() ?: return null
        val safeWorkspace = runCatching { workspace.canonicalFile }.getOrNull() ?: return null
        if (!safeWorkspace.path.startsWith(appFiles.path + File.separator) || !safeWorkspace.isDirectory) return null

        val dnsDirectory = File(safeWorkspace, "dns")
        if (!(dnsDirectory.isDirectory || dnsDirectory.mkdirs())) return null
        val safeDnsDirectory = runCatching { dnsDirectory.canonicalFile }.getOrNull() ?: return null
        if (!safeDnsDirectory.path.startsWith(safeWorkspace.path + File.separator)) return null

        val resolverFile = File(safeDnsDirectory, "resolv.conf")
        val safeResolverFile = runCatching { resolverFile.canonicalFile }.getOrNull() ?: return null
        if (!safeResolverFile.path.startsWith(safeDnsDirectory.path + File.separator)) return null

        val dnsServers = if (linkProperties != null && !linkProperties.isPrivateDnsActive) {
            linkProperties.dnsServers
        } else {
            emptyList()
        }
        val contents = dnsServers.mapNotNull { address ->
            val host = address.hostAddress?.substringBefore('%') ?: return@mapNotNull null
            if (host.isBlank() || host.any { it.isWhitespace() || it == '#' }) null
            else "nameserver $host"
        }.distinct().joinToString(separator = "\n", postfix = if (dnsServers.isEmpty()) "" else "\n")

        val written = runCatching {
            synchronized(dnsLock) {
                FileOutputStream(safeResolverFile, false).use { output ->
                    output.write(contents.toByteArray(Charsets.US_ASCII))
                    output.fd.sync()
                }
            }
            safeResolverFile
        }.getOrNull()
        val (state, level) = when {
            written == null -> "resolver_write_failed" to "ERROR"
            linkProperties == null -> "no_active_network" to "WARNING"
            linkProperties.isPrivateDnsActive -> "private_dns_preserved" to "INFO"
            linkProperties.dnsServers.isEmpty() -> "no_system_resolvers" to "WARNING"
            else -> "system_resolvers_configured" to "INFO"
        }
        if (lastDnsDiagnosticState != state) {
            lastDnsDiagnosticState = state
            ForgeDiagnostics.log(appContext, level, "ProotDns", "runtime.proot.dns.$state")
        }
        return written
    }

    private fun environment(loader: File, tmp: File): Map<String, String> = mapOf(
        "PROOT_LOADER" to loader.absolutePath,
        "PROOT_TMP_DIR" to tmp.absolutePath,
        "TMPDIR" to "/tmp",
        "LD_LIBRARY_PATH" to appContext.applicationInfo.nativeLibraryDir,
        "HOME" to "/root",
        "USER" to "root",
        "LOGNAME" to "root",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
        "SHELL" to "/bin/sh",
        "TERM" to "xterm-256color",
        "LANG" to "C.UTF-8"
    )
}
