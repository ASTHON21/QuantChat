package com.example.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.provider.OpenableColumns
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.quantchat.diagnostics.DiagnosticController
import com.quantchat.diagnostics.DiagnosticErrorCode
import com.quantchat.diagnostics.DiagnosticOperationContext
import com.quantchat.diagnostics.DiagnosticResult
import com.quantchat.diagnostics.DiagnosticSeverity
import com.quantchat.diagnostics.DiagnosticSubsystem
import com.quantchat.engine.core.AcceleratorPreference
import com.quantchat.engine.core.CpuScheduleMode
import com.quantchat.engine.core.MmapLifecycleRegistry
import com.quantchat.model.DownloadCheckpointManifest
import com.quantchat.model.DownloadCheckpointStore
import com.quantchat.model.ModelFileLifecycleManager
import com.quantchat.model.ModelFileVerifier
import com.quantchat.model.SafeDeleteOutcome
import com.quantchat.model.StorageCheckResult
import com.quantchat.model.StorageSpaceChecker
import com.quantchat.model.StorageSpaceSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import com.quantchat.server.LanNetworkPreflight
import com.quantchat.server.LocalHttpServer
import com.quantchat.server.LocalServerConfig
import com.quantchat.server.LocalServerTokenGenerator
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

private val Context.hfDataStore by preferencesDataStore(name = "quantchat_hf_prefs")
private val KEY_HF_TOKEN = stringPreferencesKey("hf_access_token")
private val KEY_SYSTEM_PROMPT = stringPreferencesKey("llama_system_prompt")
private val KEY_THREADS = intPreferencesKey("llama_threads")
private val KEY_CONTEXT_SIZE = intPreferencesKey("llama_context_size")
private val KEY_MAX_TOKENS = intPreferencesKey("llama_max_tokens")
private val KEY_TEMPERATURE = floatPreferencesKey("llama_temperature")
private val KEY_LAST_LOADED_FILE = stringPreferencesKey("llama_last_loaded_file")
private val KEY_SCHEDULE_MODE = stringPreferencesKey("cpu_schedule_mode")
private val KEY_AUTO_THERMAL_DOWNSHIFT = booleanPreferencesKey("auto_thermal_downshift")
private val KEY_MANUAL_THREADS_OVERRIDE = intPreferencesKey("manual_threads_override")
private val KEY_CALIBRATED_OPTIMAL_THREADS = intPreferencesKey("calibrated_optimal_threads")
private val KEY_CALIBRATED_DEVICE_SIG = stringPreferencesKey("calibrated_device_sig")
private val KEY_ACCELERATOR_PREFERENCE = stringPreferencesKey("accelerator_preference")
private val KEY_AUTO_GPU_OFFLOAD = booleanPreferencesKey("auto_gpu_offload")
private val KEY_MANUAL_GPU_LAYERS = intPreferencesKey("manual_gpu_layers")
private val KEY_LOCAL_SERVER_PORT = intPreferencesKey("local_server_port")
private val KEY_LOCAL_SERVER_LAN_ENABLED = booleanPreferencesKey("local_server_lan_enabled")
private val KEY_LOCAL_SERVER_TOKEN_ON_LOOPBACK = booleanPreferencesKey("local_server_token_on_loopback")
private val KEY_LOCAL_SERVER_BEARER_TOKEN = stringPreferencesKey("local_server_bearer_token")
private val KEY_LOCAL_SERVER_IDLE_MINUTES = intPreferencesKey("local_server_idle_minutes")
private val KEY_THEME_MODE = stringPreferencesKey("app_theme_mode")

class HfAuthRequiredException(message: String) : IOException(message)
class HfNetworkException(message: String) : IOException(message)
class InsufficientStorageException(
    message: String,
    val requiredMb: Long,
    val availableMb: Long
) : IOException(message)

data class DownloadProgressSample(
    val bytesDownloaded: Long,
    val totalBytes: Long,
    val speedBytesPerSec: Long,
    val etaSeconds: Int,
    val completed: Boolean = false,
    val verifiedSha256: String? = null
)

class HuggingFaceModelRepository(private val context: Context) {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val modelsDir: File
        get() = File(context.filesDir, "models").apply {
            if (!exists()) mkdirs()
        }

    val modelsDirectory: File
        get() = modelsDir

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    var diagnosticController: DiagnosticController? = null

    val hfTokenFlow: Flow<String> = context.hfDataStore.data.map { prefs ->
        prefs[KEY_HF_TOKEN].orEmpty()
    }

    val inferenceSettingsFlow: Flow<InferenceSettings> = context.hfDataStore.data.map { prefs ->
        val savedModeName = prefs[KEY_SCHEDULE_MODE]
        val scheduleMode = CpuScheduleMode.entries.firstOrNull { it.name == savedModeName }
            ?: CpuScheduleMode.BALANCED
        val savedAccelName = prefs[KEY_ACCELERATOR_PREFERENCE]
        val acceleratorPref = AcceleratorPreference.entries.firstOrNull { it.name == savedAccelName }
            ?: AcceleratorPreference.AUTO
        val manualOverride = prefs[KEY_MANUAL_THREADS_OVERRIDE]?.coerceIn(1, 12)
        val calibratedThreads = prefs[KEY_CALIBRATED_OPTIMAL_THREADS]?.coerceIn(1, 12)
        InferenceSettings(
            systemPrompt = prefs[KEY_SYSTEM_PROMPT] ?: InferenceSettings.DEFAULT_SYSTEM_PROMPT,
            threads = (prefs[KEY_THREADS] ?: 4).coerceIn(1, 12),
            contextSize = (prefs[KEY_CONTEXT_SIZE] ?: 2048).coerceIn(512, 8192),
            maxTokens = (prefs[KEY_MAX_TOKENS] ?: 512).coerceIn(64, 4096),
            temperature = (prefs[KEY_TEMPERATURE] ?: 0.3f).coerceIn(0f, 1.5f),
            lastLoadedDiskFileName = prefs[KEY_LAST_LOADED_FILE],
            scheduleMode = scheduleMode,
            autoThermalDownshift = prefs[KEY_AUTO_THERMAL_DOWNSHIFT] ?: true,
            manualThreadsOverride = manualOverride,
            calibratedOptimalThreads = calibratedThreads,
            calibratedDeviceSignature = prefs[KEY_CALIBRATED_DEVICE_SIG],
            acceleratorPreference = acceleratorPref,
            autoGpuLayerOffload = prefs[KEY_AUTO_GPU_OFFLOAD] ?: true,
            manualGpuLayers = (prefs[KEY_MANUAL_GPU_LAYERS] ?: 0).coerceIn(0, 128),
            localServerPort = (prefs[KEY_LOCAL_SERVER_PORT] ?: LocalHttpServer.DEFAULT_PORT)
                .coerceIn(LocalServerConfig.MIN_PORT, LocalServerConfig.MAX_PORT),
            localServerLanEnabled = prefs[KEY_LOCAL_SERVER_LAN_ENABLED] ?: false,
            localServerRequireTokenOnLoopback = prefs[KEY_LOCAL_SERVER_TOKEN_ON_LOOPBACK] ?: false,
            localServerBearerToken = prefs[KEY_LOCAL_SERVER_BEARER_TOKEN].orEmpty(),
            localServerIdleTimeoutMinutes = (prefs[KEY_LOCAL_SERVER_IDLE_MINUTES]
                ?: LocalServerConfig.DEFAULT_IDLE_TIMEOUT_MINUTES).coerceIn(0, 240),
            themeMode = AppThemeMode.entries.firstOrNull { it.name == prefs[KEY_THEME_MODE] }
                ?: AppThemeMode.SYSTEM
        )
    }

    suspend fun saveHfToken(token: String) {
        context.hfDataStore.edit { prefs ->
            val trimmed = token.trim()
            if (trimmed.isEmpty()) {
                prefs.remove(KEY_HF_TOKEN)
            } else {
                prefs[KEY_HF_TOKEN] = trimmed
            }
        }
    }

    suspend fun saveInferenceSettings(settings: InferenceSettings) {
        context.hfDataStore.edit { prefs ->
            prefs[KEY_SYSTEM_PROMPT] = settings.systemPrompt.trim().ifEmpty {
                InferenceSettings.DEFAULT_SYSTEM_PROMPT
            }
            prefs[KEY_THREADS] = settings.threads.coerceIn(1, 12)
            prefs[KEY_CONTEXT_SIZE] = settings.contextSize
            prefs[KEY_MAX_TOKENS] = settings.maxTokens
            prefs[KEY_TEMPERATURE] = settings.temperature
            if (settings.lastLoadedDiskFileName.isNullOrBlank()) {
                prefs.remove(KEY_LAST_LOADED_FILE)
            } else {
                prefs[KEY_LAST_LOADED_FILE] = settings.lastLoadedDiskFileName
            }
            prefs[KEY_SCHEDULE_MODE] = settings.scheduleMode.name
            prefs[KEY_AUTO_THERMAL_DOWNSHIFT] = settings.autoThermalDownshift
            if (settings.manualThreadsOverride == null) {
                prefs.remove(KEY_MANUAL_THREADS_OVERRIDE)
            } else {
                prefs[KEY_MANUAL_THREADS_OVERRIDE] = settings.manualThreadsOverride.coerceIn(1, 12)
            }
            if (settings.calibratedOptimalThreads == null || settings.calibratedDeviceSignature.isNullOrBlank()) {
                prefs.remove(KEY_CALIBRATED_OPTIMAL_THREADS)
                prefs.remove(KEY_CALIBRATED_DEVICE_SIG)
            } else {
                prefs[KEY_CALIBRATED_OPTIMAL_THREADS] = settings.calibratedOptimalThreads.coerceIn(1, 12)
                prefs[KEY_CALIBRATED_DEVICE_SIG] = settings.calibratedDeviceSignature
            }
            prefs[KEY_ACCELERATOR_PREFERENCE] = settings.acceleratorPreference.name
            prefs[KEY_AUTO_GPU_OFFLOAD] = settings.autoGpuLayerOffload
            prefs[KEY_MANUAL_GPU_LAYERS] = settings.manualGpuLayers.coerceIn(0, 128)
            prefs[KEY_LOCAL_SERVER_PORT] = settings.localServerPort
                .coerceIn(LocalServerConfig.MIN_PORT, LocalServerConfig.MAX_PORT)
            prefs[KEY_LOCAL_SERVER_LAN_ENABLED] = settings.localServerLanEnabled
            prefs[KEY_LOCAL_SERVER_TOKEN_ON_LOOPBACK] = settings.localServerRequireTokenOnLoopback
            if (settings.localServerBearerToken.isBlank()) {
                prefs.remove(KEY_LOCAL_SERVER_BEARER_TOKEN)
            } else {
                prefs[KEY_LOCAL_SERVER_BEARER_TOKEN] = settings.localServerBearerToken.trim()
            }
            prefs[KEY_LOCAL_SERVER_IDLE_MINUTES] = settings.localServerIdleTimeoutMinutes.coerceIn(0, 240)
            prefs[KEY_THEME_MODE] = settings.themeMode.name
        }
    }

    suspend fun saveThemeMode(mode: AppThemeMode) {
        context.hfDataStore.edit { prefs ->
            prefs[KEY_THEME_MODE] = mode.name
        }
    }

    suspend fun saveLocalServerPreferences(
        port: Int,
        lanEnabled: Boolean,
        requireTokenOnLoopback: Boolean,
        bearerToken: String,
        idleTimeoutMinutes: Int
    ) {
        context.hfDataStore.edit { prefs ->
            prefs[KEY_LOCAL_SERVER_PORT] = port.coerceIn(LocalServerConfig.MIN_PORT, LocalServerConfig.MAX_PORT)
            prefs[KEY_LOCAL_SERVER_LAN_ENABLED] = lanEnabled
            prefs[KEY_LOCAL_SERVER_TOKEN_ON_LOOPBACK] = requireTokenOnLoopback
            val cleanToken = bearerToken.trim()
            if (cleanToken.isEmpty()) {
                prefs.remove(KEY_LOCAL_SERVER_BEARER_TOKEN)
            } else {
                prefs[KEY_LOCAL_SERVER_BEARER_TOKEN] = cleanToken
            }
            prefs[KEY_LOCAL_SERVER_IDLE_MINUTES] = idleTimeoutMinutes.coerceIn(0, 240)
        }
    }

    suspend fun ensureLocalServerToken(): String {
        var resolved = ""
        context.hfDataStore.edit { prefs ->
            val existing = prefs[KEY_LOCAL_SERVER_BEARER_TOKEN].orEmpty().trim()
            resolved = existing.ifEmpty { LocalServerTokenGenerator.generateToken() }
            prefs[KEY_LOCAL_SERVER_BEARER_TOKEN] = resolved
        }
        return resolved
    }

    suspend fun saveCalibratedThreads(optimalThreads: Int, deviceSignature: String) {
        context.hfDataStore.edit { prefs ->
            prefs[KEY_CALIBRATED_OPTIMAL_THREADS] = optimalThreads.coerceIn(1, 12)
            prefs[KEY_CALIBRATED_DEVICE_SIG] = deviceSignature
            prefs[KEY_THREADS] = optimalThreads.coerceIn(1, 12)
        }
    }

    suspend fun saveLastLoadedModel(diskFileName: String?) {
        context.hfDataStore.edit { prefs ->
            if (diskFileName.isNullOrBlank()) {
                prefs.remove(KEY_LAST_LOADED_FILE)
            } else {
                prefs[KEY_LAST_LOADED_FILE] = diskFileName
            }
        }
    }

    fun resolveLocalFile(diskFileName: String): File? {
        val target = File(modelsDir, diskFileName)
        return target.takeIf { it.exists() && it.isFile }
    }

    fun inspectStorageSpace(): StorageSpaceSnapshot =
        StorageSpaceChecker.inspectStorage(modelsDir)

    fun checkStorageForBytes(totalTargetBytes: Long, existingPartialBytes: Long = 0L): StorageCheckResult =
        StorageSpaceChecker.checkSpaceForBytes(modelsDir, totalTargetBytes, existingPartialBytes)

    suspend fun importLocalGgufUri(uri: Uri): LocalWeightFile = withContext(Dispatchers.IO) {
        val opCtx = diagnosticController?.beginOperation(
            module = DiagnosticSubsystem.MODEL_MANAGER,
            operationName = "model_import_saf"
        )
        val resolver = context.contentResolver
        var displayName = "imported_model.gguf"
        var declaredSize = 0L

        try {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                    if (sizeIdx >= 0) {
                        declaredSize = cursor.getLong(sizeIdx)
                    }
                }
            }

            if (!displayName.endsWith(".gguf", ignoreCase = true)) {
                throw IOException("Selected file \"$displayName\" is not a .gguf model file.")
            }

            if (declaredSize > 0L) {
                val space = StorageSpaceChecker.checkSpaceForBytes(modelsDir, declaredSize)
                if (!space.hasEnoughSpace) {
                    val reqMb = (space.totalRequiredWithBufferBytes / (1024L * 1024L)).coerceAtLeast(1L)
                    val availMb = (space.availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
                    throw InsufficientStorageException(
                        message = "Insufficient storage to import $displayName (~${reqMb}MB needed with safety buffer, ${availMb}MB available).",
                        requiredMb = reqMb,
                        availableMb = availMb
                    )
                }
            }

            val safeLeaf = displayName.substringAfterLast("/").replace(Regex("[^A-Za-z0-9._-]"), "_")
            val diskName = "local__$safeLeaf"
            val finalFile = File(modelsDir, diskName)
            val partFile = File(modelsDir, "$diskName.part")

            if (MmapLifecycleRegistry.hasActiveMappings(finalFile)) {
                throw IOException("Cannot overwrite $safeLeaf while it has active mmap mappings. Unload the model first.")
            }

            val partWriteLock = MmapLifecycleRegistry.acquireExclusiveWriteLock(partFile)
                ?: throw IOException("Another write operation is already active for $safeLeaf.")
            val finalWriteLock = MmapLifecycleRegistry.acquireExclusiveWriteLock(finalFile)
            if (finalWriteLock == null) {
                MmapLifecycleRegistry.releaseExclusiveWriteLock(partWriteLock)
                throw IOException("Target model $safeLeaf is locked or mapped; unload before importing.")
            }

            try {
                resolver.openInputStream(uri)?.use { input ->
                    val header = ByteArray(4)
                    val headerRead = input.read(header)
                    val isGgufMagic = headerRead == 4 &&
                        header[0] == 'G'.code.toByte() &&
                        header[1] == 'G'.code.toByte() &&
                        header[2] == 'U'.code.toByte() &&
                        header[3] == 'F'.code.toByte()
                    if (!isGgufMagic) {
                        throw IOException("Invalid GGUF header in \"$displayName\". Make sure this is an uncorrupted GGUF checkpoint.")
                    }

                    FileOutputStream(partFile, false).use { out ->
                        out.write(header, 0, 4)
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buffer)
                            if (read == -1) break
                            out.write(buffer, 0, read)
                        }
                        out.flush()
                    }
                } ?: throw IOException("Unable to open selected file stream.")

                val verification = ModelFileVerifier.verifyComplete(
                    file = partFile,
                    expectedSizeBytes = declaredSize.takeIf { it > 0L },
                    expectedSha256 = null,
                    computeSha256 = true
                )
                if (!verification.isValid) {
                    runCatching { partFile.delete() }
                    throw IOException(verification.failureReason ?: "Imported GGUF failed integrity verification.")
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw IOException("Failed to finalize imported model in app storage.")
                }
                DownloadCheckpointStore.writeVerifiedManifest(finalFile, verification)

                val savedManifest = DownloadCheckpointStore.readVerifiedManifest(finalFile)
                val importedSize = finalFile.length().coerceAtLeast(declaredSize)
                diagnosticController?.record(
                    module = DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "model_imported_saf",
                    severity = DiagnosticSeverity.INFO,
                    result = DiagnosticResult.PASS,
                    operationContext = opCtx,
                    durationMs = opCtx?.elapsedMs(),
                    diagnosticDetails = mapOf(
                        "file" to safeLeaf,
                        "size_bytes" to importedSize.toString(),
                        "sha256_prefix" to (verification.actualSha256?.take(12) ?: "")
                    )
                )
                LocalWeightFile(
                    diskFileName = finalFile.name,
                    displayFileName = safeLeaf,
                    repoId = "Local Import",
                    sizeBytes = importedSize,
                    isPartial = false,
                    downloadUrl = null,
                    expectedSha256 = verification.actualSha256,
                    verifiedManifest = savedManifest
                )
            } finally {
                MmapLifecycleRegistry.releaseExclusiveWriteLock(finalWriteLock)
                MmapLifecycleRegistry.releaseExclusiveWriteLock(partWriteLock)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            val errCode = when {
                e is InsufficientStorageException -> DiagnosticErrorCode.INSUFFICIENT_STORAGE
                msg.contains("mmap", ignoreCase = true) || msg.contains("locked", ignoreCase = true) -> DiagnosticErrorCode.FILE_LOCK_CONTENTION
                msg.contains("integrity", ignoreCase = true) -> DiagnosticErrorCode.VERIFICATION_FAILED
                else -> DiagnosticErrorCode.INVALID_ARTIFACT
            }
            diagnosticController?.record(
                module = DiagnosticSubsystem.MODEL_MANAGER,
                eventType = "model_import_failed",
                severity = DiagnosticSeverity.ERROR,
                result = DiagnosticResult.FAIL,
                errorCode = errCode,
                operationContext = opCtx,
                durationMs = opCtx?.elapsedMs(),
                diagnosticDetails = mapOf(
                    "file" to displayName,
                    "reason" to (e.message ?: e.javaClass.simpleName)
                )
            )
            throw e
        }
    }

    fun isNetworkConnected(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun checkLanPreflight(): LanNetworkPreflight {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return LanNetworkPreflight(false, null, "ConnectivityManager unavailable.")
        val network = cm.activeNetwork
            ?: return LanNetworkPreflight(false, null, "No active network interface detected. Connect to Wi-Fi before enabling LAN access.")
        val caps = cm.getNetworkCapabilities(network)
            ?: return LanNetworkPreflight(false, null, "Unable to inspect network capabilities.")
        val hasLocalTransport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (!hasLocalTransport) {
            return LanNetworkPreflight(
                lanAvailable = false,
                lanIpAddress = null,
                reason = "LAN access requires Wi-Fi or Ethernet (blocked on cellular-only connections)."
            )
        }
        val linkProps = cm.getLinkProperties(network)
        val linkIpv4 = linkProps?.linkAddresses
            ?.mapNotNull { it.address as? Inet4Address }
            ?.firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
            ?.hostAddress
            ?: linkProps?.linkAddresses
                ?.mapNotNull { it.address as? Inet4Address }
                ?.firstOrNull { !it.isLoopbackAddress }
                ?.hostAddress
            ?: findSiteLocalIpv4FromInterfaces()

        return LanNetworkPreflight(
            lanAvailable = true,
            lanIpAddress = linkIpv4,
            reason = null
        )
    }

    private fun findSiteLocalIpv4FromInterfaces(): String? =
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return@runCatching addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()

    suspend fun searchGgufModels(query: String, token: String?): List<HubModelItem> =
        withContext(Dispatchers.IO) {
            val opCtx = diagnosticController?.beginOperation(
                module = DiagnosticSubsystem.MODEL_MANAGER,
                operationName = "hub_model_search",
                metadata = mapOf("query_length" to query.trim().length.toString())
            )
            if (!isNetworkConnected()) {
                diagnosticController?.record(
                    module = DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "hub_search_failed",
                    severity = DiagnosticSeverity.WARNING,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf("reason" to "network_offline")
                )
                throw HfNetworkException("No active internet connection. Connect to Wi-Fi or cellular data to search Hugging Face Hub.")
            }
            val encoded = URLEncoder.encode(query.trim(), "UTF-8")
            val url = "https://huggingface.co/api/models?search=$encoded&filter=gguf&sort=downloads&direction=-1&limit=15"
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
            if (!token.isNullOrBlank()) {
                reqBuilder.header("Authorization", "Bearer ${token.trim()}")
            }

            try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        diagnosticController?.record(
                            module = DiagnosticSubsystem.MODEL_MANAGER,
                            eventType = "hub_search_failed",
                            severity = DiagnosticSeverity.ERROR,
                            result = DiagnosticResult.FAIL,
                            errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                            operationContext = opCtx,
                            durationMs = opCtx?.elapsedMs(),
                            diagnosticDetails = mapOf("http_code" to resp.code.toString())
                        )
                        throw HfNetworkException("Hugging Face Hub returned HTTP ${resp.code}.")
                    }
                    val body = resp.body?.string().orEmpty()
                    val arr = JSONArray(body)
                    val items = buildList {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val repoId = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                            val author = repoId.substringBefore("/", "huggingface")
                            val shortName = repoId.substringAfter("/", repoId)
                            val gatedRaw = obj.opt("gated")
                            val isGated = gatedRaw != null && gatedRaw != false && gatedRaw != JSONObject.NULL && gatedRaw.toString() != "false"
                            val downloads = obj.optLong("downloads", 0L)
                            val likes = obj.optLong("likes", 0L)
                            val inferredParams = inferParamsLabel(shortName)
                            add(
                                HubModelItem(
                                    id = "hub_${repoId.replace("/", "_")}",
                                    displayName = shortName,
                                    paramsLabel = inferredParams,
                                    repoId = repoId,
                                    authorOrg = author,
                                    summary = "Official / Hub GGUF repository · ${formatCompactCount(downloads)} downloads · ${formatCompactCount(likes)} likes",
                                    isGated = isGated,
                                    isCurated = false,
                                    downloadsCount = downloads,
                                    likesCount = likes
                                )
                            )
                        }
                    }
                    diagnosticController?.record(
                        module = DiagnosticSubsystem.MODEL_MANAGER,
                        eventType = "hub_search_completed",
                        severity = DiagnosticSeverity.INFO,
                        result = DiagnosticResult.PASS,
                        operationContext = opCtx,
                        durationMs = opCtx?.elapsedMs(),
                        diagnosticDetails = mapOf(
                            "result_count" to items.size.toString(),
                            "authenticated" to (!token.isNullOrBlank()).toString()
                        )
                    )
                    items
                }
            } catch (e: HfNetworkException) {
                throw e
            } catch (e: Exception) {
                diagnosticController?.record(
                    module = DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "hub_search_failed",
                    severity = DiagnosticSeverity.ERROR,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                    operationContext = opCtx,
                    durationMs = opCtx?.elapsedMs(),
                    diagnosticDetails = mapOf("reason" to (e.message ?: e.javaClass.simpleName))
                )
                throw e
            }
        }

    suspend fun fetchModelGgufFiles(repoId: String, token: String?): List<ModelFileArtifact> =
        withContext(Dispatchers.IO) {
            val opCtx = diagnosticController?.beginOperation(
                module = DiagnosticSubsystem.MODEL_MANAGER,
                operationName = "repo_metadata_fetch",
                metadata = mapOf("repo_id" to repoId)
            )
            if (!isNetworkConnected()) {
                diagnosticController?.record(
                    module = DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "repo_metadata_failed",
                    severity = DiagnosticSeverity.WARNING,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                    operationContext = opCtx,
                    diagnosticDetails = mapOf("repo_id" to repoId, "reason" to "network_offline")
                )
                throw HfNetworkException("Network offline. Connect to inspect repository files.")
            }
            val url = "https://huggingface.co/api/models/$repoId?blobs=true"
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
            if (!token.isNullOrBlank()) {
                reqBuilder.header("Authorization", "Bearer ${token.trim()}")
            }

            try {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        diagnosticController?.record(
                            module = DiagnosticSubsystem.MODEL_MANAGER,
                            eventType = "repo_metadata_failed",
                            severity = DiagnosticSeverity.WARNING,
                            result = DiagnosticResult.FAIL,
                            errorCode = DiagnosticErrorCode.PERMISSION_DENIED,
                            operationContext = opCtx,
                            durationMs = opCtx?.elapsedMs(),
                            diagnosticDetails = mapOf("repo_id" to repoId, "http_code" to resp.code.toString())
                        )
                        throw HfAuthRequiredException("Repository $repoId requires a Hugging Face Access Token (HTTP ${resp.code}).")
                    }
                    if (!resp.isSuccessful) {
                        diagnosticController?.record(
                            module = DiagnosticSubsystem.MODEL_MANAGER,
                            eventType = "repo_metadata_failed",
                            severity = DiagnosticSeverity.ERROR,
                            result = DiagnosticResult.FAIL,
                            errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                            operationContext = opCtx,
                            durationMs = opCtx?.elapsedMs(),
                            diagnosticDetails = mapOf("repo_id" to repoId, "http_code" to resp.code.toString())
                        )
                        throw HfNetworkException("Failed to inspect $repoId (HTTP ${resp.code}).")
                    }
                    val body = resp.body?.string().orEmpty()
                    val json = JSONObject(body)
                    val gatedVal = json.opt("gated")
                    val isGated = gatedVal != null && gatedVal != false && gatedVal != JSONObject.NULL && gatedVal.toString() != "false"

                    val siblings = json.optJSONArray("siblings") ?: JSONArray()
                    val artifacts = mutableListOf<ModelFileArtifact>()
                    for (i in 0 until siblings.length()) {
                        val fileObj = siblings.optJSONObject(i) ?: continue
                        val rfilename = fileObj.optString("rfilename")
                        if (!rfilename.endsWith(".gguf", ignoreCase = true)) continue
                        val lfsObj = fileObj.optJSONObject("lfs")
                        val sizeBytes = lfsObj?.optLong("size", 0L)?.takeIf { it > 0L }
                            ?: fileObj.optLong("size", 0L)
                        val lfsSha256 = lfsObj?.optString("oid")?.takeIf {
                            it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F' }
                        }?.lowercase(Locale.US)
                        val quantTag = extractQuantTag(rfilename)
                        val downloadUrl = "https://huggingface.co/$repoId/resolve/main/$rfilename"
                        artifacts.add(
                            ModelFileArtifact(
                                repoId = repoId,
                                rfilename = rfilename,
                                sizeBytes = sizeBytes,
                                quantTag = quantTag,
                                downloadUrl = downloadUrl,
                                sha256 = lfsSha256
                            )
                        )
                    }

                    if (artifacts.isEmpty() && isGated && token.isNullOrBlank()) {
                        diagnosticController?.record(
                            module = DiagnosticSubsystem.MODEL_MANAGER,
                            eventType = "repo_metadata_failed",
                            severity = DiagnosticSeverity.WARNING,
                            result = DiagnosticResult.FAIL,
                            errorCode = DiagnosticErrorCode.PERMISSION_DENIED,
                            operationContext = opCtx,
                            durationMs = opCtx?.elapsedMs(),
                            diagnosticDetails = mapOf("repo_id" to repoId, "gated" to "true")
                        )
                        throw HfAuthRequiredException("Repository $repoId is gated. Add a Hugging Face Access Token to view/download files.")
                    }

                    diagnosticController?.record(
                        module = DiagnosticSubsystem.MODEL_MANAGER,
                        eventType = "repo_metadata_retrieved",
                        severity = DiagnosticSeverity.INFO,
                        result = DiagnosticResult.PASS,
                        operationContext = opCtx,
                        durationMs = opCtx?.elapsedMs(),
                        diagnosticDetails = mapOf(
                            "repo_id" to repoId,
                            "artifact_count" to artifacts.size.toString(),
                            "gated" to isGated.toString()
                        )
                    )
                    artifacts.sortedWith(
                        compareBy<ModelFileArtifact> { quantSortRank(it.quantTag) }
                            .thenBy { it.sizeBytes }
                    )
                }
            } catch (e: HfAuthRequiredException) {
                throw e
            } catch (e: HfNetworkException) {
                throw e
            } catch (e: Exception) {
                diagnosticController?.record(
                    module = DiagnosticSubsystem.MODEL_MANAGER,
                    eventType = "repo_metadata_failed",
                    severity = DiagnosticSeverity.ERROR,
                    result = DiagnosticResult.FAIL,
                    errorCode = DiagnosticErrorCode.NETWORK_ERROR,
                    operationContext = opCtx,
                    durationMs = opCtx?.elapsedMs(),
                    diagnosticDetails = mapOf("repo_id" to repoId, "reason" to (e.message ?: e.javaClass.simpleName))
                )
                throw e
            }
        }

    suspend fun streamDownloadFile(
        repoId: String,
        rfilename: String,
        downloadUrl: String,
        token: String?,
        expectedTotalBytes: Long = 0L,
        expectedSha256: String? = null,
        modelId: String = repoId,
        modelDisplayName: String = rfilename,
        operationContext: DiagnosticOperationContext? = null,
        onProgress: (DownloadProgressSample) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (!isNetworkConnected()) {
            throw HfNetworkException("Network unavailable. Check connection and resume download.")
        }

        val safeDiskBase = buildDiskFileName(repoId, rfilename)
        val finalFile = File(modelsDir, safeDiskBase)
        val partFile = File(modelsDir, "$safeDiskBase.part")

        if (MmapLifecycleRegistry.hasActiveMappings(finalFile)) {
            throw IOException("Cannot overwrite $rfilename while active mmap mappings exist. Unload the active model first.")
        }

        val partWriteLock = MmapLifecycleRegistry.acquireExclusiveWriteLock(partFile)
            ?: throw IOException("Download file $rfilename is already locked by another operation.")

        try {
            val savedCheckpoint = DownloadCheckpointStore.readCheckpoint(partFile)
            val resolvedTotalExpected = expectedTotalBytes.takeIf { it > 0L }
                ?: savedCheckpoint?.expectedTotalBytes?.takeIf { it > 0L }
                ?: 0L
            val resolvedSha256 = expectedSha256?.takeIf { it.isNotBlank() }
                ?: savedCheckpoint?.expectedSha256

            var existingBytes = if (partFile.exists()) partFile.length() else 0L
            if (resolvedTotalExpected > 0L && existingBytes > resolvedTotalExpected) {
                runCatching { FileOutputStream(partFile, false).use { it.channel.truncate(0L) } }
                existingBytes = 0L
            }

            if (resolvedTotalExpected > 0L) {
                val spaceCheck = StorageSpaceChecker.checkSpaceForBytes(
                    modelsDir = modelsDir,
                    totalTargetBytes = resolvedTotalExpected,
                    existingPartialBytes = existingBytes
                )
                if (!spaceCheck.hasEnoughSpace) {
                    val reqMb = (spaceCheck.totalRequiredWithBufferBytes / (1024L * 1024L)).coerceAtLeast(1L)
                    val availMb = (spaceCheck.availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
                    throw InsufficientStorageException(
                        message = "Not enough device storage for $rfilename (~${reqMb}MB needed incl. safety buffer, ${availMb}MB free).",
                        requiredMb = reqMb,
                        availableMb = availMb
                    )
                }
            }

            val reqBuilder = Request.Builder()
                .url(downloadUrl)
                .header("User-Agent", "QuantChat-Android/1.0")
            if (!token.isNullOrBlank()) {
                reqBuilder.header("Authorization", "Bearer ${token.trim()}")
            }
            if (existingBytes > 0L) {
                reqBuilder.header("Range", "bytes=$existingBytes-")
                savedCheckpoint?.etag?.takeIf { it.isNotBlank() }?.let { etag ->
                    reqBuilder.header("If-Range", etag)
                }
            }

            val call = client.newCall(reqBuilder.build())
            activeCall = call

            var lastBytesWritten = existingBytes
            var currentTotalBytes = resolvedTotalExpected
            var responseEtag = savedCheckpoint?.etag

            DownloadCheckpointStore.writeCheckpoint(
                partFile,
                DownloadCheckpointManifest(
                    repoId = repoId,
                    rfilename = rfilename,
                    modelId = modelId,
                    modelDisplayName = modelDisplayName,
                    downloadUrl = downloadUrl,
                    expectedTotalBytes = currentTotalBytes,
                    expectedSha256 = resolvedSha256,
                    etag = responseEtag,
                    bytesOnDisk = existingBytes
                )
            )

            try {
                call.execute().use { resp ->
                    if (resp.code == 401 || resp.code == 403) {
                        throw HfAuthRequiredException(
                            "Authorization required (HTTP ${resp.code}) for $repoId. Save your Hugging Face Access Token with gated model access, or use the open GGUF mirror."
                        )
                    }

                    responseEtag = resp.header("ETag") ?: responseEtag

                    if (resp.code == 416 && existingBytes > 0L) {
                        diagnosticController?.record(
                            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                            eventType = "download_resumed",
                            severity = DiagnosticSeverity.INFO,
                            result = DiagnosticResult.RECOVERED,
                            operationContext = operationContext,
                            diagnosticDetails = mapOf(
                                "file" to rfilename,
                                "existing_bytes" to existingBytes.toString(),
                                "range_mode" to "416_range_complete",
                                "http_code" to "416"
                            )
                        )
                        val verification = ModelFileVerifier.verifyComplete(
                            file = partFile,
                            expectedSizeBytes = currentTotalBytes.takeIf { it > 0L },
                            expectedSha256 = resolvedSha256,
                            computeSha256 = !resolvedSha256.isNullOrBlank()
                        )
                        if (verification.isValid) {
                            diagnosticController?.record(
                                module = DiagnosticSubsystem.MODEL_MANAGER,
                                eventType = "model_sha256_verified",
                                severity = DiagnosticSeverity.INFO,
                                result = DiagnosticResult.PASS,
                                operationContext = operationContext,
                                diagnosticDetails = mapOf(
                                    "file" to rfilename,
                                    "sha256_verified" to (!resolvedSha256.isNullOrBlank()).toString(),
                                    "sha256_prefix" to (verification.actualSha256?.take(12) ?: ""),
                                    "actual_bytes" to partFile.length().toString()
                                )
                            )
                            promoteVerifiedPartToFinal(partFile, finalFile, verification)
                            onProgress(
                                DownloadProgressSample(
                                    bytesDownloaded = finalFile.length(),
                                    totalBytes = finalFile.length(),
                                    speedBytesPerSec = 0L,
                                    etaSeconds = 0,
                                    completed = true,
                                    verifiedSha256 = verification.actualSha256
                                )
                            )
                            return@withContext
                        } else {
                            diagnosticController?.recordImmediate(
                                module = DiagnosticSubsystem.MODEL_MANAGER,
                                eventType = "model_verification_failed",
                                severity = DiagnosticSeverity.ERROR,
                                result = DiagnosticResult.FAIL,
                                errorCode = DiagnosticErrorCode.VERIFICATION_FAILED,
                                operationContext = operationContext,
                                diagnosticDetails = mapOf(
                                    "file" to rfilename,
                                    "reason" to (verification.failureReason ?: "416 verification failed")
                                )
                            )
                            // Local partial range does not match a valid complete GGUF; reset & fail cleanly for retry
                            runCatching { FileOutputStream(partFile, false).use { it.channel.truncate(0L) } }
                            throw HfNetworkException(
                                verification.failureReason ?: "HTTP 416 range mismatch; cleared partial cache for clean restart."
                            )
                        }
                    }

                    if (!resp.isSuccessful) {
                        throw HfNetworkException("Download failed with HTTP ${resp.code}.")
                    }

                    val body = resp.body ?: throw HfNetworkException("Empty response stream from server.")
                    val contentLength = body.contentLength()
                    val contentRangeStart = parseContentRangeStart(resp.header("Content-Range"))
                    val isPartialAppend = resp.code == 206 && existingBytes > 0L &&
                        (contentRangeStart == null || contentRangeStart == existingBytes)
                    val startOffset = if (isPartialAppend) existingBytes else 0L
                    if (existingBytes > 0L) {
                        diagnosticController?.record(
                            module = DiagnosticSubsystem.DOWNLOAD_MANAGER,
                            eventType = "download_resumed",
                            severity = DiagnosticSeverity.INFO,
                            result = if (isPartialAppend) DiagnosticResult.RECOVERED else DiagnosticResult.WARNING,
                            operationContext = operationContext,
                            diagnosticDetails = mapOf(
                                "file" to rfilename,
                                "existing_bytes" to existingBytes.toString(),
                                "range_mode" to if (isPartialAppend) "206_append" else "200_reset",
                                "http_code" to resp.code.toString()
                            )
                        )
                    }
                    val totalFromRange = parseContentRangeTotal(resp.header("Content-Range"))
                    val totalBytes = when {
                        totalFromRange != null && totalFromRange > 0L -> totalFromRange
                        contentLength > 0L -> startOffset + contentLength
                        currentTotalBytes > 0L -> currentTotalBytes
                        else -> 0L
                    }
                    currentTotalBytes = totalBytes

                    if (totalBytes > 0L) {
                        val runtimeSpace = StorageSpaceChecker.checkSpaceForBytes(
                            modelsDir = modelsDir,
                            totalTargetBytes = totalBytes,
                            existingPartialBytes = startOffset
                        )
                        if (!runtimeSpace.hasEnoughSpace) {
                            val reqMb = (runtimeSpace.totalRequiredWithBufferBytes / (1024L * 1024L)).coerceAtLeast(1L)
                            val availMb = (runtimeSpace.availableBytes / (1024L * 1024L)).coerceAtLeast(0L)
                            throw InsufficientStorageException(
                                message = "Insufficient device storage (~${reqMb}MB needed incl. safety buffer, ${availMb}MB free).",
                                requiredMb = reqMb,
                                availableMb = availMb
                            )
                        }
                    }

                    DownloadCheckpointStore.writeCheckpoint(
                        partFile,
                        DownloadCheckpointManifest(
                            repoId = repoId,
                            rfilename = rfilename,
                            modelId = modelId,
                            modelDisplayName = modelDisplayName,
                            downloadUrl = downloadUrl,
                            expectedTotalBytes = totalBytes,
                            expectedSha256 = resolvedSha256,
                            etag = responseEtag,
                            bytesOnDisk = startOffset
                        )
                    )

                    val buffer = ByteArray(32 * 1024)
                    var downloaded = startOffset
                    var windowStartNs = System.nanoTime()
                    var windowBytes = 0L
                    var lastEmitMs = 0L
                    var lastCheckpointMs = System.currentTimeMillis()
                    var latestSpeed = 0L

                    FileOutputStream(partFile, isPartialAppend).use { out ->
                        body.byteStream().use { input ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                downloaded += read
                                lastBytesWritten = downloaded
                                windowBytes += read

                                val nowMs = System.currentTimeMillis()
                                val elapsedNs = System.nanoTime() - windowStartNs
                                if (elapsedNs >= 500_000_000L) {
                                    latestSpeed = ((windowBytes * 1_000_000_000.0) / elapsedNs).toLong()
                                    windowStartNs = System.nanoTime()
                                    windowBytes = 0L
                                }

                                if (nowMs - lastCheckpointMs >= 2000L) {
                                    lastCheckpointMs = nowMs
                                    DownloadCheckpointStore.writeCheckpoint(
                                        partFile,
                                        DownloadCheckpointManifest(
                                            repoId = repoId,
                                            rfilename = rfilename,
                                            modelId = modelId,
                                            modelDisplayName = modelDisplayName,
                                            downloadUrl = downloadUrl,
                                            expectedTotalBytes = totalBytes,
                                            expectedSha256 = resolvedSha256,
                                            etag = responseEtag,
                                            bytesOnDisk = downloaded,
                                            updatedAtMs = nowMs
                                        )
                                    )
                                }

                                if (nowMs - lastEmitMs >= 200L) {
                                    lastEmitMs = nowMs
                                    val remaining = (totalBytes - downloaded).coerceAtLeast(0L)
                                    val eta = if (latestSpeed > 0L && totalBytes > 0L) {
                                        (remaining / latestSpeed).toInt()
                                    } else 0
                                    onProgress(
                                        DownloadProgressSample(
                                            bytesDownloaded = downloaded,
                                            totalBytes = totalBytes,
                                            speedBytesPerSec = latestSpeed,
                                            etaSeconds = eta,
                                            completed = false
                                        )
                                    )
                                }
                            }
                            out.flush()
                        }
                    }

                    val verification = ModelFileVerifier.verifyComplete(
                        file = partFile,
                        expectedSizeBytes = totalBytes.takeIf { it > 0L },
                        expectedSha256 = resolvedSha256,
                        computeSha256 = !resolvedSha256.isNullOrBlank()
                    )
                    if (!verification.isValid) {
                        diagnosticController?.recordImmediate(
                            module = DiagnosticSubsystem.MODEL_MANAGER,
                            eventType = "model_verification_failed",
                            severity = DiagnosticSeverity.ERROR,
                            result = DiagnosticResult.FAIL,
                            errorCode = DiagnosticErrorCode.VERIFICATION_FAILED,
                            operationContext = operationContext,
                            diagnosticDetails = mapOf(
                                "file" to rfilename,
                                "expected_bytes" to totalBytes.toString(),
                                "actual_bytes" to partFile.length().toString(),
                                "reason" to (verification.failureReason ?: "Downloaded GGUF failed integrity check")
                            )
                        )
                        DownloadCheckpointStore.writeCheckpoint(
                            partFile,
                            DownloadCheckpointManifest(
                                repoId = repoId,
                                rfilename = rfilename,
                                modelId = modelId,
                                modelDisplayName = modelDisplayName,
                                downloadUrl = downloadUrl,
                                expectedTotalBytes = totalBytes,
                                expectedSha256 = resolvedSha256,
                                etag = responseEtag,
                                bytesOnDisk = partFile.length()
                            )
                        )
                        throw IOException(verification.failureReason ?: "Downloaded GGUF failed integrity check.")
                    }

                    diagnosticController?.record(
                        module = DiagnosticSubsystem.MODEL_MANAGER,
                        eventType = "model_sha256_verified",
                        severity = DiagnosticSeverity.INFO,
                        result = DiagnosticResult.PASS,
                        operationContext = operationContext,
                        diagnosticDetails = mapOf(
                            "file" to rfilename,
                            "sha256_verified" to (!resolvedSha256.isNullOrBlank()).toString(),
                            "sha256_prefix" to (verification.actualSha256?.take(12) ?: ""),
                            "expected_bytes" to totalBytes.toString(),
                            "actual_bytes" to partFile.length().toString()
                        )
                    )
                    promoteVerifiedPartToFinal(partFile, finalFile, verification)

                    onProgress(
                        DownloadProgressSample(
                            bytesDownloaded = finalFile.length(),
                            totalBytes = finalFile.length(),
                            speedBytesPerSec = latestSpeed,
                            etaSeconds = 0,
                            completed = true,
                            verifiedSha256 = verification.actualSha256
                        )
                    )
                }
            } catch (e: CancellationException) {
                if (partFile.exists()) {
                    DownloadCheckpointStore.writeCheckpoint(
                        partFile,
                        DownloadCheckpointManifest(
                            repoId = repoId,
                            rfilename = rfilename,
                            modelId = modelId,
                            modelDisplayName = modelDisplayName,
                            downloadUrl = downloadUrl,
                            expectedTotalBytes = currentTotalBytes,
                            expectedSha256 = resolvedSha256,
                            etag = responseEtag,
                            bytesOnDisk = partFile.length().coerceAtLeast(lastBytesWritten)
                        )
                    )
                }
                throw e
            } catch (e: Exception) {
                if (partFile.exists()) {
                    DownloadCheckpointStore.writeCheckpoint(
                        partFile,
                        DownloadCheckpointManifest(
                            repoId = repoId,
                            rfilename = rfilename,
                            modelId = modelId,
                            modelDisplayName = modelDisplayName,
                            downloadUrl = downloadUrl,
                            expectedTotalBytes = currentTotalBytes,
                            expectedSha256 = resolvedSha256,
                            etag = responseEtag,
                            bytesOnDisk = partFile.length().coerceAtLeast(lastBytesWritten)
                        )
                    )
                }
                throw e
            } finally {
                activeCall = null
            }
        } finally {
            MmapLifecycleRegistry.releaseExclusiveWriteLock(partWriteLock)
        }
    }

    private fun promoteVerifiedPartToFinal(
        partFile: File,
        finalFile: File,
        verification: com.quantchat.model.ModelVerificationResult
    ) {
        if (MmapLifecycleRegistry.hasActiveMappings(finalFile)) {
            throw IOException("Cannot replace ${finalFile.name} while active mmap mappings exist.")
        }
        val finalWriteLock = MmapLifecycleRegistry.acquireExclusiveWriteLock(finalFile)
            ?: throw IOException("Target file ${finalFile.name} is locked or actively mapped.")
        try {
            if (finalFile.exists() && !finalFile.delete()) {
                throw IOException("Unable to overwrite existing ${finalFile.name}.")
            }
            if (!partFile.renameTo(finalFile)) {
                throw IOException("Failed to finalize downloaded weight file.")
            }
            DownloadCheckpointStore.checkpointFileForPart(partFile).takeIf { it.exists() }?.delete()
            DownloadCheckpointStore.writeVerifiedManifest(finalFile, verification)
        } finally {
            MmapLifecycleRegistry.releaseExclusiveWriteLock(finalWriteLock)
        }
    }

    fun restorePendingPartialDownload(): DownloadCheckpointManifest? {
        val parts = modelsDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".gguf.part") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        for (part in parts) {
            val manifest = DownloadCheckpointStore.readCheckpoint(part)
            if (manifest != null) {
                return manifest.copy(bytesOnDisk = part.length())
            }
        }
        return null
    }

    fun cancelActiveHttpCall() {
        activeCall?.cancel()
        activeCall = null
    }

    fun listLocalWeightFiles(): List<LocalWeightFile> {
        val files = modelsDir.listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && (it.name.endsWith(".gguf") || it.name.endsWith(".gguf.part")) }
            .sortedByDescending { it.lastModified() }
            .map { file ->
                val isPart = file.name.endsWith(".part")
                val stripped = if (isPart) file.name.removeSuffix(".part") else file.name
                val repoPart = stripped.substringBefore("__", "local")
                val filePart = stripped.substringAfter("__", stripped)
                val repoId = when {
                    repoPart == "local" -> "Local Import"
                    else -> repoPart.replace("_slash_", "/")
                }
                val checkpoint = if (isPart) DownloadCheckpointStore.readCheckpoint(file) else null
                val verified = if (!isPart) DownloadCheckpointStore.readVerifiedManifest(file) else null
                val url = checkpoint?.downloadUrl ?: if (repoId.contains("/")) {
                    "https://huggingface.co/$repoId/resolve/main/$filePart"
                } else null
                LocalWeightFile(
                    diskFileName = file.name,
                    displayFileName = filePart,
                    repoId = checkpoint?.repoId?.takeIf { it.isNotBlank() } ?: repoId,
                    sizeBytes = file.length(),
                    isPartial = isPart,
                    downloadUrl = url,
                    expectedTotalBytes = checkpoint?.expectedTotalBytes?.takeIf { it > 0L }
                        ?: verified?.expectedSizeBytes,
                    expectedSha256 = checkpoint?.expectedSha256 ?: verified?.expectedSha256 ?: verified?.actualSha256,
                    verifiedManifest = verified,
                    hasActiveMmapLease = !isPart && MmapLifecycleRegistry.hasActiveMappings(file)
                )
            }
    }

    fun deleteLocalWeightFileSafely(diskFileName: String): SafeDeleteOutcome {
        val target = File(modelsDir, diskFileName)
        return ModelFileLifecycleManager.deleteSafely(target)
    }

    fun deleteLocalWeightFile(diskFileName: String): Boolean =
        deleteLocalWeightFileSafely(diskFileName) is SafeDeleteOutcome.Deleted

    private fun parseContentRangeStart(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val match = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)").find(header) ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val match = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+)").find(header) ?: return null
        return match.groupValues[3].toLongOrNull()
    }

    private fun buildDiskFileName(repoId: String, rfilename: String): String {
        val safeRepo = repoId.replace("/", "_slash_")
        val leaf = rfilename.substringAfterLast("/")
        return "${safeRepo}__$leaf"
    }

    private fun extractQuantTag(filename: String): String {
        val upper = filename.uppercase(Locale.US)
        val regex = Regex("(IQ[1-4]_[A-Z0-9_]+|Q[2-8]_[A-Z0-9_]+|BF16|F16|FP16|F32)")
        return regex.find(upper)?.value ?: "GGUF"
    }

    private fun quantSortRank(quantTag: String): Int = when {
        quantTag.contains("Q4_K_M") -> 0
        quantTag.contains("Q4_0") -> 1
        quantTag.contains("Q4_K_S") -> 2
        quantTag.contains("Q5_K_M") -> 3
        quantTag.contains("Q8_0") -> 4
        quantTag.contains("Q3_K") -> 5
        quantTag.contains("F16") || quantTag.contains("BF16") -> 8
        else -> 6
    }

    private fun inferParamsLabel(name: String): String {
        val regex = Regex("(\\d+(?:\\.\\d+)?[Bb])")
        return regex.find(name)?.value?.uppercase(Locale.US) ?: "GGUF"
    }

    private fun formatCompactCount(count: Long): String = when {
        count >= 1_000_000 -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
        count >= 1_000 -> String.format(Locale.US, "%.1fK", count / 1_000.0)
        else -> count.toString()
    }
}
