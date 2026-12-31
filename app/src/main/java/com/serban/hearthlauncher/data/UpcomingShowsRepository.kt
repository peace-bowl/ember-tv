package com.serban.hearthlauncher.data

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

enum class UpcomingMode {
    AUTO_AND_USER,
    USER_ONLY,
    AUTO_ONLY;

    fun displayLabel(): String = when (this) {
        AUTO_AND_USER -> "Auto + My Shows"
        USER_ONLY -> "My Shows Only"
        AUTO_ONLY -> "Auto Only"
    }

    companion object {
        fun fromName(raw: String?): UpcomingMode {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: AUTO_AND_USER
        }
    }
}

data class TrackedShow(
    val tvmazeId: Int,
    val name: String,
    val imdbId: String?,
    val network: String?,
    val imageUrl: String?,
    val status: String?,
    val source: String, // "user" | "watched"
)

data class UpcomingShowItem(
    val tvmazeId: Int,
    val showName: String,
    val episodeTitle: String?,
    val season: Int?,
    val episodeNumber: Int?,
    val airDate: String?,
    val network: String?,
    val summary: String?,
    val imageUrl: String?,
    val imdbId: String?,
    val isUserChosen: Boolean,
    val isFromWatched: Boolean,
) {
    fun episodeCode(): String? {
        if (season == null || episodeNumber == null || season <= 0 || episodeNumber <= 0) return null
        return String.format(Locale.US, "S%02dE%02d", season, episodeNumber)
    }

    fun daysUntil(today: LocalDate = LocalDate.now()): Long {
        val raw = airDate?.trim().orEmpty()
        if (raw.isBlank()) return Long.MAX_VALUE
        return runCatching {
            val d = LocalDate.parse(raw)
            ChronoUnit.DAYS.between(today, d)
        }.getOrDefault(Long.MAX_VALUE)
    }

    fun isImminent(today: LocalDate = LocalDate.now()): Boolean {
        val days = daysUntil(today)
        return days in 0L..1L
    }

    fun countdownLabel(today: LocalDate = LocalDate.now()): String {
        val raw = airDate?.trim().orEmpty()
        if (raw.isBlank()) return "TBA"
        return runCatching {
            val d = LocalDate.parse(raw)
            val days = ChronoUnit.DAYS.between(today, d)
            when {
                days < 0L -> "Aired"
                days == 0L -> "Today"
                days == 1L -> "Tomorrow"
                days in 2L..6L -> "In ${days}d"
                else -> d.format(DateTimeFormatter.ofPattern("MMM d", Locale.getDefault()))
            }
        }.getOrDefault("Upcoming")
    }

    fun metaLine(): String {
        val parts = listOfNotNull(
            episodeCode(),
            network?.takeIf { it.isNotBlank() },
        )
        return if (parts.isNotEmpty()) parts.joinToString(" · ") else "Series"
    }
}

data class ShowSearchResult(
    val tvmazeId: Int,
    val name: String,
    val premieredYear: String?,
    val network: String?,
    val status: String?,
    val imageUrl: String?,
    val imdbId: String?,
    val summary: String?,
)

class UpcomingShowsRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cacheDir = File(context.cacheDir, "upcoming").apply { mkdirs() }

    fun getMode(): UpcomingMode = UpcomingMode.fromName(prefs.getString(KEY_MODE, null))

    fun setMode(mode: UpcomingMode) {
        prefs.edit()
            .putString(KEY_MODE, mode.name)
            .putLong(KEY_LAST_FETCH, 0L)
            .apply()
    }

    fun cycleMode(): UpcomingMode {
        val next = when (getMode()) {
            UpcomingMode.AUTO_AND_USER -> UpcomingMode.USER_ONLY
            UpcomingMode.USER_ONLY -> UpcomingMode.AUTO_ONLY
            UpcomingMode.AUTO_ONLY -> UpcomingMode.AUTO_AND_USER
        }
        setMode(next)
        return next
    }

    fun getUserShows(): List<TrackedShow> = deserializeTrackedList(prefs.getString(KEY_USER_SHOWS, null))

    fun getWatchedShows(): List<TrackedShow> = deserializeTrackedList(prefs.getString(KEY_WATCHED_SHOWS, null))

    fun addUserShow(show: TrackedShow) {
        synchronized(prefsLock) {
            val current = getUserShows().toMutableList()
            current.removeAll { it.tvmazeId == show.tvmazeId }
            current.add(0, show.copy(source = "user"))
            val hidden = prefs.getStringSet(KEY_HIDDEN_IDS, emptySet()).orEmpty().toMutableSet()
            hidden.remove(show.tvmazeId.toString())
            prefs.edit()
                .putString(KEY_USER_SHOWS, serializeTrackedList(current))
                .putStringSet(KEY_HIDDEN_IDS, hidden)
                .putLong(KEY_LAST_FETCH, 0L)
                .apply()
        }
    }

    fun removeUserShow(tvmazeId: Int) {
        synchronized(prefsLock) {
            val current = getUserShows().toMutableList()
            current.removeAll { it.tvmazeId == tvmazeId }
            prefs.edit()
                .putString(KEY_USER_SHOWS, serializeTrackedList(current))
                .putLong(KEY_LAST_FETCH, 0L)
                .apply()
        }
    }

    fun replaceUserShows(shows: List<TrackedShow>) {
        synchronized(prefsLock) {
            val cleaned = shows.distinctBy { it.tvmazeId }.map { it.copy(source = "user") }
            prefs.edit()
                .putString(KEY_USER_SHOWS, serializeTrackedList(cleaned))
                .putLong(KEY_LAST_FETCH, 0L)
                .apply()
        }
    }

    fun hideAutoShow(tvmazeId: Int) {
        synchronized(prefsLock) {
            val hidden = prefs.getStringSet(KEY_HIDDEN_IDS, emptySet()).orEmpty().toMutableSet()
            hidden.add(tvmazeId.toString())
            val watched = getWatchedShows().toMutableList()
            watched.removeAll { it.tvmazeId == tvmazeId }
            prefs.edit()
                .putStringSet(KEY_HIDDEN_IDS, hidden)
                .putString(KEY_WATCHED_SHOWS, serializeTrackedList(watched))
                .putLong(KEY_LAST_FETCH, 0L)
                .apply()
        }
    }

    fun getCachedUpcoming(): List<UpcomingShowItem> {
        val raw = prefs.getString(KEY_CACHED_UPCOMING, null) ?: return emptyList()
        return deserializeUpcomingList(raw)
    }

    suspend fun refreshUpcoming(force: Boolean = false): List<UpcomingShowItem> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val lastFetch = prefs.getLong(KEY_LAST_FETCH, 0L)
        val cached = getCachedUpcoming()
        if (!force && cached.isNotEmpty() && (now - lastFetch) < TTL_MS) {
            return@withContext cached
        }

        val mode = getMode()
        val userShows = getUserShows()
        val watchedShows = getWatchedShows()
        val hiddenIds = prefs.getStringSet(KEY_HIDDEN_IDS, emptySet()).orEmpty()
            .mapNotNull { it.toIntOrNull() }
            .toSet()

        val merged = linkedMapOf<Int, UpcomingShowItem>()
        val today = LocalDate.now()

        // 1. User-chosen shows
        if (mode != UpcomingMode.AUTO_ONLY) {
            for (show in userShows) {
                val item = fetchNextEpisodeForTracked(show, isUserChosen = true, isFromWatched = false)
                if (item != null) {
                    merged[item.tvmazeId] = item
                }
            }
        }

        // 2. Auto-discovered shows from watch history
        if (mode != UpcomingMode.USER_ONLY) {
            for (show in watchedShows) {
                if (show.tvmazeId in hiddenIds || merged.containsKey(show.tvmazeId)) continue
                val item = fetchNextEpisodeForTracked(show, isUserChosen = false, isFromWatched = true)
                if (item != null && !item.airDate.isNullOrBlank()) {
                    merged[item.tvmazeId] = item
                }
            }
        }

        // 3. Auto-selected quality upcoming releases from TVMaze schedules
        if (mode == UpcomingMode.AUTO_AND_USER || mode == UpcomingMode.AUTO_ONLY) {
            val autoItems = fetchAutoScheduleUpcoming(today, hiddenIds)
            for (item in autoItems) {
                if (!merged.containsKey(item.tvmazeId)) {
                    merged[item.tvmazeId] = item
                }
            }
        }

        val sorted = merged.values
            .sortedWith(
                compareBy<UpcomingShowItem> { item ->
                    val d = item.daysUntil(today)
                    if (d < 0L) Long.MAX_VALUE - 1L else d
                }
                    .thenByDescending { it.isUserChosen }
                    .thenByDescending { it.isFromWatched }
                    .thenBy { it.showName.lowercase(Locale.ROOT) }
            )
            .take(MAX_DISPLAY_ITEMS)

        if (sorted.isNotEmpty() || mode == UpcomingMode.USER_ONLY) {
            prefs.edit()
                .putString(KEY_CACHED_UPCOMING, serializeUpcomingList(sorted))
                .putLong(KEY_LAST_FETCH, now)
                .apply()
        }

        sorted
    }

    suspend fun searchShows(query: String): List<ShowSearchResult> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext emptyList()
        runCatching {
            val encoded = URLEncoder.encode(trimmed, "UTF-8")
            val body = httpGetText("https://api.tvmaze.com/search/shows?q=$encoded")
                ?: return@withContext emptyList()
            val arr = JSONArray(body)
            val out = mutableListOf<ShowSearchResult>()
            for (i in 0 until minOf(arr.length(), 10)) {
                val show = arr.optJSONObject(i)?.optJSONObject("show") ?: continue
                parseSearchResult(show)?.let(out::add)
            }
            out
        }.getOrDefault(emptyList())
    }

    suspend fun fetchPopularShowsForBrowser(): List<ShowSearchResult> = withContext(Dispatchers.IO) {
        // Try Cinemeta top series first (high quality posters & current hits)
        val cinemeta = runCatching {
            val body = httpGetText("https://v3-cinemeta.strem.io/catalog/series/top.json") ?: return@runCatching emptyList()
            val metas = JSONObject(body).optJSONArray("metas") ?: return@runCatching emptyList()
            val out = mutableListOf<ShowSearchResult>()
            for (i in 0 until minOf(metas.length(), 14)) {
                val obj = metas.optJSONObject(i) ?: continue
                val name = obj.optString("name").trim()
                val imdbId = obj.optString("id").trim().takeIf { it.startsWith("tt") }
                val bg = obj.optString("background").trim().takeIf { it.startsWith("http") }
                    ?: obj.optString("poster").trim().takeIf { it.startsWith("http") }
                val year = obj.optString("releaseInfo").trim().take(4).takeIf { it.isNotBlank() }
                if (name.isNotBlank()) {
                    out.add(
                        ShowSearchResult(
                            tvmazeId = -(i + 1), // Resolved on click via lookupByImdbOrName
                            name = name,
                            premieredYear = year,
                            network = "Trending",
                            status = null,
                            imageUrl = bg,
                            imdbId = imdbId,
                            summary = obj.optString("description").trim().takeIf { it.isNotBlank() },
                        )
                    )
                }
            }
            out
        }.getOrDefault(emptyList())
        if (cinemeta.isNotEmpty()) return@withContext cinemeta

        // Fallback to TVMaze shows page
        runCatching {
            val body = httpGetText("https://api.tvmaze.com/shows?page=0") ?: return@runCatching emptyList()
            val arr = JSONArray(body)
            val out = mutableListOf<ShowSearchResult>()
            for (i in 0 until minOf(arr.length(), 14)) {
                val show = arr.optJSONObject(i) ?: continue
                parseSearchResult(show)?.let(out::add)
            }
            out
        }.getOrDefault(emptyList())
    }

    suspend fun resolveShow(result: ShowSearchResult): TrackedShow? = withContext(Dispatchers.IO) {
        if (result.tvmazeId > 0) {
            return@withContext TrackedShow(
                tvmazeId = result.tvmazeId,
                name = result.name,
                imdbId = result.imdbId,
                network = result.network,
                imageUrl = result.imageUrl,
                status = result.status,
                source = "user",
            )
        }

        // Resolve via IMDB ID first
        if (!result.imdbId.isNullOrBlank()) {
            val byImdb = runCatching {
                val body = httpGetText("https://api.tvmaze.com/lookup/shows?imdb=${result.imdbId}")
                    ?: return@runCatching null
                val show = JSONObject(body)
                parseSearchResult(show)
            }.getOrNull()
            if (byImdb != null) {
                return@withContext TrackedShow(
                    tvmazeId = byImdb.tvmazeId,
                    name = byImdb.name,
                    imdbId = byImdb.imdbId ?: result.imdbId,
                    network = byImdb.network,
                    imageUrl = byImdb.imageUrl ?: result.imageUrl,
                    status = byImdb.status,
                    source = "user",
                )
            }
        }

        // Fallback: search by exact name
        val match = searchShows(result.name).firstOrNull() ?: return@withContext null
        TrackedShow(
            tvmazeId = match.tvmazeId,
            name = match.name,
            imdbId = match.imdbId ?: result.imdbId,
            network = match.network,
            imageUrl = match.imageUrl ?: result.imageUrl,
            status = match.status,
            source = "user",
        )
    }

    suspend fun recordWatchedCandidate(title: String, subtitle: String?) = withContext(Dispatchers.IO) {
        val candidate = extractShowName(title, subtitle) ?: return@withContext
        val norm = candidate.lowercase(Locale.ROOT)
        val shouldSearch = synchronized(prefsLock) {
            val attempted = prefs.getStringSet(KEY_ATTEMPTED_CANDIDATES, emptySet()).orEmpty().toMutableSet()
            if (norm in attempted) {
                false
            } else {
                attempted.add(norm)
                val updated = if (attempted.size > 80) attempted.toList().takeLast(60).toSet() else attempted
                prefs.edit().putStringSet(KEY_ATTEMPTED_CANDIDATES, updated).apply()
                true
            }
        }
        if (!shouldSearch) return@withContext

        val top = searchShows(candidate).firstOrNull() ?: return@withContext
        val topNorm = top.name.lowercase(Locale.ROOT)
        val closelyMatches = topNorm == norm || topNorm.startsWith(norm) || norm.startsWith(topNorm)
        if (!closelyMatches) return@withContext
        if (top.status.equals("Ended", ignoreCase = true)) return@withContext

        val added = synchronized(prefsLock) {
            val hiddenIds = prefs.getStringSet(KEY_HIDDEN_IDS, emptySet()).orEmpty()
            if (top.tvmazeId.toString() in hiddenIds) return@synchronized false

            val existingWatched = getWatchedShows().toMutableList()
            if (existingWatched.any { it.tvmazeId == top.tvmazeId }) return@synchronized false
            if (getUserShows().any { it.tvmazeId == top.tvmazeId }) return@synchronized false

            existingWatched.add(
                0,
                TrackedShow(
                    tvmazeId = top.tvmazeId,
                    name = top.name,
                    imdbId = top.imdbId,
                    network = top.network,
                    imageUrl = top.imageUrl,
                    status = top.status,
                    source = "watched",
                )
            )
            prefs.edit()
                .putString(KEY_WATCHED_SHOWS, serializeTrackedList(existingWatched.take(10)))
                .putLong(KEY_LAST_FETCH, 0L)
                .apply()
            true
        }
        if (!added) return@withContext

        val intent = Intent(ACTION_UPCOMING_UPDATED).apply {
            setPackage(context.packageName)
        }
        context.sendBroadcast(intent)
    }

    fun loadShowThumbnail(tvmazeId: Int, imageUrl: String?): Bitmap? {
        synchronized(thumbCache) {
            thumbCache.get(tvmazeId)?.takeIf { !it.isRecycled }?.let { return it }
        }

        val outFile = File(cacheDir, "show_$tvmazeId.jpg")
        if (outFile.exists() && outFile.length() > 512L) {
            val bmp = decodeRounded(outFile)
            if (bmp != null) {
                synchronized(thumbCache) { thumbCache.put(tvmazeId, bmp) }
                return bmp
            }
        }

        val url = imageUrl?.trim()?.takeIf { it.startsWith("http") } ?: return null
        return runCatching {
            val bytes = httpGetBytes(url) ?: return null
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val rounded = roundBitmap(raw, THUMB_W, THUMB_H, THUMB_CORNER_PX)
            if (rounded !== raw) raw.recycle()
            FileOutputStream(outFile).use { fos ->
                rounded.compress(Bitmap.CompressFormat.JPEG, 82, fos)
            }
            synchronized(thumbCache) { thumbCache.put(tvmazeId, rounded) }
            rounded
        }.getOrNull()
    }

    fun findBestAppForShow(item: UpcomingShowItem, appRepository: AppRepository): Pair<String, String>? {
        val network = item.network.orEmpty().lowercase(Locale.ROOT)
        val candidates = listOf(
            "netflix" to ("com.netflix.ninja" to "Netflix"),
            "prime" to ("com.amazon.amazonvideo.livingroom" to "Prime Video"),
            "amazon" to ("com.amazon.amazonvideo.livingroom" to "Prime Video"),
            "disney" to ("com.disney.disneyplus" to "Disney+"),
            "apple" to ("com.apple.atve.androidtv.appletv" to "Apple TV"),
            "max" to ("com.wbd.stream" to "Max"),
            "hbo" to ("com.wbd.stream" to "Max"),
        )
        for ((needle, pkgLabel) in candidates) {
            if (network.contains(needle) && appRepository.isPackageInstalled(pkgLabel.first)) {
                return pkgLabel
            }
        }
        if (appRepository.isPackageInstalled("com.stremio.one") && !item.imdbId.isNullOrBlank()) {
            return "com.stremio.one" to "Stremio"
        }
        return null
    }

    fun openShowInApp(item: UpcomingShowItem, appRepository: AppRepository): Boolean {
        if (!item.imdbId.isNullOrBlank() && appRepository.isPackageInstalled("com.stremio.one")) {
            val launched = runCatching {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("stremio:///detail/series/${item.imdbId}")).apply {
                    setPackage("com.stremio.one")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return true
        }
        val match = findBestAppForShow(item, appRepository) ?: return false
        appRepository.launchApp(match.first)
        return true
    }

    private fun fetchNextEpisodeForTracked(
        show: TrackedShow,
        isUserChosen: Boolean,
        isFromWatched: Boolean,
    ): UpcomingShowItem? {
        return runCatching {
            val body = httpGetText("https://api.tvmaze.com/shows/${show.tvmazeId}?embed=nextepisode")
                ?: return@runCatching fallbackItemForTracked(show, isUserChosen, isFromWatched)
            val obj = JSONObject(body)
            val name = obj.optString("name").trim().ifBlank { show.name }
            val network = extractNetwork(obj) ?: show.network
            val imageUrl = extractImageUrl(obj) ?: show.imageUrl
            val imdbId = obj.optJSONObject("externals")?.optString("imdb")?.takeIf { it.startsWith("tt") }
                ?: show.imdbId
            val summary = stripHtml(obj.optString("summary"))
            val nextEp = obj.optJSONObject("_embedded")?.optJSONObject("nextepisode")

            if (nextEp != null) {
                UpcomingShowItem(
                    tvmazeId = show.tvmazeId,
                    showName = name,
                    episodeTitle = nextEp.optString("name").trim().takeIf { it.isNotBlank() },
                    season = nextEp.optInt("season", 0).takeIf { it > 0 },
                    episodeNumber = nextEp.optInt("number", 0).takeIf { it > 0 },
                    airDate = nextEp.optString("airdate").trim().takeIf { it.isNotBlank() },
                    network = network,
                    summary = stripHtml(nextEp.optString("summary")) ?: summary,
                    imageUrl = extractImageUrl(nextEp) ?: imageUrl,
                    imdbId = imdbId,
                    isUserChosen = isUserChosen,
                    isFromWatched = isFromWatched,
                )
            } else if (isUserChosen) {
                UpcomingShowItem(
                    tvmazeId = show.tvmazeId,
                    showName = name,
                    episodeTitle = obj.optString("status").trim().takeIf { it.isNotBlank() },
                    season = null,
                    episodeNumber = null,
                    airDate = null,
                    network = network,
                    summary = summary,
                    imageUrl = imageUrl,
                    imdbId = imdbId,
                    isUserChosen = true,
                    isFromWatched = false,
                )
            } else {
                null
            }
        }.getOrElse { fallbackItemForTracked(show, isUserChosen, isFromWatched) }
    }

    private fun fallbackItemForTracked(
        show: TrackedShow,
        isUserChosen: Boolean,
        isFromWatched: Boolean,
    ): UpcomingShowItem? {
        if (!isUserChosen) return null
        return UpcomingShowItem(
            tvmazeId = show.tvmazeId,
            showName = show.name,
            episodeTitle = show.status,
            season = null,
            episodeNumber = null,
            airDate = null,
            network = show.network,
            summary = null,
            imageUrl = show.imageUrl,
            imdbId = show.imdbId,
            isUserChosen = true,
            isFromWatched = isFromWatched,
        )
    }

    private fun fetchAutoScheduleUpcoming(today: LocalDate, hiddenIds: Set<Int>): List<UpcomingShowItem> {
        val candidates = linkedMapOf<Int, Pair<Int, UpcomingShowItem>>() // id -> (weight, item)

        // Fetch web/streaming schedule for today + next 3 days
        for (offset in 0L..3L) {
            val dateStr = today.plusDays(offset).toString()
            val webBody = httpGetText("https://api.tvmaze.com/schedule/web?date=$dateStr") ?: continue
            collectScheduleEntries(webBody, today, hiddenIds, candidates)
        }

        // Fetch US broadcast/cable schedule for today + tomorrow
        for (offset in 0L..1L) {
            val dateStr = today.plusDays(offset).toString()
            val tvBody = httpGetText("https://api.tvmaze.com/schedule?country=US&date=$dateStr") ?: continue
            collectScheduleEntries(tvBody, today, hiddenIds, candidates)
        }

        return candidates.values
            .sortedWith(
                compareBy<Pair<Int, UpcomingShowItem>> { it.second.daysUntil(today) }
                    .thenByDescending { it.first }
            )
            .take(10)
            .map { it.second }
    }

    private fun collectScheduleEntries(
        jsonBody: String,
        today: LocalDate,
        hiddenIds: Set<Int>,
        out: MutableMap<Int, Pair<Int, UpcomingShowItem>>,
    ) {
        runCatching {
            val arr = JSONArray(jsonBody)
            for (i in 0 until arr.length()) {
                val ep = arr.optJSONObject(i) ?: continue
                val show = ep.optJSONObject("_embedded")?.optJSONObject("show")
                    ?: ep.optJSONObject("show")
                    ?: continue
                val showId = show.optInt("id", 0)
                if (showId <= 0 || showId in hiddenIds || out.containsKey(showId)) continue

                val airDate = ep.optString("airdate").trim()
                if (airDate.isBlank()) continue
                val parsedDate = runCatching { LocalDate.parse(airDate) }.getOrNull() ?: continue
                if (parsedDate.isBefore(today)) continue

                val img = extractImageUrl(show) ?: continue
                val network = extractNetwork(show)
                val weight = show.optInt("weight", 0)
                val isMajorNetwork = network != null && MAJOR_NETWORKS.any {
                    network.contains(it, ignoreCase = true)
                }
                if (weight < 80 && !isMajorNetwork) continue

                val showName = show.optString("name").trim()
                if (showName.isBlank()) continue
                val item = UpcomingShowItem(
                    tvmazeId = showId,
                    showName = showName,
                    episodeTitle = ep.optString("name").trim().takeIf { it.isNotBlank() },
                    season = ep.optInt("season", 0).takeIf { it > 0 },
                    episodeNumber = ep.optInt("number", 0).takeIf { it > 0 },
                    airDate = airDate,
                    network = network,
                    summary = stripHtml(ep.optString("summary")) ?: stripHtml(show.optString("summary")),
                    imageUrl = img,
                    imdbId = show.optJSONObject("externals")?.optString("imdb")?.takeIf { it.startsWith("tt") },
                    isUserChosen = false,
                    isFromWatched = false,
                )
                out[showId] = weight to item
            }
        }
    }

    private fun extractShowName(title: String, subtitle: String?): String? {
        val raw = title.trim()
        if (raw.length < 3) return null
        val cleaned = raw
            .replace(EPISODE_REGEX, "")
            .replace(SEASON_REGEX, "")
            .split("·", "—", "–", " - ")
            .firstOrNull()
            ?.trim()
            .orEmpty()
        if (cleaned.length >= 3 && !subtitle.isNullOrBlank() && EPISODE_REGEX.containsMatchIn(raw)) {
            return cleaned
        }
        return cleaned.takeIf { it.length >= 3 }
    }

    private fun parseSearchResult(show: JSONObject): ShowSearchResult? {
        val id = show.optInt("id", 0)
        val name = show.optString("name").trim()
        if (id <= 0 || name.isBlank()) return null
        return ShowSearchResult(
            tvmazeId = id,
            name = name,
            premieredYear = show.optString("premiered").trim().take(4).takeIf { it.isNotBlank() },
            network = extractNetwork(show),
            status = show.optString("status").trim().takeIf { it.isNotBlank() },
            imageUrl = extractImageUrl(show),
            imdbId = show.optJSONObject("externals")?.optString("imdb")?.takeIf { it.startsWith("tt") },
            summary = stripHtml(show.optString("summary")),
        )
    }

    private fun extractNetwork(obj: JSONObject): String? {
        return obj.optJSONObject("webChannel")?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
            ?: obj.optJSONObject("network")?.optString("name")?.trim()?.takeIf { it.isNotBlank() }
    }

    private fun extractImageUrl(obj: JSONObject): String? {
        val img = obj.optJSONObject("image") ?: return null
        val url = img.optString("original").trim().takeIf { it.startsWith("http") }
            ?: img.optString("medium").trim().takeIf { it.startsWith("http") }
            ?: return null
        return url.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
    }

    private fun stripHtml(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val stripped = raw.replace(Regex("<[^>]*>"), "").replace(Regex("\\s+"), " ").trim()
        return stripped.takeIf { it.isNotBlank() }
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

    private fun serializeTrackedList(items: List<TrackedShow>): String {
        val arr = JSONArray()
        items.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("tvmazeId", s.tvmazeId)
                    put("name", s.name)
                    put("imdbId", s.imdbId ?: "")
                    put("network", s.network ?: "")
                    put("imageUrl", s.imageUrl ?: "")
                    put("status", s.status ?: "")
                    put("source", s.source)
                }
            )
        }
        return arr.toString()
    }

    private fun deserializeTrackedList(raw: String?): List<TrackedShow> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<TrackedShow>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optInt("tvmazeId", 0)
                val name = o.optString("name").trim()
                if (id <= 0 || name.isBlank()) continue
                out.add(
                    TrackedShow(
                        tvmazeId = id,
                        name = name,
                        imdbId = o.optString("imdbId").takeIf { it.isNotBlank() },
                        network = o.optString("network").takeIf { it.isNotBlank() },
                        imageUrl = o.optString("imageUrl").takeIf { it.isNotBlank() },
                        status = o.optString("status").takeIf { it.isNotBlank() },
                        source = o.optString("source", "user"),
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun serializeUpcomingList(items: List<UpcomingShowItem>): String {
        val arr = JSONArray()
        items.forEach { i ->
            arr.put(
                JSONObject().apply {
                    put("tvmazeId", i.tvmazeId)
                    put("showName", i.showName)
                    put("episodeTitle", i.episodeTitle ?: "")
                    put("season", i.season ?: 0)
                    put("episodeNumber", i.episodeNumber ?: 0)
                    put("airDate", i.airDate ?: "")
                    put("network", i.network ?: "")
                    put("summary", i.summary ?: "")
                    put("imageUrl", i.imageUrl ?: "")
                    put("imdbId", i.imdbId ?: "")
                    put("isUserChosen", i.isUserChosen)
                    put("isFromWatched", i.isFromWatched)
                }
            )
        }
        return arr.toString()
    }

    private fun deserializeUpcomingList(raw: String): List<UpcomingShowItem> {
        return runCatching {
            val arr = JSONArray(raw)
            val out = mutableListOf<UpcomingShowItem>()
            for (idx in 0 until arr.length()) {
                val o = arr.optJSONObject(idx) ?: continue
                val id = o.optInt("tvmazeId", 0)
                val name = o.optString("showName").trim()
                if (id <= 0 || name.isBlank()) continue
                out.add(
                    UpcomingShowItem(
                        tvmazeId = id,
                        showName = name,
                        episodeTitle = o.optString("episodeTitle").takeIf { it.isNotBlank() },
                        season = o.optInt("season", 0).takeIf { it > 0 },
                        episodeNumber = o.optInt("episodeNumber", 0).takeIf { it > 0 },
                        airDate = o.optString("airDate").takeIf { it.isNotBlank() },
                        network = o.optString("network").takeIf { it.isNotBlank() },
                        summary = o.optString("summary").takeIf { it.isNotBlank() },
                        imageUrl = o.optString("imageUrl").takeIf { it.isNotBlank() },
                        imdbId = o.optString("imdbId").takeIf { it.isNotBlank() },
                        isUserChosen = o.optBoolean("isUserChosen", false),
                        isFromWatched = o.optBoolean("isFromWatched", false),
                    )
                )
            }
            out
        }.getOrDefault(emptyList())
    }

    private fun httpGetBytes(urlString: String): ByteArray? {
        val conn = (URL(urlString).openConnection() as? HttpURLConnection) ?: return null
        return try {
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.setRequestProperty("User-Agent", "HearthTVLauncher/1.0")
            if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetText(urlString: String): String? = httpGetBytes(urlString)?.toString(Charsets.UTF_8)

    companion object {
        const val ACTION_UPCOMING_UPDATED = "com.serban.hearthlauncher.ACTION_UPCOMING_UPDATED"

        private val prefsLock = Any()
        private val thumbCache = object : LruCache<Int, Bitmap>(20) {}

        private const val PREFS_NAME = "hearth_upcoming_prefs"
        private const val KEY_MODE = "upcoming_mode"
        private const val KEY_USER_SHOWS = "user_shows_json"
        private const val KEY_WATCHED_SHOWS = "watched_shows_json"
        private const val KEY_HIDDEN_IDS = "hidden_show_ids"
        private const val KEY_CACHED_UPCOMING = "cached_upcoming_json"
        private const val KEY_LAST_FETCH = "last_fetch_ts"
        private const val KEY_ATTEMPTED_CANDIDATES = "attempted_candidates"
        private const val TTL_MS = 2 * 60 * 60 * 1000L
        private const val MAX_DISPLAY_ITEMS = 12
        private const val THUMB_W = 480
        private const val THUMB_H = 270
        private const val THUMB_CORNER_PX = 24f

        private val EPISODE_REGEX = Regex("\\bS\\d{1,2}\\s*E\\d{1,3}\\b|\\b\\d{1,2}x\\d{1,3}\\b", RegexOption.IGNORE_CASE)
        private val SEASON_REGEX = Regex("\\b(Season|Episode|Ep\\.?)\\s*\\d+\\b", RegexOption.IGNORE_CASE)
        private val MAJOR_NETWORKS = setOf(
            "Netflix",
            "Apple TV",
            "HBO",
            "Max",
            "Prime Video",
            "Amazon",
            "Disney+",
            "Hulu",
            "Paramount+",
            "Peacock",
            "FX",
            "AMC",
            "BBC",
            "Showtime",
        )
    }
}
