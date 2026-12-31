package com.serban.hearthlauncher.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class RecentMediaItem(
    val id: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val subtitle: String?,
    val durationMs: Long,
    val positionMs: Long,
    val isPlaying: Boolean,
    val mediaId: String?,
    val mediaUri: String?,
    val artFileName: String?,
    val lastWatchedAt: Long,
    val isSnapshotFallback: Boolean = false,
) {
    val progressFraction: Float
        get() = if (durationMs > 0L && positionMs > 0L) {
            (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

    val remainingMs: Long?
        get() = if (!isSnapshotFallback && durationMs > 0L && positionMs > 0L) {
            (durationMs - positionMs).coerceAtLeast(0L)
        } else {
            null
        }

    fun isBelowRemainingThreshold(thresholdMinutes: Int): Boolean {
        if (thresholdMinutes <= 0) return false
        val rem = remainingMs ?: return false
        return rem < thresholdMinutes * 60_000L
    }

    fun timeAgoLabel(nowMs: Long = System.currentTimeMillis()): String {
        if (isPlaying) return "Playing now"
        val deltaMs = (nowMs - lastWatchedAt).coerceAtLeast(0L)
        val mins = deltaMs / 60_000L
        val hours = mins / 60L
        val days = hours / 24L
        return when {
            mins < 2L -> "Just now"
            mins < 60L -> "${mins}m ago"
            hours < 24L -> "${hours}h ago"
            days == 1L -> "Yesterday"
            else -> "${days}d ago"
        }
    }

    fun metaLine(nowMs: Long = System.currentTimeMillis()): String {
        val parts = listOfNotNull(
            subtitle?.takeIf { it.isNotBlank() },
            timeAgoLabel(nowMs),
        )
        return parts.joinToString(" · ")
    }
}

object ActiveSessionRegistry {
    private val sessionActivities = ConcurrentHashMap<String, PendingIntent>()

    fun update(packageName: String, pendingIntent: PendingIntent?) {
        if (pendingIntent != null) {
            sessionActivities[packageName] = pendingIntent
        } else {
            sessionActivities.remove(packageName)
        }
    }

    fun clearMissing(activePackages: Set<String>) {
        sessionActivities.keys.removeIf { it !in activePackages }
    }

    fun getSessionActivity(packageName: String): PendingIntent? = sessionActivities[packageName]
}

class MediaHistoryRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val pm = context.packageManager
    private val artDir = File(context.cacheDir, "media_history").apply { mkdirs() }
    private val backdropRepository = BackdropRepository(context)
    private val upcomingScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun getAutoClearMinutes(): Int {
        return prefs.getInt(KEY_AUTO_CLEAR_MINUTES, DEFAULT_AUTO_CLEAR_MINUTES)
            .coerceIn(MIN_AUTO_CLEAR_MINUTES, MAX_AUTO_CLEAR_MINUTES)
    }

    fun setAutoClearMinutes(minutes: Int): Int {
        val clamped = minutes.coerceIn(MIN_AUTO_CLEAR_MINUTES, MAX_AUTO_CLEAR_MINUTES)
        prefs.edit().putInt(KEY_AUTO_CLEAR_MINUTES, clamped).apply()
        val intent = Intent(ACTION_MEDIA_HISTORY_UPDATED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
        return clamped
    }

    fun formatAutoClearLabel(minutes: Int = getAutoClearMinutes()): String {
        return if (minutes <= 0) "Off" else "< ${minutes}m"
    }

    fun recordMediaSession(
        packageName: String,
        title: String?,
        subtitle: String?,
        durationMs: Long,
        positionMs: Long,
        isPlaying: Boolean,
        mediaId: String?,
        mediaUri: String?,
        bitmap: Bitmap?,
        imageUrl: String?,
    ): Boolean {
        val cleanTitle = title?.trim().orEmpty()
        if (cleanTitle.isBlank()) return false

        val normalizedKey = "${packageName.lowercase(Locale.ROOT)}|${cleanTitle.lowercase(Locale.ROOT)}"
        val id = normalizedKey.hashCode().toUInt().toString(16)
        val appLabel = resolveAppLabel(packageName)
        val now = System.currentTimeMillis()

        val artFileName = saveArtworkIfAvailable(
            id = id,
            packageName = packageName,
            bitmap = bitmap,
            imageUrl = imageUrl,
        )

        val thresholdMinutes = getAutoClearMinutes()
        val (updated, prunedItems) = synchronized(historyLock) {
            val current = loadHistoryList().toMutableList()
            val existingIdx = current.indexOfFirst { it.id == id }
            val existing = existingIdx.takeIf { it >= 0 }?.let { current.removeAt(it) }

            val entry = RecentMediaItem(
                id = id,
                packageName = packageName,
                appLabel = appLabel,
                title = cleanTitle,
                subtitle = subtitle?.trim()?.takeIf { it.isNotBlank() } ?: existing?.subtitle,
                durationMs = if (durationMs > 0L) durationMs else existing?.durationMs ?: 0L,
                positionMs = if (positionMs > 0L) positionMs else existing?.positionMs ?: 0L,
                isPlaying = isPlaying,
                mediaId = mediaId?.trim()?.takeIf { it.isNotBlank() } ?: existing?.mediaId,
                mediaUri = mediaUri?.trim()?.takeIf { it.isNotBlank() } ?: existing?.mediaUri,
                artFileName = artFileName ?: existing?.artFileName,
                lastWatchedAt = now,
                isSnapshotFallback = false,
            )

            current.add(0, entry)

            val expiredFinished = current.filter {
                it.isBelowRemainingThreshold(thresholdMinutes) &&
                    (now - it.lastWatchedAt) >= SESSION_SUPPRESS_FALLBACK_MS
            }
            val retained = current.filterNot { it in expiredFinished }
            val active = retained.filterNot { it.isBelowRemainingThreshold(thresholdMinutes) }
            val recentlyFinished = retained.filter { it.isBelowRemainingThreshold(thresholdMinutes) }

            val keptActive = active.take(MAX_HISTORY_ITEMS)
            val keptFinished = recentlyFinished.take(MAX_RECENTLY_FINISHED_ITEMS)
            val keptIds = (keptActive + keptFinished).mapTo(mutableSetOf()) { it.id }
            val overflow = retained.filterNot { it.id in keptIds }

            val finalHistory = (keptActive + keptFinished)
                .sortedByDescending { it.lastWatchedAt }
            saveHistoryList(finalHistory)
            entry to (expiredFinished + overflow)
        }

        prunedItems.forEach { item ->
            if (item.id != id) {
                item.artFileName?.let { File(artDir, it).delete() }
                synchronized(thumbCache) { thumbCache.remove(item.id) }
            }
        }

        val intent = Intent(ACTION_MEDIA_HISTORY_UPDATED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)

        if (packageName in SERIES_DISCOVERY_PACKAGES) {
            upcomingScope.launch {
                runCatching {
                    UpcomingShowsRepository(context.applicationContext)
                        .recordWatchedCandidate(cleanTitle, updated.subtitle)
                }
            }
        }
        return true
    }

    fun getResumeItems(recentActivePackages: Set<String> = emptySet()): List<RecentMediaItem> {
        val now = System.currentTimeMillis()
        val thresholdMinutes = getAutoClearMinutes()
        val merged = linkedMapOf<String, RecentMediaItem>()

        // 1. Saved MediaSession history
        val rawHistory = loadHistoryList()
        val recentSessionPkgs = rawHistory
            .filter { (now - it.lastWatchedAt) < SESSION_SUPPRESS_FALLBACK_MS }
            .mapTo(mutableSetOf()) { it.packageName }

        rawHistory.forEach { item ->
            if (!item.isBelowRemainingThreshold(thresholdMinutes)) {
                merged[item.id] = item
            }
        }

        // 2. Android TV Watch Next channel (best-effort; some builds restrict READ_TV_LISTINGS)
        queryWatchNextChannel().forEach { item ->
            if (!merged.containsKey(item.id) && !item.isBelowRemainingThreshold(thresholdMinutes)) {
                merged[item.id] = item
            }
        }

        // 3. Snapshot fallback for recently active media apps without a recent MediaSession entry
        val candidatePkgs = (recentActivePackages + MEDIA_FALLBACK_PACKAGES).distinct()
        for (pkg in candidatePkgs) {
            if (pkg !in MEDIA_FALLBACK_PACKAGES && pkg !in recentActivePackages) continue
            val snapFile = backdropRepository.getSnapshotFileIfFresh(pkg, SNAPSHOT_MAX_AGE_MS) ?: continue
            val snapTs = backdropRepository.getSnapshotTimestamp(pkg).takeIf { it > 0L } ?: snapFile.lastModified()
            val hasRecentSession = pkg in recentSessionPkgs || merged.values.any {
                it.packageName == pkg && (now - it.lastWatchedAt) < SESSION_SUPPRESS_FALLBACK_MS
            }
            if (hasRecentSession) continue

            val appLabel = resolveAppLabel(pkg)
            val fallbackId = "snap_$pkg"
            merged[fallbackId] = RecentMediaItem(
                id = fallbackId,
                packageName = pkg,
                appLabel = appLabel,
                title = "Resume $appLabel",
                subtitle = "Last screen",
                durationMs = 0L,
                positionMs = 0L,
                isPlaying = false,
                mediaId = null,
                mediaUri = null,
                artFileName = null,
                lastWatchedAt = snapTs,
                isSnapshotFallback = true,
            )
        }

        return merged.values
            .sortedWith(compareByDescending<RecentMediaItem> { it.isPlaying }.thenByDescending { it.lastWatchedAt })
            .take(MAX_DISPLAY_ITEMS)
    }

    fun removeItem(id: String) {
        val removed = synchronized(historyLock) {
            val current = loadHistoryList().toMutableList()
            val toRemove = current.filter { it.id == id }
            if (toRemove.isEmpty()) return
            current.removeAll { it.id == id }
            saveHistoryList(current)
            toRemove
        }
        removed.forEach { item ->
            item.artFileName?.let { File(artDir, it).delete() }
            synchronized(thumbCache) { thumbCache.remove(item.id) }
        }
        val intent = Intent(ACTION_MEDIA_HISTORY_UPDATED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
    }

    fun findItem(id: String?, packageName: String?): RecentMediaItem? {
        val items = getResumeItems()
        if (!id.isNullOrBlank()) {
            items.firstOrNull { it.id == id }?.let { return it }
        }
        if (!packageName.isNullOrBlank()) {
            items.firstOrNull { it.packageName == packageName }?.let { return it }
        }
        return null
    }

    fun resumeItem(item: RecentMediaItem, appRepository: AppRepository) {
        // 1. Explicit intent: URI (e.g., from Watch Next)
        val uriStr = item.mediaUri?.trim()
        if (!uriStr.isNullOrBlank() && uriStr.startsWith("intent:", ignoreCase = true)) {
            val launched = runCatching {
                val parsed = Intent.parseUri(uriStr, Intent.URI_INTENT_SCHEME).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(parsed)
                true
            }.getOrDefault(false)
            if (launched) return
        }

        // 2. YouTube / SmartTube deep link by 11-char video ID
        val videoId = item.mediaId?.trim()
        if (item.packageName in YOUTUBE_PACKAGES && !videoId.isNullOrBlank() && YOUTUBE_ID_REGEX.matches(videoId)) {
            val launched = runCatching {
                val intent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/watch?v=$videoId")
                ).apply {
                    setPackage(item.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return
        }

        // 3. Direct media URI deep link
        if (!uriStr.isNullOrBlank() && ALLOWED_SCHEMES.any { uriStr.startsWith(it, ignoreCase = true) }) {
            val launched = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                    setPackage(item.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return
        }

        // 4. Active MediaSession PendingIntent
        val sessionActivity = ActiveSessionRegistry.getSessionActivity(item.packageName)
        if (sessionActivity != null) {
            val launched = runCatching {
                sessionActivity.send()
                true
            }.getOrDefault(false)
            if (launched) return
        }

        // 5. Bring app back to front without resetting task stack
        appRepository.resumeOrLaunchApp(item.packageName)
    }

    fun loadItemThumbnail(item: RecentMediaItem): Bitmap? {
        val artFile = item.artFileName?.let { name ->
            File(artDir, name).takeIf { it.exists() && it.length() > 512L }
        }
        val sourceFile = artFile ?: backdropRepository.getSnapshotFileIfFresh(item.packageName, SNAPSHOT_MAX_AGE_MS)
            ?: return null
        val sourceMod = sourceFile.lastModified()

        synchronized(thumbCache) {
            val cached = thumbCache.get(item.id)
            if (cached != null && cached.sourceLastMod == sourceMod && !cached.bitmap.isRecycled) {
                return cached.bitmap
            }
        }

        val decoded = decodeRounded(sourceFile) ?: return null
        synchronized(thumbCache) {
            thumbCache.put(item.id, CachedThumb(decoded, sourceMod))
        }
        return decoded
    }

    private fun queryWatchNextChannel(): List<RecentMediaItem> {
        return runCatching {
            val uri = Uri.parse("content://android.media.tv/watch_next_program")
            val projection = arrayOf(
                "package_name",
                "title",
                "short_description",
                "intent_uri",
                "internal_provider_id",
                "last_engagement_time_utc_millis",
                "duration_millis",
                "last_playback_position_millis",
                "poster_art_uri",
            )
            val out = mutableListOf<RecentMediaItem>()
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val pkg = cursor.getString(0)?.trim().orEmpty()
                    val title = cursor.getString(1)?.trim().orEmpty()
                    if (pkg.isBlank() || title.isBlank()) continue
                    val id = "wn_${"${pkg}|$title".lowercase(Locale.ROOT).hashCode().toUInt().toString(16)}"
                    out.add(
                        RecentMediaItem(
                            id = id,
                            packageName = pkg,
                            appLabel = resolveAppLabel(pkg),
                            title = title,
                            subtitle = cursor.getString(2)?.trim()?.takeIf { it.isNotBlank() },
                            durationMs = cursor.getLong(6).coerceAtLeast(0L),
                            positionMs = cursor.getLong(7).coerceAtLeast(0L),
                            isPlaying = false,
                            mediaId = cursor.getString(4)?.trim()?.takeIf { it.isNotBlank() },
                            mediaUri = cursor.getString(3)?.trim()?.takeIf { it.isNotBlank() },
                            artFileName = null,
                            lastWatchedAt = cursor.getLong(5).takeIf { it > 0L } ?: System.currentTimeMillis(),
                            isSnapshotFallback = false,
                        )
                    )
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun saveArtworkIfAvailable(
        id: String,
        packageName: String,
        bitmap: Bitmap?,
        imageUrl: String?,
    ): String? {
        val outName = "art_$id.jpg"
        val outFile = File(artDir, outName)

        val sourceBitmap: Bitmap = when {
            bitmap != null -> bitmap
            !imageUrl.isNullOrBlank() -> loadBitmapFromUriOrUrl(imageUrl)
            else -> {
                val snap = backdropRepository.getSnapshotFileIfFresh(packageName, SNAPSHOT_MAX_AGE_MS)
                snap?.let { BitmapFactory.decodeFile(it.absolutePath) }
            }
        } ?: return null

        val saved = runCatching {
            val rounded = roundBitmap(sourceBitmap, THUMB_W, THUMB_H, THUMB_CORNER_PX)
            FileOutputStream(outFile).use { fos ->
                rounded.compress(Bitmap.CompressFormat.JPEG, 84, fos)
            }
            val lm = outFile.lastModified()
            synchronized(thumbCache) {
                thumbCache.put(id, CachedThumb(rounded, lm))
            }
            if (sourceBitmap !== bitmap) sourceBitmap.recycle()
            true
        }.getOrDefault(false)

        return if (saved) outName else null
    }

    private fun loadBitmapFromUriOrUrl(uriOrUrl: String): Bitmap? {
        return runCatching {
            val bytes = when {
                uriOrUrl.startsWith("content://") ->
                    context.contentResolver.openInputStream(Uri.parse(uriOrUrl))?.use { it.readBytes() }
                uriOrUrl.startsWith("http://") || uriOrUrl.startsWith("https://") ->
                    httpGetBytes(uriOrUrl)
                else -> null
            } ?: return@runCatching null
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        }.getOrNull()
    }

    private fun decodeRounded(file: File): Bitmap? {
        return runCatching {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val raw = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
            val rounded = roundBitmap(raw, THUMB_W, THUMB_H, THUMB_CORNER_PX)
            if (rounded !== raw) raw.recycle()
            rounded
        }.getOrNull()
    }

    private fun roundBitmap(src: Bitmap, outW: Int, outH: Int, radius: Float): Bitmap {
        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                val scale = maxOf(outW.toFloat() / src.width, outH.toFloat() / src.height)
                val dx = (outW - src.width * scale) * 0.5f
                val dy = (outH - src.height * scale) * 0.5f
                setLocalMatrix(Matrix().apply {
                    setScale(scale, scale)
                    postTranslate(dx, dy)
                })
            }
        }
        canvas.drawRoundRect(RectF(0f, 0f, outW.toFloat(), outH.toFloat()), radius, radius, paint)
        return output
    }

    private fun httpGetBytes(urlString: String): ByteArray? {
        val conn = (URL(urlString).openConnection() as? HttpURLConnection) ?: return null
        return try {
            conn.connectTimeout = 4500
            conn.readTimeout = 4500
            conn.setRequestProperty("User-Agent", "HearthTVLauncher/4.0")
            if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun resolveAppLabel(packageName: String): String {
        KNOWN_LABELS[packageName]?.let { return it }
        return runCatching {
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString().ifBlank { packageName }
        }.getOrDefault(packageName)
    }

    private fun loadHistoryList(): List<RecentMediaItem> {
        val raw = prefs.getString(KEY_HISTORY_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<RecentMediaItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val pkg = obj.optString("packageName").trim()
                val title = obj.optString("title").trim()
                if (id.isBlank() || pkg.isBlank() || title.isBlank()) continue
                out.add(
                    RecentMediaItem(
                        id = id,
                        packageName = pkg,
                        appLabel = obj.optString("appLabel", pkg),
                        title = title,
                        subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() },
                        durationMs = obj.optLong("durationMs", 0L),
                        positionMs = obj.optLong("positionMs", 0L),
                        isPlaying = obj.optBoolean("isPlaying", false),
                        mediaId = obj.optString("mediaId").takeIf { it.isNotBlank() },
                        mediaUri = obj.optString("mediaUri").takeIf { it.isNotBlank() },
                        artFileName = obj.optString("artFileName").takeIf { it.isNotBlank() },
                        lastWatchedAt = obj.optLong("lastWatchedAt", 0L),
                        isSnapshotFallback = false,
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun saveHistoryList(items: List<RecentMediaItem>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("packageName", item.packageName)
                    put("appLabel", item.appLabel)
                    put("title", item.title)
                    put("subtitle", item.subtitle ?: "")
                    put("durationMs", item.durationMs)
                    put("positionMs", item.positionMs)
                    put("isPlaying", item.isPlaying)
                    put("mediaId", item.mediaId ?: "")
                    put("mediaUri", item.mediaUri ?: "")
                    put("artFileName", item.artFileName ?: "")
                    put("lastWatchedAt", item.lastWatchedAt)
                }
            )
        }
        prefs.edit().putString(KEY_HISTORY_JSON, arr.toString()).apply()
    }

    companion object {
        const val ACTION_MEDIA_HISTORY_UPDATED = "com.serban.hearthlauncher.ACTION_MEDIA_HISTORY_UPDATED"
        const val DEFAULT_AUTO_CLEAR_MINUTES = 3
        const val MIN_AUTO_CLEAR_MINUTES = 0
        const val MAX_AUTO_CLEAR_MINUTES = 60

        private data class CachedThumb(val bitmap: Bitmap, val sourceLastMod: Long)

        private val historyLock = Any()
        private val thumbCache = object : LruCache<String, CachedThumb>(16) {}

        private const val PREFS_NAME = "hearth_media_history_prefs"
        private const val KEY_HISTORY_JSON = "media_history_json"
        private const val KEY_AUTO_CLEAR_MINUTES = "auto_clear_remaining_minutes"
        private const val MAX_HISTORY_ITEMS = 14
        private const val MAX_RECENTLY_FINISHED_ITEMS = 6
        private const val MAX_DISPLAY_ITEMS = 12
        private const val SNAPSHOT_MAX_AGE_MS = 6 * 60 * 60 * 1000L
        private const val SESSION_SUPPRESS_FALLBACK_MS = 10 * 60 * 1000L
        private const val THUMB_W = 480
        private const val THUMB_H = 270
        private const val THUMB_CORNER_PX = 24f

        private val YOUTUBE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{11}$")
        private val YOUTUBE_PACKAGES = setOf(
            "com.google.android.youtube.tv",
            "com.teamsmart.videomanager.tv",
            "org.smarttube.stable",
            "org.smarttube.beta",
        )
        private val ALLOWED_SCHEMES = listOf("http://", "https://", "stremio://", "plex://", "nflx://")
        private val MEDIA_FALLBACK_PACKAGES = setOf(
            "com.stremio.one",
            "com.netflix.ninja",
            "com.plexapp.android",
            "com.teamsmart.videomanager.tv",
            "org.smarttube.stable",
            "com.google.android.youtube.tv",
            "ro.digionline.tv",
            "ro.rcsrds.digionline",
            "com.amazon.amazonvideo.livingroom",
            "com.disney.disneyplus",
            "com.wbd.stream",
            "com.apple.atve.androidtv.appletv",
            "org.xbmc.kodi",
            "org.videolan.vlc",
            "tv.twitch.android.app",
        )
        private val SERIES_DISCOVERY_PACKAGES = setOf(
            "com.netflix.ninja",
            "com.stremio.one",
            "com.plexapp.android",
            "com.amazon.amazonvideo.livingroom",
            "com.disney.disneyplus",
            "com.wbd.stream",
            "com.hbo.hbonow",
            "com.apple.atve.androidtv.appletv",
            "org.xbmc.kodi",
            "ro.digionline.tv",
            "ro.rcsrds.digionline",
        )
        private val KNOWN_LABELS = mapOf(
            "com.netflix.ninja" to "Netflix",
            "com.stremio.one" to "Stremio",
            "com.plexapp.android" to "Plex",
            "com.teamsmart.videomanager.tv" to "SmartTube",
            "org.smarttube.stable" to "SmartTube",
            "org.smarttube.beta" to "SmartTube",
            "com.google.android.youtube.tv" to "YouTube",
            "ro.digionline.tv" to "Digi Online",
            "ro.rcsrds.digionline" to "Digi Online",
            "com.amazon.amazonvideo.livingroom" to "Prime Video",
            "com.disney.disneyplus" to "Disney+",
            "com.wbd.stream" to "Max",
            "com.apple.atve.androidtv.appletv" to "Apple TV",
            "com.spotify.tv.android" to "Spotify",
            "org.xbmc.kodi" to "Kodi",
            "org.videolan.vlc" to "VLC",
            "tv.twitch.android.app" to "Twitch",
        )
    }
}
