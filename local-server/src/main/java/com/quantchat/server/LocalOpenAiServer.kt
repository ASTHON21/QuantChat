package com.quantchat.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LocalHttpServer(
    private val router: LocalOpenAiRouter
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val requestCounter = AtomicLong(0L)
    private val inFlightRequests = AtomicInteger(0)
    private val lastActivityAtMs = AtomicLong(0L)
    private val accessLogBuffer = LocalAccessLogBuffer()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var watchdogJob: Job? = null
    @Volatile
    private var activeConfig: LocalServerConfig = LocalServerConfig()
    @Volatile
    private var startupSignal: CompletableDeferred<LocalServerState>? = null

    private val _state = MutableStateFlow<LocalServerState>(LocalServerState.Stopped)
    val state: StateFlow<LocalServerState> = _state.asStateFlow()
    val accessLogs: StateFlow<List<AccessLogEntry>> = accessLogBuffer.logs

    @Volatile
    var diagnosticController: com.quantchat.diagnostics.DiagnosticController? = null
        set(value) {
            field = value
            router.diagnosticController = value
        }

    fun start(port: Int = DEFAULT_PORT) {
        if (acceptJob?.isActive == true) return
        val config = LocalServerConfig(port = port, idleTimeoutMinutes = 0)
        launchServer(
            config = config,
            advertisedHost = config.effectiveHostForDisplay(),
            watchdogCheckIntervalMs = DEFAULT_WATCHDOG_CHECK_MS,
            clockMs = System::currentTimeMillis,
            onAutoStopped = null
        )
    }

    suspend fun startAndAwait(port: Int = DEFAULT_PORT): LocalServerState {
        val current = _state.value
        if (acceptJob?.isActive == true && current is LocalServerState.Running && current.port == port) {
            return current
        }
        return startAndAwait(
            config = LocalServerConfig(port = port, idleTimeoutMinutes = 0)
        )
    }

    suspend fun startAndAwait(
        config: LocalServerConfig,
        lanPreflightProvider: (() -> LanNetworkPreflight)? = null,
        watchdogCheckIntervalMs: Long = DEFAULT_WATCHDOG_CHECK_MS,
        clockMs: () -> Long = System::currentTimeMillis,
        onAutoStopped: ((String) -> Unit)? = null
    ): LocalServerState {
        if (!config.isValidPort()) {
            val err = LocalServerState.Error("Port must be between ${LocalServerConfig.MIN_PORT} and ${LocalServerConfig.MAX_PORT}.")
            _state.value = err
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                eventType = "http_server_start_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.INVALID_CONFIGURATION,
                diagnosticDetails = mapOf("port" to config.port.toString(), "reason" to err.message)
            )
            return err
        }
        if (config.requiresAuth() && config.bearerToken.isBlank()) {
            val err = LocalServerState.Error("Bearer API Token is required when authentication or LAN access is enabled.")
            _state.value = err
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                eventType = "http_server_start_failed",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.HTTP_AUTH_FAILED,
                diagnosticDetails = mapOf("reason" to "missing_bearer_token")
            )
            return err
        }

        var advertisedHost = config.effectiveHostForDisplay()
        if (config.hostMode == LocalServerHostMode.LAN_OPT_IN && lanPreflightProvider != null) {
            val preflight = lanPreflightProvider()
            if (!preflight.lanAvailable) {
                val err = LocalServerState.Error(
                    preflight.reason ?: "LAN mode requires an active Wi-Fi or local network connection."
                )
                _state.value = err
                diagnosticController?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                    eventType = "http_server_start_failed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.WARNING,
                    result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.HTTP_BIND_FAILED,
                    diagnosticDetails = mapOf("reason" to err.message)
                )
                return err
            }
            if (!preflight.lanIpAddress.isNullOrBlank()) {
                advertisedHost = preflight.lanIpAddress
            }
        }

        val current = _state.value
        if (acceptJob?.isActive == true && current is LocalServerState.Running) {
            if (current.hostMode == config.hostMode &&
                (config.port == 0 || current.port == config.port) &&
                current.idleTimeoutMinutes == config.idleTimeoutMinutes
            ) {
                activeConfig = config.copy(port = current.port, advertisedLanIp = advertisedHost)
                _state.value = current.copy(
                    authRequired = config.requiresAuth(),
                    advertisedHost = advertisedHost
                )
                return _state.value
            }
            stop()
        }

        val deferred = launchServer(
            config = config,
            advertisedHost = advertisedHost,
            watchdogCheckIntervalMs = watchdogCheckIntervalMs,
            clockMs = clockMs,
            onAutoStopped = onAutoStopped
        )
        return deferred.await()
    }

    fun updateLiveTokenIfSameBinding(config: LocalServerConfig) {
        val current = _state.value as? LocalServerState.Running ?: return
        if (current.hostMode == config.hostMode && current.port == config.port) {
            activeConfig = config
            _state.value = current.copy(authRequired = config.requiresAuth())
        }
    }

    fun clearAccessLogs() {
        accessLogBuffer.clear()
    }

    private fun launchServer(
        config: LocalServerConfig,
        advertisedHost: String,
        watchdogCheckIntervalMs: Long,
        clockMs: () -> Long,
        onAutoStopped: ((String) -> Unit)?
    ): CompletableDeferred<LocalServerState> {
        val deferred = CompletableDeferred<LocalServerState>()
        startupSignal = deferred
        requestCounter.set(0L)
        inFlightRequests.set(0)
        activeConfig = config

        acceptJob = scope.launch {
            try {
                val bindAddress = InetAddress.getByName(config.hostMode.bindHost)
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(bindAddress, config.port), 16)
                }
                serverSocket = socket
                val startMs = clockMs()
                lastActivityAtMs.set(startMs)

                val running = LocalServerState.Running(
                    host = config.hostMode.bindHost,
                    port = socket.localPort,
                    requestsServed = 0L,
                    lanAccessEnabled = config.hostMode == LocalServerHostMode.LAN_OPT_IN,
                    authRequired = config.requiresAuth(),
                    lastActivityAtMs = startMs,
                    idleTimeoutMinutes = config.idleTimeoutMinutes,
                    hostMode = config.hostMode,
                    advertisedHost = advertisedHost
                )
                activeConfig = config.copy(port = socket.localPort, advertisedLanIp = advertisedHost)
                _state.value = running
                diagnosticController?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                    eventType = "http_server_started",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                    result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                    diagnosticDetails = mapOf(
                        "host" to config.hostMode.bindHost,
                        "port" to socket.localPort.toString(),
                        "host_mode" to config.hostMode.name,
                        "auth_required" to config.requiresAuth().toString(),
                        "idle_timeout_minutes" to config.idleTimeoutMinutes.toString(),
                        "endpoints" to "/health,/v1/models,/v1/runtime,/v1/runtime/status,/v1/runtime/unload,/v1/capabilities,/v1/chat/completions,/v1/completions,/v1/embeddings"
                    )
                )
                deferred.complete(running)

                startIdleWatchdogIfConfigured(
                    idleTimeoutMinutes = config.idleTimeoutMinutes,
                    checkIntervalMs = watchdogCheckIntervalMs.coerceAtLeast(10L),
                    clockMs = clockMs,
                    onAutoStopped = onAutoStopped
                )

                while (isActive && !socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    launch { runCatching { handleClient(client, clockMs) } }
                }
            } catch (e: Exception) {
                val errState = LocalServerState.Error(e.localizedMessage ?: "Failed to bind HTTP server socket.")
                diagnosticController?.record(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                    eventType = "http_server_start_failed",
                    severity = com.quantchat.diagnostics.DiagnosticSeverity.ERROR,
                    result = com.quantchat.diagnostics.DiagnosticResult.FAIL,
                    errorCode = com.quantchat.diagnostics.DiagnosticErrorCode.HTTP_BIND_FAILED,
                    diagnosticDetails = mapOf(
                        "host" to config.hostMode.bindHost,
                        "port" to config.port.toString(),
                        "error" to (e.localizedMessage ?: e::class.simpleName.orEmpty())
                    )
                )
                if (isActive) {
                    _state.value = errState
                }
                deferred.complete(errState)
            }
        }
        return deferred
    }

    private fun startIdleWatchdogIfConfigured(
        idleTimeoutMinutes: Int,
        checkIntervalMs: Long,
        clockMs: () -> Long,
        onAutoStopped: ((String) -> Unit)?
    ) {
        watchdogJob?.cancel()
        if (idleTimeoutMinutes <= 0) {
            watchdogJob = null
            return
        }
        val timeoutMs = idleTimeoutMinutes * 60_000L
        watchdogJob = scope.launch {
            while (isActive && acceptJob?.isActive == true) {
                delay(checkIntervalMs)
                if (inFlightRequests.get() == 0) {
                    val elapsedIdle = clockMs() - lastActivityAtMs.get()
                    if (elapsedIdle >= timeoutMs) {
                        val reason = "Local OpenAI HTTP server auto-stopped after ${idleTimeoutMinutes}m idle."
                        diagnosticController?.record(
                            module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                            eventType = "http_server_watchdog_stopped",
                            severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                            result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                            diagnosticDetails = mapOf(
                                "idle_timeout_minutes" to idleTimeoutMinutes.toString(),
                                "reason" to reason
                            )
                        )
                        stopInternal()
                        onAutoStopped?.invoke(reason)
                        break
                    }
                }
            }
        }
    }

    fun stop() {
        watchdogJob?.cancel()
        watchdogJob = null
        stopInternal()
    }

    private fun stopInternal() {
        val wasRunning = _state.value is LocalServerState.Running || serverSocket != null
        val prevRequests = requestCounter.get()
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        requestCounter.set(0L)
        inFlightRequests.set(0)
        _state.value = LocalServerState.Stopped
        startupSignal?.complete(LocalServerState.Stopped)
        startupSignal = null
        if (wasRunning) {
            diagnosticController?.record(
                module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                eventType = "http_server_stopped",
                severity = com.quantchat.diagnostics.DiagnosticSeverity.INFO,
                result = com.quantchat.diagnostics.DiagnosticResult.PASS,
                diagnosticDetails = mapOf("requests_served" to prevRequests.toString())
            )
        }
    }

    private suspend fun handleClient(socket: Socket, clockMs: () -> Long) {
        inFlightRequests.incrementAndGet()
        val requestStartMs = clockMs()
        var countedAsAuthorized = false
        try {
            socket.use { client ->
                val configSnapshot = activeConfig
                val clientIp = client.inetAddress?.hostAddress ?: "unknown"
                val input = client.getInputStream()
                val headerBlock = readHeadersBlock(input) ?: return
                val lines = headerBlock.split("\r\n")
                val requestLine = lines.firstOrNull() ?: return
                val parts = requestLine.split(" ")
                val method = parts.getOrElse(0) { "GET" }
                val path = parts.getOrElse(1) { "/" }
                val cleanRoute = path.substringBefore('?')
                val httpOpCtx = diagnosticController?.beginOperation(
                    module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
                    operationName = "http_request",
                    metadata = mapOf("method" to method, "route" to cleanRoute)
                )

                var contentLength = 0
                var authorizationHeader: String? = null
                var expectContinue = false
                for (line in lines.drop(1)) {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val headerName = line.substring(0, colon).trim()
                    val headerValue = line.substring(colon + 1).trim()
                    if (headerName.equals("Content-Length", ignoreCase = true)) {
                        contentLength = headerValue.toIntOrNull() ?: 0
                    } else if (headerName.equals("Authorization", ignoreCase = true)) {
                        authorizationHeader = headerValue
                    } else if (headerName.equals("Expect", ignoreCase = true) &&
                        headerValue.equals("100-continue", ignoreCase = true)
                    ) {
                        expectContinue = true
                    }
                }

                val out = BufferedOutputStream(client.getOutputStream())
                val authOutcome = if (configSnapshot.requiresAuth()) {
                    LocalServerTokenGenerator.verifyBearerToken(
                        authorizationHeader = authorizationHeader,
                        expectedToken = configSnapshot.bearerToken
                    )
                } else {
                    RequestAuthOutcome.ALLOWED_NO_AUTH
                }

                if (authOutcome == RequestAuthOutcome.REJECTED_MISSING_TOKEN ||
                    authOutcome == RequestAuthOutcome.REJECTED_INVALID_TOKEN
                ) {
                    val msg = if (authOutcome == RequestAuthOutcome.REJECTED_MISSING_TOKEN) {
                        "Missing Bearer API Token in Authorization header."
                    } else {
                        "Invalid Bearer API Token."
                    }
                    writeBufferedResponse(
                        out = out,
                        result = HttpRouteResult(
                            statusCode = 401,
                            statusText = "Unauthorized",
                            body = """{"error":{"message":"$msg","type":"authentication_error","code":"invalid_api_key"}}"""
                        ),
                        extraHeaders = mapOf("WWW-Authenticate" to "Bearer realm=\"QuantChat Local API\"")
                    )
                    val durMs = clockMs() - requestStartMs
                    accessLogBuffer.record(
                        timestampMs = requestStartMs,
                        clientIp = clientIp,
                        method = method,
                        path = path,
                        statusCode = 401,
                        durationMs = durMs,
                        authOutcome = authOutcome
                    )
                    recordHttpDiagnostic(httpOpCtx, method, cleanRoute, 401, durMs, authOutcome)
                    return
                }

                countedAsAuthorized = true
                recordAuthorizedActivity(clockMs())

                if (contentLength > MAX_REQUEST_BYTES || contentLength < 0) {
                    val payloadTooLarge = HttpRouteResult(
                        statusCode = 413,
                        statusText = "Payload Too Large",
                        body = """{"error":{"message":"Request body exceeds 1MB limit.","type":"invalid_request_error","code":"payload_too_large"}}"""
                    )
                    writeBufferedResponse(out, payloadTooLarge)
                    val durMs = clockMs() - requestStartMs
                    accessLogBuffer.record(
                        timestampMs = requestStartMs,
                        clientIp = clientIp,
                        method = method,
                        path = path,
                        statusCode = 413,
                        durationMs = durMs,
                        authOutcome = authOutcome
                    )
                    recordHttpDiagnostic(httpOpCtx, method, cleanRoute, 413, durMs, authOutcome)
                    return
                }

                if (expectContinue && contentLength > 0) {
                    out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }

                val bodyString = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var offset = 0
                    while (offset < contentLength) {
                        val read = input.read(buf, offset, contentLength - offset)
                        if (read == -1) break
                        offset += read
                    }
                    String(buf, 0, offset, Charsets.UTF_8)
                } else {
                    ""
                }

                val result = router.routeRequest(method, path, bodyString)
                val streamFn = result.sseStream
                if (streamFn == null) {
                    writeBufferedResponse(out, result)
                    val durMs = clockMs() - requestStartMs
                    accessLogBuffer.record(
                        timestampMs = requestStartMs,
                        clientIp = clientIp,
                        method = method,
                        path = path,
                        statusCode = result.statusCode,
                        durationMs = durMs,
                        authOutcome = authOutcome
                    )
                    recordHttpDiagnostic(httpOpCtx, method, cleanRoute, result.statusCode, durMs, authOutcome)
                    return
                }

                val headers = buildString {
                    append("HTTP/1.1 ${result.statusCode} ${result.statusText}\r\n")
                    append("Content-Type: ${result.contentType}\r\n")
                    append("Cache-Control: no-cache\r\n")
                    append("Connection: close\r\n")
                    append("Transfer-Encoding: chunked\r\n\r\n")
                }
                out.write(headers.toByteArray(Charsets.UTF_8))
                out.flush()

                val disconnectMonitor = result.onClientDisconnect?.let { onDisconnect ->
                    scope.launch {
                        runCatching {
                            val b = input.read()
                            if (b == -1) {
                                onDisconnect()
                            }
                        }.onFailure {
                            runCatching { onDisconnect() }
                        }
                    }
                }

                try {
                    val sseWriter = object : SseEventWriter {
                        override suspend fun sendData(jsonPayload: String): Boolean {
                            lastActivityAtMs.set(clockMs())
                            return writeChunk(out, "data: $jsonPayload\n\n")
                        }

                        override suspend fun sendDone(): Boolean {
                            lastActivityAtMs.set(clockMs())
                            return writeChunk(out, "data: [DONE]\n\n")
                        }
                    }
                    streamFn(sseWriter)
                    runCatching {
                        out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        out.flush()
                    }
                } finally {
                    disconnectMonitor?.cancel()
                    val durMs = clockMs() - requestStartMs
                    accessLogBuffer.record(
                        timestampMs = requestStartMs,
                        clientIp = clientIp,
                        method = method,
                        path = path,
                        statusCode = result.statusCode,
                        durationMs = durMs,
                        authOutcome = authOutcome
                    )
                    recordHttpDiagnostic(httpOpCtx, method, cleanRoute, result.statusCode, durMs, authOutcome)
                }
            }
        } finally {
            if (countedAsAuthorized) {
                lastActivityAtMs.set(clockMs())
            }
            inFlightRequests.decrementAndGet()
        }
    }

    private fun recordHttpDiagnostic(
        opCtx: com.quantchat.diagnostics.DiagnosticOperationContext?,
        method: String,
        route: String,
        statusCode: Int,
        durationMs: Long,
        authOutcome: RequestAuthOutcome
    ) {
        val ctrl = diagnosticController ?: return
        val sev = when {
            statusCode == 401 -> com.quantchat.diagnostics.DiagnosticSeverity.WARNING
            statusCode >= 500 -> com.quantchat.diagnostics.DiagnosticSeverity.ERROR
            statusCode >= 400 -> com.quantchat.diagnostics.DiagnosticSeverity.WARNING
            else -> com.quantchat.diagnostics.DiagnosticSeverity.INFO
        }
        val res = when {
            statusCode in 200..299 -> com.quantchat.diagnostics.DiagnosticResult.PASS
            else -> com.quantchat.diagnostics.DiagnosticResult.FAIL
        }
        val errCode = when (statusCode) {
            401 -> com.quantchat.diagnostics.DiagnosticErrorCode.HTTP_AUTH_FAILED
            503 -> com.quantchat.diagnostics.DiagnosticErrorCode.HTTP_SERVER_BUSY
            in 400..599 -> com.quantchat.diagnostics.DiagnosticErrorCode.NETWORK_ERROR
            else -> com.quantchat.diagnostics.DiagnosticErrorCode.NONE
        }
        ctrl.record(
            module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
            eventType = if (statusCode == 401) "http_request_auth_rejected" else "http_request_completed",
            severity = sev,
            result = res,
            errorCode = errCode,
            operationContext = opCtx,
            durationMs = durationMs.coerceAtLeast(0L),
            diagnosticDetails = mapOf(
                "method" to method,
                "route" to route,
                "status_code" to statusCode.toString(),
                "auth_outcome" to authOutcome.name
            )
        )
        ctrl.metrics?.recordDuration(
            metricId = com.quantchat.diagnostics.DiagnosticMetricId.HTTP_REQUEST_LATENCY_MS,
            durationMs = durationMs.coerceAtLeast(0L),
            operationId = opCtx?.operationId,
            tags = mapOf("route" to route, "status" to statusCode.toString())
        )
        ctrl.metrics?.incrementCounter(
            counterName = "http_requests_total",
            module = com.quantchat.diagnostics.DiagnosticSubsystem.LOCAL_HTTP_API,
            operationId = opCtx?.operationId
        )
    }

    private fun recordAuthorizedActivity(nowMs: Long) {
        val total = requestCounter.incrementAndGet()
        lastActivityAtMs.set(nowMs)
        val prev = _state.value as? LocalServerState.Running ?: return
        _state.value = prev.copy(
            requestsServed = total,
            lastActivityAtMs = nowMs
        )
    }

    private fun readHeadersBlock(input: InputStream): String? {
        val baos = ByteArrayOutputStream(512)
        var prev1 = 0
        var prev2 = 0
        var prev3 = 0
        var count = 0
        while (count < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString(Charsets.UTF_8.name())
            }
            baos.write(b)
            count++
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                return baos.toString(Charsets.UTF_8.name()).trimEnd('\r', '\n')
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
        return null
    }

    private fun writeBufferedResponse(
        out: BufferedOutputStream,
        result: HttpRouteResult,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bodyBytes = result.body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ${result.statusCode} ${result.statusText}\r\n")
            append("Content-Type: ${result.contentType}\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            for ((k, v) in extraHeaders) {
                append("$k: $v\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.UTF_8))
        out.write(bodyBytes)
        out.flush()
    }

    private fun writeChunk(out: BufferedOutputStream, payload: String): Boolean {
        return runCatching {
            val bytes = payload.toByteArray(Charsets.UTF_8)
            val header = "${bytes.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII)
            out.write(header)
            out.write(bytes)
            out.write("\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            true
        }.getOrElse { false }
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val LAN_BIND_HOST = "0.0.0.0"
        const val DEFAULT_PORT = 8080
        const val DEFAULT_WATCHDOG_CHECK_MS = 15_000L
        private const val MAX_REQUEST_BYTES = 1_048_576
        private const val MAX_HEADER_BYTES = 16_384
    }
}
