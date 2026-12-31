package com.serban.hearthlauncher.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class DashboardSyncManager(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val syncDir: File?
        get() = context.getExternalFilesDir(null)?.apply { mkdirs() }

    fun exportState(
        weather: WeatherSnapshot?,
        resumeItems: List<RecentMediaItem>,
        upcoming: List<UpcomingShowItem>,
        userShows: List<TrackedShow>,
        mode: UpcomingMode,
        customCity: String?,
        autoClearMinutes: Int = MediaHistoryRepository.DEFAULT_AUTO_CLEAR_MINUTES,
    ) {
        val dir = syncDir ?: return
        runCatching {
            val root = JSONObject().apply {
                put("updatedAt", System.currentTimeMillis())
                put("upcomingMode", mode.name)
                put("customCity", customCity ?: "")
                put("autoClearMinutes", autoClearMinutes)

                if (weather != null) {
                    put(
                        "weather",
                        JSONObject().apply {
                            put("tempC", weather.tempC)
                            put("feelsLikeC", weather.feelsLikeC)
                            put("weatherCode", weather.weatherCode)
                            put("conditionLabel", weather.conditionLabel)
                            put("windKmh", weather.windKmh)
                            put("isDay", weather.isDay)
                            put("city", weather.city)
                            put("highC", weather.highC)
                            put("lowC", weather.lowC)
                            put("precipProb", weather.precipProb)
                            put(
                                "daily",
                                JSONArray().apply {
                                    weather.daily.forEach { d ->
                                        put(
                                            JSONObject().apply {
                                                put("dayLabel", d.dayLabel)
                                                put("weatherCode", d.weatherCode)
                                                put("tempMaxC", d.tempMaxC)
                                                put("tempMinC", d.tempMinC)
                                                put("precipProb", d.precipProb)
                                            }
                                        )
                                    }
                                }
                            )
                        }
                    )
                }

                put(
                    "resumeItems",
                    JSONArray().apply {
                        resumeItems.forEach { item ->
                            put(
                                JSONObject().apply {
                                    put("id", item.id)
                                    put("packageName", item.packageName)
                                    put("appLabel", item.appLabel)
                                    put("title", item.title)
                                    put("subtitle", item.subtitle ?: "")
                                    put("durationMs", item.durationMs)
                                    put("positionMs", item.positionMs)
                                    put("progress", item.progressFraction.toDouble())
                                    put("isPlaying", item.isPlaying)
                                    put("timeAgo", item.timeAgoLabel())
                                    put("lastWatchedAt", item.lastWatchedAt)
                                    put("isSnapshotFallback", item.isSnapshotFallback)
                                }
                            )
                        }
                    }
                )

                put(
                    "userShows",
                    JSONArray().apply {
                        userShows.forEach { s ->
                            put(
                                JSONObject().apply {
                                    put("tvmazeId", s.tvmazeId)
                                    put("name", s.name)
                                    put("imdbId", s.imdbId ?: "")
                                    put("network", s.network ?: "")
                                    put("imageUrl", s.imageUrl ?: "")
                                    put("status", s.status ?: "")
                                }
                            )
                        }
                    }
                )

                put(
                    "upcoming",
                    JSONArray().apply {
                        upcoming.forEach { u ->
                            put(
                                JSONObject().apply {
                                    put("tvmazeId", u.tvmazeId)
                                    put("showName", u.showName)
                                    put("episodeTitle", u.episodeTitle ?: "")
                                    put("episodeCode", u.episodeCode() ?: "")
                                    put("airDate", u.airDate ?: "")
                                    put("countdown", u.countdownLabel())
                                    put("isImminent", u.isImminent())
                                    put("network", u.network ?: "")
                                    put("imageUrl", u.imageUrl ?: "")
                                    put("imdbId", u.imdbId ?: "")
                                    put("isUserChosen", u.isUserChosen)
                                    put("isFromWatched", u.isFromWatched)
                                }
                            )
                        }
                    }
                )
            }

            val tmp = File(dir, "$STATE_FILE.tmp")
            val dest = File(dir, STATE_FILE)
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(dest)) {
                dest.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun importPendingRemoteConfig(
        upcomingRepo: UpcomingShowsRepository,
        weatherRepo: WeatherRepository,
        mediaHistoryRepo: MediaHistoryRepository,
    ): Boolean {
        val dir = syncDir ?: return false
        val file = File(dir, REMOTE_CONFIG_FILE)
        if (!file.exists() || file.length() < 2L) return false

        val lastMod = file.lastModified()
        val lastImported = prefs.getLong(KEY_LAST_IMPORTED_MOD, 0L)
        if (lastMod <= lastImported) return false

        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            var changed = false

            if (obj.has("upcomingMode")) {
                val mode = UpcomingMode.fromName(obj.optString("upcomingMode"))
                upcomingRepo.setMode(mode)
                changed = true
            }

            val userShowsArr = obj.optJSONArray("userShows")
            if (userShowsArr != null) {
                val list = mutableListOf<TrackedShow>()
                for (i in 0 until userShowsArr.length()) {
                    val s = userShowsArr.optJSONObject(i) ?: continue
                    val id = s.optInt("tvmazeId", 0)
                    val name = s.optString("name").trim()
                    if (id <= 0 || name.isBlank()) continue
                    list.add(
                        TrackedShow(
                            tvmazeId = id,
                            name = name,
                            imdbId = s.optString("imdbId").takeIf { it.isNotBlank() },
                            network = s.optString("network").takeIf { it.isNotBlank() },
                            imageUrl = s.optString("imageUrl").takeIf { it.isNotBlank() },
                            status = s.optString("status").takeIf { it.isNotBlank() },
                            source = "user",
                        )
                    )
                }
                upcomingRepo.replaceUserShows(list)
                changed = true
            }

            val locObj = obj.optJSONObject("weatherLocation")
            if (locObj != null) {
                if (locObj.optBoolean("auto", false)) {
                    weatherRepo.clearCustomLocation()
                    changed = true
                } else {
                    val city = locObj.optString("name").trim()
                    val lat = locObj.optDouble("lat", Double.NaN)
                    val lon = locObj.optDouble("lon", Double.NaN)
                    if (city.isNotBlank() && !lat.isNaN() && !lon.isNaN()) {
                        weatherRepo.setCustomLocation(city, lat, lon)
                        changed = true
                    }
                }
            }

            if (obj.has("autoClearMinutes")) {
                val mins = obj.optInt("autoClearMinutes", MediaHistoryRepository.DEFAULT_AUTO_CLEAR_MINUTES)
                mediaHistoryRepo.setAutoClearMinutes(mins)
                changed = true
            }

            prefs.edit().putLong(KEY_LAST_IMPORTED_MOD, lastMod).apply()
            changed
        }.getOrDefault(false)
    }

    companion object {
        private const val PREFS_NAME = "hearth_sync_prefs"
        private const val KEY_LAST_IMPORTED_MOD = "last_imported_remote_mod"
        private const val STATE_FILE = "dashboard_state.json"
        private const val REMOTE_CONFIG_FILE = "remote_config.json"
    }
}
