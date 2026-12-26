package com.gonura.motocamcasco.sync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.core.app.NotificationCompat
import com.gonura.motocamcasco.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class PingResult(
    val ok: Boolean,
    val serverUrl: String,
    val hostName: String = "",
    val freeSpaceText: String = "",
    val latencyMs: Long = 0L,
    val error: String = ""
)

data class SyncProgressState(
    val isSyncing: Boolean = false,
    val currentFile: String = "",
    val currentIndex: Int = 0,
    val totalPending: Int = 0,
    val filePercent: Int = 0,
    val statusLine: String = ""
)

data class SyncBatchResult(
    val ok: Boolean,
    val uploadedCount: Int = 0,
    val skippedCount: Int = 0,
    val failedCount: Int = 0,
    val serverUsed: String = "",
    val needsTailscale: Boolean = false,
    val message: String
)

private data class LocalVideoEntry(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long
)

private data class RemoteInventory(
    val files: Map<String, Long>,
    val partials: Map<String, Long>
)

object CloudSyncManager {

    private const val TAG = "MotoCamSync"
    private val syncingLock = AtomicBoolean(false)

    private val _progress = MutableStateFlow(SyncProgressState())
    val progress: StateFlow<SyncProgressState> = _progress.asStateFlow()

    suspend fun pingServer(rawUrl: String, apiKey: String, timeoutMs: Int = 3500): PingResult = withContext(Dispatchers.IO) {
        val baseUrl = CloudSyncConfig.normalizeUrl(rawUrl)
        if (baseUrl.isEmpty()) {
            return@withContext PingResult(ok = false, serverUrl = "", error = "URL vacía")
        }
        val t0 = SystemClock.elapsedRealtime()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$baseUrl/api/ping").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                useCaches = false
                setRequestProperty("Connection", "close")
                if (apiKey.isNotBlank()) setRequestProperty("X-Api-Key", apiKey)
            }
            val code = conn.responseCode
            val latency = SystemClock.elapsedRealtime() - t0
            if (code == HttpURLConnection.HTTP_UNAUTHORIZED) {
                return@withContext PingResult(false, baseUrl, latencyMs = latency, error = "Clave API incorrecta")
            }
            if (code !in 200..299) {
                return@withContext PingResult(false, baseUrl, latencyMs = latency, error = "HTTP $code")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val host = json.optString("host", "Servidor")
            val freeBytes = json.optLong("free_bytes", 0L)
            PingResult(
                ok = json.optBoolean("ok", true),
                serverUrl = baseUrl,
                hostName = host,
                freeSpaceText = formatGb(freeBytes),
                latencyMs = latency
            )
        } catch (e: Exception) {
            Log.w(TAG, "pingServer($baseUrl) falló: ${e.javaClass.simpleName}: ${e.message}")
            PingResult(false, baseUrl, error = e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private suspend fun pingWithRetry(rawUrl: String, apiKey: String, timeoutMs: Int, attempts: Int = 2): PingResult {
        var last = PingResult(false, rawUrl, error = "Sin respuesta")
        repeat(attempts) { idx ->
            last = pingServer(rawUrl, apiKey, timeoutMs + idx * 1500)
            if (last.ok) return last
        }
        return last
    }

    suspend fun testConnection(context: Context, config: CloudSyncConfig): String {
        val active = _progress.value
        if (active.isSyncing) {
            return "Conectado y sincronizando ahora mismo · ${active.statusLine}"
        }
        val appCtx = context.applicationContext
        val primary = config.primaryUrl
        val fallback = config.fallbackUrl
        val sameHomeSubnet = isOnSameHomeSubnet(appCtx, primary)

        val p1 = if (primary.isNotBlank()) pingWithRetry(primary, config.apiKey, timeoutMs = 3500, attempts = 2) else null
        if (p1?.ok == true) {
            val label = if (primary.contains("100.")) "Tailscale OK" else "Red de casa OK"
            return "$label · ${p1.hostName} (${p1.latencyMs} ms · ${p1.freeSpaceText})"
        }

        val vpnOn = isVpnActive(appCtx)
        if (fallback.isNotBlank()) {
            val isFallbackTs = fallback.contains("100.")
            if (!isFallbackTs || vpnOn) {
                val p2 = pingWithRetry(fallback, config.apiKey, timeoutMs = 4000, attempts = 1)
                if (p2.ok) {
                    val label = if (isFallbackTs) "Tailscale OK" else "Respaldo OK"
                    return "$label · ${p2.hostName} (${p2.latencyMs} ms · ${p2.freeSpaceText})"
                }
                if (vpnOn && !sameHomeSubnet) {
                    return "Tailscale activo pero tu PC no responde (${p2.error}). Verifica MotoSync en Windows."
                }
            }
        }

        if (sameHomeSubnet) {
            return "Estás en el Wi-Fi de tu casa, pero no responde $primary (${p1?.error ?: "tiempo agotado"}). Verifica que MotoSync esté abierto en tu PC."
        }

        val hasTsUrl = fallback.contains("100.") || primary.contains("100.")
        return if (!vpnOn && hasTsUrl) {
            "No estás en la red de tu casa. Activa Tailscale para conectar con tu PC."
        } else {
            "Sin conexión a ${primary.ifBlank { fallback }}: ${p1?.error ?: "revisa red"}"
        }
    }

    suspend fun syncVideoLibrary(
        context: Context,
        forceManual: Boolean,
        onProgressNotify: ((SyncProgressState) -> Unit)? = null
    ): SyncBatchResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val syncPrefs = CloudSyncPreferences(appCtx)
        val config = syncPrefs.loadConfig()

        if (!config.hasServerConfigured) {
            return@withContext SyncBatchResult(
                ok = false,
                message = "Configura la IP/URL del servidor en Ajustes primero"
            )
        }

        if (!forceManual && !config.autoSyncOnWifi) {
            return@withContext SyncBatchResult(ok = true, message = "Auto-sync desactivado")
        }

        if (config.wifiOnly && !isOnWifiOrUnmetered(appCtx)) {
            return@withContext SyncBatchResult(
                ok = false,
                message = "Esperando conexión Wi-Fi para sincronizar"
            )
        }

        if (!syncingLock.compareAndSet(false, true)) {
            return@withContext SyncBatchResult(ok = false, message = "Sincronización ya en curso")
        }

        fun publish(state: SyncProgressState) {
            _progress.value = state
            onProgressNotify?.invoke(state)
        }

        try {
            publish(SyncProgressState(isSyncing = true, statusLine = "Detectando red de casa o Tailscale..."))

            val localItems = queryLocalVideos(appCtx)
            val alreadySynced = syncPrefs.getSyncedFiles()
            val unsyncedEstimate = localItems.count { !alreadySynced.contains(it.name) }

            val resolved = resolveReachableServer(appCtx, config)
            if (resolved == null) {
                val vpnOn = isVpnActive(appCtx)
                val sameHome = isOnSameHomeSubnet(appCtx, config.primaryUrl)
                val hasTailscaleUrl = config.fallbackUrl.contains("100.") || config.primaryUrl.contains("100.")
                val needsTs = !sameHome && !vpnOn && hasTailscaleUrl
                val msg = when {
                    sameHome -> "En Wi-Fi de casa, pero MotoSync no responde en tu PC (${config.primaryUrl})"
                    needsTs -> "No estás en la red de tu casa. Activa Tailscale para sincronizar con tu PC."
                    else -> "Servidor no alcanzable (verifica tu PC encendido o Tailscale)"
                }
                syncPrefs.saveLastSyncSummary(msg)
                if (needsTs && (forceManual || unsyncedEstimate > 0)) {
                    notifyTailscaleNeeded(appCtx, syncPrefs, unsyncedEstimate.coerceAtLeast(1), force = forceManual)
                }
                return@withContext SyncBatchResult(ok = false, needsTailscale = needsTs, message = msg)
            }

            val (activePing, viaLabel) = resolved
            val inventory = fetchRemoteInventory(activePing.serverUrl, config.apiKey)

            val pending = mutableListOf<LocalVideoEntry>()
            var skipped = 0

            for (item in localItems) {
                val remoteSize = inventory.files[item.name]
                if (remoteSize != null && remoteSize > 0L && (item.sizeBytes <= 0L || remoteSize == item.sizeBytes)) {
                    syncPrefs.markFileSynced(item.name)
                    skipped++
                } else {
                    pending.add(item)
                }
            }

            if (pending.isEmpty()) {
                val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
                val msg = "Todo respaldado en ${activePing.hostName} ($viaLabel · $stamp)"
                syncPrefs.saveLastSyncSummary(msg)
                return@withContext SyncBatchResult(
                    ok = true,
                    uploadedCount = 0,
                    skippedCount = skipped,
                    serverUsed = activePing.hostName,
                    message = msg
                )
            }

            var uploaded = 0
            var failed = 0

            pending.forEachIndexed { idx, item ->
                val partialOffset = inventory.partials[item.name]?.takeIf { it in 1L until item.sizeBytes } ?: 0L
                val initPct = if (item.sizeBytes > 0L) ((partialOffset * 100L) / item.sizeBytes).toInt().coerceIn(0, 99) else 0
                val resumeTag = if (partialOffset > 0L) " (reanudando $initPct%)" else ""

                publish(
                    SyncProgressState(
                        isSyncing = true,
                        currentFile = item.name,
                        currentIndex = idx + 1,
                        totalPending = pending.size,
                        filePercent = initPct,
                        statusLine = "Subiendo ${idx + 1}/${pending.size}$resumeTag: ${item.name}"
                    )
                )

                val ok = uploadStream(
                    context = appCtx,
                    baseUrl = activePing.serverUrl,
                    apiKey = config.apiKey,
                    uri = item.uri,
                    fileName = item.name,
                    declaredSize = item.sizeBytes,
                    initialResumeOffset = partialOffset
                ) { pct ->
                    publish(
                        SyncProgressState(
                            isSyncing = true,
                            currentFile = item.name,
                            currentIndex = idx + 1,
                            totalPending = pending.size,
                            filePercent = pct,
                            statusLine = "Subiendo ${idx + 1}/${pending.size} ($pct%): ${item.name}"
                        )
                    )
                }

                if (ok) {
                    uploaded++
                    syncPrefs.markFileSynced(item.name)
                    if (config.deleteAfterSync) {
                        try { appCtx.contentResolver.delete(item.uri, null, null) } catch (_: Exception) {}
                    }
                } else {
                    failed++
                }
            }

            val stamp = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            val summary = if (failed == 0) {
                "Subidos $uploaded video(s) a ${activePing.hostName} ($viaLabel · $stamp)"
            } else {
                "Subidos $uploaded, pendientes $failed ($stamp)"
            }
            syncPrefs.saveLastSyncSummary(summary)
            SyncBatchResult(
                ok = failed == 0,
                uploadedCount = uploaded,
                skippedCount = skipped,
                failedCount = failed,
                serverUsed = activePing.hostName,
                message = summary
            )
        } finally {
            syncingLock.set(false)
            _progress.value = SyncProgressState(isSyncing = false)
        }
    }

    private fun queryLocalVideos(context: Context): List<LocalVideoEntry> {
        val list = mutableListOf<LocalVideoEntry>()
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.SIZE
        )
        val selection: String
        val args: Array<String>
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Video.Media.IS_PENDING} = 0"
            args = arrayOf("%MotoCamCasco%")
        } else {
            selection = "${MediaStore.Video.Media.DATA} LIKE ?"
            args = arrayOf("%MotoCamCasco%")
        }
        try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                "${MediaStore.Video.Media.DATE_ADDED} ASC"
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                    val name = c.getString(nameCol) ?: continue
                    val size = c.getLong(sizeCol)
                    if (size > 0L) {
                        list.add(LocalVideoEntry(uri, name, size))
                    }
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    private suspend fun resolveReachableServer(
        context: Context,
        config: CloudSyncConfig
    ): Pair<PingResult, String>? {
        if (config.primaryUrl.isNotBlank()) {
            val isPrimaryTailscale = config.primaryUrl.contains("100.")
            val p1 = pingWithRetry(config.primaryUrl, config.apiKey, timeoutMs = if (isPrimaryTailscale) 3500 else 3000, attempts = 2)
            if (p1.ok) return p1 to (if (isPrimaryTailscale) "Tailscale" else "Red de casa")
        }
        if (config.fallbackUrl.isNotBlank()) {
            val isFallbackTailscale = config.fallbackUrl.contains("100.")
            if (!isFallbackTailscale || isVpnActive(context)) {
                val p2 = pingWithRetry(config.fallbackUrl, config.apiKey, timeoutMs = 4000, attempts = 1)
                if (p2.ok) return p2 to (if (isFallbackTailscale) "Tailscale" else "Respaldo")
            }
        }
        return null
    }

    fun isOnSameHomeSubnet(context: Context, rawPrimaryUrl: String): Boolean {
        val normalized = CloudSyncConfig.normalizeUrl(rawPrimaryUrl)
        if (normalized.isEmpty()) return false
        val host = try {
            URL(normalized).host
        } catch (_: Exception) {
            return false
        }
        if (host.startsWith("100.")) return false
        val targetBytes = parseIpv4(host) ?: return false

        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return try {
            @Suppress("DEPRECATION")
            val networks = cm.allNetworks.ifEmpty { listOfNotNull(cm.activeNetwork).toTypedArray() }
            networks.any { net ->
                val caps = cm.getNetworkCapabilities(net) ?: return@any false
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@any false
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) return@any false
                val lp = cm.getLinkProperties(net) ?: return@any false
                lp.linkAddresses.any { la ->
                    val addr = la.address as? Inet4Address ?: return@any false
                    val prefix = la.prefixLength.coerceIn(8, 32)
                    sameSubnet(addr.address, targetBytes, prefix)
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun parseIpv4(host: String): ByteArray? {
        val parts = host.split(".")
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun sameSubnet(a: ByteArray, b: ByteArray, prefixLen: Int): Boolean {
        if (a.size != 4 || b.size != 4) return false
        val mask = if (prefixLen == 0) 0 else (-1 shl (32 - prefixLen))
        val ai = ((a[0].toInt() and 0xFF) shl 24) or ((a[1].toInt() and 0xFF) shl 16) or
            ((a[2].toInt() and 0xFF) shl 8) or (a[3].toInt() and 0xFF)
        val bi = ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
        return (ai and mask) == (bi and mask)
    }

    fun isVpnActive(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return try {
            @Suppress("DEPRECATION")
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (_: Exception) {
            val active = cm.activeNetwork ?: return false
            cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    private fun notifyTailscaleNeeded(
        context: Context,
        prefs: CloudSyncPreferences,
        pendingCount: Int,
        force: Boolean
    ) {
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLastTailscalePromptMs() < 30 * 60 * 1000L) return
        prefs.setLastTailscalePromptMs(now)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channelId = "motocamcasco_sync_alerts"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "Avisos de respaldo Wi-Fi / Tailscale",
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }

        val launchTailscale = context.packageManager.getLaunchIntentForPackage("com.tailscale.ipn")
            ?: context.packageManager.getLaunchIntentForPackage(context.packageName)
        val pendingIntent = launchTailscale?.let { intent ->
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            PendingIntent.getActivity(
                context,
                702,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val notif = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_cloud_upload)
            .setContentTitle("Activa Tailscale para respaldar ($pendingCount)")
            .setContentText("No estás en la red de tu casa. Toca para abrir Tailscale y subir tus videos a tu PC.")
            .setAutoCancel(true)
            .apply { if (pendingIntent != null) setContentIntent(pendingIntent) }
            .build()

        try {
            nm.notify(7020, notif)
        } catch (_: SecurityException) {
        }
    }

    private fun fetchRemoteInventory(baseUrl: String, apiKey: String): RemoteInventory {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$baseUrl/api/files?type=video").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 8000
                useCaches = false
                setRequestProperty("Connection", "close")
                if (apiKey.isNotBlank()) setRequestProperty("X-Api-Key", apiKey)
            }
            if (conn.responseCode !in 200..299) return RemoteInventory(emptyMap(), emptyMap())
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            val filesMap = HashMap<String, Long>()
            root.optJSONObject("files")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    filesMap[k] = obj.optLong(k, 0L)
                }
            }
            val partialsMap = HashMap<String, Long>()
            root.optJSONObject("partials")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    partialsMap[k] = obj.optLong(k, 0L)
                }
            }
            RemoteInventory(filesMap, partialsMap)
        } catch (_: Exception) {
            RemoteInventory(emptyMap(), emptyMap())
        } finally {
            conn?.disconnect()
        }
    }

    private fun uploadStream(
        context: Context,
        baseUrl: String,
        apiKey: String,
        uri: Uri,
        fileName: String,
        declaredSize: Long,
        initialResumeOffset: Long,
        onPercent: (Int) -> Unit
    ): Boolean {
        val exactSize = resolveExactSize(context, uri, declaredSize)
        if (exactSize <= 0L) return false

        val resumeOffset = if (initialResumeOffset in 1L until exactSize) initialResumeOffset else 0L
        val ok = uploadAttempt(context, baseUrl, apiKey, uri, fileName, exactSize, resumeOffset, onPercent)
        if (ok) return true
        // Si falló con resume (ej. servidor reiniciado o 409 Conflict), reintenta desde 0
        if (resumeOffset > 0L) {
            return uploadAttempt(context, baseUrl, apiKey, uri, fileName, exactSize, 0L, onPercent)
        }
        return false
    }

    private fun uploadAttempt(
        context: Context,
        baseUrl: String,
        apiKey: String,
        uri: Uri,
        fileName: String,
        exactSize: Long,
        resumeOffset: Long,
        onPercent: (Int) -> Unit
    ): Boolean {
        val bytesToSend = exactSize - resumeOffset
        if (bytesToSend <= 0L) return false

        var conn: HttpURLConnection? = null
        return try {
            val encodedName = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20")
            conn = (URL("$baseUrl/api/upload").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 300_000
                useCaches = false
                setFixedLengthStreamingMode(bytesToSend)
                setRequestProperty("Content-Type", "application/octet-stream")
                setRequestProperty("Connection", "close")
                setRequestProperty("X-File-Name", encodedName)
                setRequestProperty("X-Media-Type", "video")
                setRequestProperty("X-Resume-Offset", resumeOffset.toString())
                setRequestProperty("X-Total-Size", exactSize.toString())
                if (apiKey.isNotBlank()) setRequestProperty("X-Api-Key", apiKey)
            }

            val streamed = streamFromUri(context, uri, resumeOffset) { input ->
                conn.outputStream.use { out ->
                    val buf = ByteArray(65536)
                    var sent = 0L
                    var lastPct = -1
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                        sent += read
                        val pct = (((resumeOffset + sent) * 100L) / exactSize).toInt().coerceIn(0, 100)
                        if (pct != lastPct) {
                            lastPct = pct
                            onPercent(pct)
                        }
                    }
                    out.flush()
                }
            }
            if (!streamed) return false

            conn.responseCode in 200..299
        } catch (e: Exception) {
            Log.w(TAG, "uploadAttempt($fileName, offset=$resumeOffset) falló: ${e.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun streamFromUri(
        context: Context,
        uri: Uri,
        skipBytes: Long,
        consumer: (BufferedInputStream) -> Unit
    ): Boolean {
        if (skipBytes > 0L) {
            try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        fis.channel.position(skipBytes)
                        BufferedInputStream(fis, 65536).use(consumer)
                    }
                } ?: return false
                return true
            } catch (_: Exception) {
                // Fallback a InputStream + skip
            }
        }
        context.contentResolver.openInputStream(uri)?.use { rawIn ->
            if (skipBytes > 0L) {
                var remaining = skipBytes
                val scratch = ByteArray(65536)
                while (remaining > 0L) {
                    val skipped = rawIn.skip(remaining)
                    if (skipped > 0L) {
                        remaining -= skipped
                    } else {
                        val r = rawIn.read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
                        if (r <= 0) return false
                        remaining -= r
                    }
                }
            }
            BufferedInputStream(rawIn, 65536).use(consumer)
            return true
        }
        return false
    }

    private fun resolveExactSize(context: Context, uri: Uri, fallback: Long): Long {
        try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0L) return afd.length
            }
        } catch (_: Exception) {
        }
        return fallback
    }

    fun isOnWifiOrUnmetered(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val active = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(active) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun formatGb(bytes: Long): String {
        if (bytes <= 0L) return ""
        return String.format(Locale.US, "%.1f GB libres", bytes / (1024.0 * 1024.0 * 1024.0))
    }
}
