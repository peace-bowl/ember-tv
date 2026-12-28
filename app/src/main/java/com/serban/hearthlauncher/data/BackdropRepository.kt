package com.serban.hearthlauncher.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class BackdropMeta(
    val imageUrl: String,
    val title: String,
    val caption: String,
)

data class ResolvedBackdrop(
    val bitmap: Bitmap,
    val caption: String,
)

private data class CachedBitmap(
    val bitmap: Bitmap,
    val lastModified: Long,
)

class BackdropRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cacheDir = File(context.cacheDir, "backdrops").apply { mkdirs() }

    fun isBackdropsEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, true)

    fun toggleBackdropsEnabled(): Boolean {
        val next = !isBackdropsEnabled()
        prefs.edit().putBoolean(KEY_ENABLED, next).apply()
        return next
    }

    fun getCaption(packageName: String, isActive: Boolean = false): String? {
        // Tier 0: active app with recent last-screen snapshot
        if (isActive && hasFreshSnapshot(packageName)) {
            val liveTitle = getLiveTitle(packageName)
            return if (!liveTitle.isNullOrBlank()) "Resume · $liveTitle" else "Resume last screen"
        }
        // Tier 1: live/last-watched metadata captured directly from the app's MediaSession
        getLiveCaption(packageName)?.let { return it }
        // Tier 2: auto-updating Cinemeta catalog caption
        return getCatalogCaption(packageName)
    }

    fun getCachedBackdrop(packageName: String, isActive: Boolean = false): ResolvedBackdrop? {
        if (isActive && hasFreshSnapshot(packageName)) {
            val snapBitmap = loadCachedBitmap(snapshotFile(packageName), "snap:$packageName")
            if (snapBitmap != null) {
                val liveTitle = getLiveTitle(packageName)
                val caption = if (!liveTitle.isNullOrBlank()) "Resume · $liveTitle" else "Resume last screen"
                return ResolvedBackdrop(snapBitmap, caption)
            }
        }

        val liveCaption = getLiveCaption(packageName)
        val liveBitmap = loadCachedBitmap(liveFile(packageName), "live:$packageName")
        if (liveBitmap != null) {
            return ResolvedBackdrop(liveBitmap, liveCaption ?: "Last Watched")
        }

        val catalogCaption = getCatalogCaption(packageName)
        val catalogBitmap = loadCachedBitmap(backdropFile(packageName), "cat:$packageName")
        if (catalogBitmap != null) {
            return ResolvedBackdrop(catalogBitmap, liveCaption ?: catalogCaption ?: "Featured")
        }

        return null
    }

    fun saveAppSnapshot(packageName: String, bitmap: Bitmap): Boolean {
        val scaled = scaleToTarget(bitmap)
        return runCatching {
            val outFile = snapshotFile(packageName)
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 84, fos)
            }
            val lm = outFile.lastModified()
            synchronized(sharedCache) {
                if (scaled !== bitmap) {
                    sharedCache.put("snap:$packageName", CachedBitmap(scaled, lm))
                } else {
                    sharedCache.remove("snap:$packageName")
                }
            }
            prefs.edit()
                .putLong(KEY_SNAP_TS_PREFIX + packageName, System.currentTimeMillis())
                .apply()
            true
        }.getOrDefault(false)
    }

    fun saveLiveSession(
        packageName: String,
        title: String?,
        bitmap: Bitmap?,
        imageUrl: String?,
        isPlaying: Boolean,
    ): Boolean {
        val cleanTitle = title?.trim().orEmpty()
        var savedArt = false

        val scaledBitmap = when {
            bitmap != null -> scaleToTarget(bitmap)
            !imageUrl.isNullOrBlank() -> loadBitmapFromUriOrUrl(imageUrl)
            else -> null
        }

        if (scaledBitmap != null) {
            val outFile = liveFile(packageName)
            runCatching {
                FileOutputStream(outFile).use { fos ->
                    scaledBitmap.compress(Bitmap.CompressFormat.JPEG, 84, fos)
                }
                val lm = outFile.lastModified()
                synchronized(sharedCache) {
                    sharedCache.put("live:$packageName", CachedBitmap(scaledBitmap, lm))
                }
                savedArt = true
            }
        }

        if (cleanTitle.isNotBlank() || savedArt) {
            prefs.edit().putString(
                KEY_LIVE_PREFIX + packageName,
                JSONObject().apply {
                    put("title", cleanTitle)
                    put("isPlaying", isPlaying)
                    put("updatedAt", System.currentTimeMillis())
                }.toString(),
            ).apply()
            return true
        }
        return false
    }

    suspend fun prefetchBackdrops(packages: List<String>) = withContext(Dispatchers.IO) {
        if (!isBackdropsEnabled()) return@withContext
        val mediaPkgs = packages.filter { it in MEDIA_PACKAGES }
        if (mediaPkgs.isEmpty()) return@withContext

        val missingAny = mediaPkgs.any { !backdropFile(it).exists() || getCatalogCaption(it) == null }
        val (movies, series) = loadOrFetchCatalogs()
        if (movies.isEmpty() && series.isEmpty()) return@withContext
        if (!missingAny) return@withContext

        val offset = prefs.getInt(KEY_ROTATION_OFFSET, 0)
        applyCatalogRotation(mediaPkgs, movies, series, offset)
    }

    suspend fun rotateCatalogBackdrops(packages: List<String>) = withContext(Dispatchers.IO) {
        if (!isBackdropsEnabled()) return@withContext
        val mediaPkgs = packages.filter { it in MEDIA_PACKAGES }
        if (mediaPkgs.isEmpty()) return@withContext

        val (movies, series) = loadOrFetchCatalogs()
        if (movies.isEmpty() && series.isEmpty()) return@withContext

        val nextOffset = (prefs.getInt(KEY_ROTATION_OFFSET, 0) + 1) % 10
        prefs.edit().putInt(KEY_ROTATION_OFFSET, nextOffset).apply()
        applyCatalogRotation(mediaPkgs, movies, series, nextOffset)
    }

    private fun loadOrFetchCatalogs(): Pair<List<BackdropMeta>, List<BackdropMeta>> {
        val now = System.currentTimeMillis()
        val lastFetch = prefs.getLong(KEY_LAST_FETCH, 0L)
        val cachedMovies = deserializeList(prefs.getString(KEY_MOVIES_CACHE, null))
        val cachedSeries = deserializeList(prefs.getString(KEY_SERIES_CACHE, null))

        if (cachedMovies.isNotEmpty() && cachedSeries.isNotEmpty() && (now - lastFetch) < TTL_MS) {
            return cachedMovies to cachedSeries
        }

        val freshMovies = fetchCatalog(MOVIES_URL).ifEmpty { cachedMovies }
        val freshSeries = fetchCatalog(SERIES_URL).ifEmpty { cachedSeries }
        if (freshMovies.isNotEmpty() || freshSeries.isNotEmpty()) {
            prefs.edit()
                .putString(KEY_MOVIES_CACHE, serializeList(freshMovies))
                .putString(KEY_SERIES_CACHE, serializeList(freshSeries))
                .putLong(KEY_LAST_FETCH, now)
                .apply()
        }
        return freshMovies to freshSeries
    }

    private fun applyCatalogRotation(
        mediaPkgs: List<String>,
        movies: List<BackdropMeta>,
        series: List<BackdropMeta>,
        offset: Int,
    ) {
        val mapping = mutableMapOf<String, BackdropMeta>()
        pickItem(movies, offset, "Trending")?.let { mapping["com.stremio.one"] = it }
        pickItem(series, offset, "Featured")?.let { mapping["com.netflix.ninja"] = it }
        pickItem(movies, offset + 1, "Cinema")?.let { mapping["com.plexapp.android"] = it }
        pickItem(movies, offset + 2, "Featured")?.let {
            mapping["com.teamsmart.videomanager.tv"] = it
            mapping["com.google.android.youtube.tv"] = it
        }
        pickItem(series, offset + 1, "On Air")?.let { mapping["ro.digionline.tv"] = it }

        val editor = prefs.edit()
        var savedAny = false
        for (pkg in mediaPkgs) {
            val meta = mapping[pkg] ?: continue
            val file = backdropFile(pkg)
            val downloaded = downloadAndScale(meta.imageUrl, file)
            if (downloaded != null) {
                val lm = file.lastModified()
                synchronized(sharedCache) {
                    sharedCache.put("cat:$pkg", CachedBitmap(downloaded, lm))
                }
                editor.putString(
                    KEY_META_PREFIX + pkg,
                    JSONObject().apply {
                        put("url", meta.imageUrl)
                        put("title", meta.title)
                        put("caption", meta.caption)
                    }.toString(),
                )
                savedAny = true
            }
        }
        if (savedAny) {
            editor.apply()
        }
    }

    fun getSnapshotFileIfFresh(packageName: String, maxAgeMs: Long = SNAPSHOT_TTL_MS): File? {
        val ts = prefs.getLong(KEY_SNAP_TS_PREFIX + packageName, 0L)
        if (ts == 0L) return null
        if ((System.currentTimeMillis() - ts) > maxAgeMs) return null
        val file = snapshotFile(packageName)
        return if (file.exists() && file.length() > 1024L) file else null
    }

    fun getSnapshotTimestamp(packageName: String): Long {
        return prefs.getLong(KEY_SNAP_TS_PREFIX + packageName, 0L)
    }

    private fun hasFreshSnapshot(packageName: String): Boolean {
        return getSnapshotFileIfFresh(packageName, SNAPSHOT_TTL_MS) != null
    }

    private fun getLiveTitle(packageName: String): String? {
        val raw = prefs.getString(KEY_LIVE_PREFIX + packageName, null) ?: return null
        return runCatching { JSONObject(raw).optString("title").trim().takeIf { it.isNotBlank() } }.getOrNull()
    }

    private fun getLiveCaption(packageName: String): String? {
        val raw = prefs.getString(KEY_LIVE_PREFIX + packageName, null) ?: return null
        return runCatching {
            val obj = JSONObject(raw)
            val title = obj.optString("title").trim()
            if (title.isBlank()) return null
            val isPlaying = obj.optBoolean("isPlaying", false)
            if (isPlaying) "Now Playing · $title" else "Last Watched · $title"
        }.getOrNull()
    }

    private fun getCatalogCaption(packageName: String): String? {
        val raw = prefs.getString(KEY_META_PREFIX + packageName, null) ?: return null
        return runCatching { JSONObject(raw).optString("caption").takeIf { it.isNotBlank() } }.getOrNull()
    }

    private fun loadCachedBitmap(file: File, cacheKey: String): Bitmap? {
        if (!file.exists() || file.length() < 1024L) return null
        val diskMod = file.lastModified()
        synchronized(sharedCache) {
            val cached = sharedCache.get(cacheKey)
            if (cached != null && cached.lastModified == diskMod && !cached.bitmap.isRecycled) {
                return cached.bitmap
            }
        }
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        synchronized(sharedCache) {
            sharedCache.put(cacheKey, CachedBitmap(bmp, diskMod))
        }
        return bmp
    }

    private fun loadBitmapFromUriOrUrl(uriOrUrl: String): Bitmap? {
        return runCatching {
            val bytes: ByteArray = when {
                uriOrUrl.startsWith("content://") ->
                    context.contentResolver.openInputStream(Uri.parse(uriOrUrl))?.use { it.readBytes() }
                uriOrUrl.startsWith("http://") || uriOrUrl.startsWith("https://") ->
                    httpGetBytes(uriOrUrl)
                else -> null
            } ?: return@runCatching null

            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null
            scaleToTarget(raw)
        }.getOrNull()
    }

    private fun scaleToTarget(raw: Bitmap): Bitmap {
        if (raw.width <= TARGET_W && raw.height <= TARGET_H) return raw
        val scale = minOf(TARGET_W.toFloat() / raw.width, TARGET_H.toFloat() / raw.height)
        val w = (raw.width * scale).toInt().coerceAtLeast(1)
        val h = (raw.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(raw, w, h, true)
    }

    private fun pickItem(items: List<BackdropMeta>, index: Int, prefix: String): BackdropMeta? {
        if (items.isEmpty()) return null
        val meta = items[index % items.size]
        return meta.copy(caption = "$prefix · ${meta.title}")
    }

    private fun serializeList(items: List<BackdropMeta>): String {
        val arr = JSONArray()
        items.forEach { m ->
            arr.put(JSONObject().apply {
                put("url", m.imageUrl)
                put("title", m.title)
            })
        }
        return arr.toString()
    }

    private fun deserializeList(raw: String?): List<BackdropMeta> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<BackdropMeta>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url").trim()
                val title = obj.optString("title").trim()
                if (url.startsWith("http") && title.isNotBlank()) {
                    out.add(BackdropMeta(url, title, title))
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun fetchCatalog(urlString: String): List<BackdropMeta> {
        return runCatching {
            val body = httpGetText(urlString) ?: return emptyList()
            val metas: JSONArray = JSONObject(body).optJSONArray("metas") ?: return emptyList()
            val out = mutableListOf<BackdropMeta>()
            for (i in 0 until minOf(metas.length(), 10)) {
                val obj = metas.optJSONObject(i) ?: continue
                val bg = obj.optString("background").trim()
                val name = obj.optString("name").trim()
                val year = obj.optString("releaseInfo").trim().take(4)
                if (bg.startsWith("http") && name.isNotBlank()) {
                    val label = if (year.length == 4) "$name ($year)" else name
                    out.add(BackdropMeta(bg, label, label))
                }
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun downloadAndScale(urlString: String, outFile: File): Bitmap? {
        return runCatching {
            val bytes = httpGetBytes(urlString) ?: return null
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val scaled = scaleToTarget(raw).also { if (it !== raw) raw.recycle() }
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos)
            }
            scaled
        }.getOrNull()
    }

    private fun httpGetBytes(urlString: String): ByteArray? {
        val conn = (URL(urlString).openConnection() as? HttpURLConnection) ?: return null
        return try {
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "HearthTVLauncher/3.4")
            if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetText(urlString: String): String? {
        return httpGetBytes(urlString)?.toString(Charsets.UTF_8)
    }

    private fun backdropFile(packageName: String): File {
        val safe = packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(cacheDir, "$safe.jpg")
    }

    private fun liveFile(packageName: String): File {
        val safe = packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(cacheDir, "live_$safe.jpg")
    }

    private fun snapshotFile(packageName: String): File {
        val safe = packageName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(cacheDir, "snap_$safe.jpg")
    }

    companion object {
        const val ACTION_LIVE_BACKDROP_UPDATED = "com.serban.hearthlauncher.ACTION_LIVE_BACKDROP_UPDATED"
        const val EXTRA_PACKAGE_NAME = "package_name"

        private val sharedCache = object : LruCache<String, CachedBitmap>(14) {}

        private const val PREFS_NAME = "hearth_backdrop_prefs"
        private const val KEY_ENABLED = "backdrops_enabled"
        private const val KEY_LAST_FETCH = "catalog_last_fetch"
        private const val KEY_ROTATION_OFFSET = "catalog_rotation_offset"
        private const val KEY_MOVIES_CACHE = "catalog_movies_json"
        private const val KEY_SERIES_CACHE = "catalog_series_json"
        private const val KEY_META_PREFIX = "meta_"
        private const val KEY_LIVE_PREFIX = "live_meta_"
        private const val KEY_SNAP_TS_PREFIX = "snap_ts_"
        private const val SNAPSHOT_TTL_MS = 20 * 60 * 1000L
        private const val TTL_MS = 6 * 60 * 60 * 1000L
        private const val TARGET_W = 960
        private const val TARGET_H = 540
        private const val MOVIES_URL = "https://v3-cinemeta.strem.io/catalog/movie/top.json"
        private const val SERIES_URL = "https://v3-cinemeta.strem.io/catalog/series/top.json"

        private val MEDIA_PACKAGES = setOf(
            "com.stremio.one",
            "com.netflix.ninja",
            "com.plexapp.android",
            "com.teamsmart.videomanager.tv",
            "com.google.android.youtube.tv",
            "ro.digionline.tv",
        )
    }
}
