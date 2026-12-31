package com.serban.hearthlauncher.data

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import java.util.concurrent.Executors

class HearthMediaListener : NotificationListenerService() {

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var backdropRepository: BackdropRepository
    private lateinit var mediaHistoryRepository: MediaHistoryRepository
    private var sessionManager: MediaSessionManager? = null
    private val trackedControllers = mutableMapOf<String, Pair<MediaController, MediaController.Callback>>()

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        syncControllers(controllers.orEmpty())
    }

    override fun onCreate() {
        super.onCreate()
        backdropRepository = BackdropRepository(applicationContext)
        mediaHistoryRepository = MediaHistoryRepository(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        sessionManager = msm
        val component = ComponentName(this, HearthMediaListener::class.java)
        runCatching {
            msm.addOnActiveSessionsChangedListener(sessionsListener, component)
            syncControllers(msm.getActiveSessions(component))
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        detachAllControllers()
        ActiveSessionRegistry.clearMissing(emptySet())
        executor.shutdownNow()
    }

    private fun syncControllers(controllers: List<MediaController>) {
        detachAllControllers()
        val selfPkg = packageName
        val activePkgs = mutableSetOf<String>()
        for (controller in controllers) {
            val pkg = controller.packageName ?: continue
            if (pkg == selfPkg || pkg == "com.google.android.bluetooth" || pkg == "com.android.bluetooth") {
                continue
            }
            activePkgs.add(pkg)
            ActiveSessionRegistry.update(pkg, controller.sessionActivity)

            val callback = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    ActiveSessionRegistry.update(pkg, controller.sessionActivity)
                    capture(pkg, metadata, controller.playbackState)
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    ActiveSessionRegistry.update(pkg, controller.sessionActivity)
                    capture(pkg, controller.metadata, state)
                }
            }
            controller.registerCallback(callback)
            trackedControllers[pkg] = controller to callback
            capture(pkg, controller.metadata, controller.playbackState)
        }
        ActiveSessionRegistry.clearMissing(activePkgs)
    }

    private fun detachAllControllers() {
        trackedControllers.values.forEach { (controller, callback) ->
            runCatching { controller.unregisterCallback(callback) }
        }
        trackedControllers.clear()
    }

    private fun capture(packageName: String, metadata: MediaMetadata?, playbackState: PlaybackState?) {
        if (metadata == null) return
        val title = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_TITLE)
        val subtitle = metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val durationMs = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION).coerceAtLeast(0L)
        val isPlaying = playbackState?.state == PlaybackState.STATE_PLAYING
        val rawPositionMs = playbackState?.position?.coerceAtLeast(0L) ?: 0L
        val extrapolatedMs = if (
            isPlaying &&
            playbackState != null &&
            playbackState.lastPositionUpdateTime > 0L &&
            playbackState.playbackSpeed > 0f
        ) {
            val elapsed = (SystemClock.elapsedRealtime() - playbackState.lastPositionUpdateTime).coerceAtLeast(0L)
            rawPositionMs + (elapsed * playbackState.playbackSpeed).toLong()
        } else {
            rawPositionMs
        }
        val positionMs = if (durationMs > 0L) extrapolatedMs.coerceAtMost(durationMs) else extrapolatedMs
        val mediaId = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_ID)
        val mediaUri = metadata.getString(MediaMetadata.METADATA_KEY_MEDIA_URI)
        val bitmap = metadata.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        val imageUrl = metadata.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)

        if (title.isNullOrBlank() && bitmap == null && imageUrl.isNullOrBlank()) return

        executor.execute {
            val updatedBackdrop = backdropRepository.saveLiveSession(
                packageName = packageName,
                title = title,
                bitmap = bitmap,
                imageUrl = imageUrl,
                isPlaying = isPlaying,
            )
            if (updatedBackdrop) {
                val intent = Intent(BackdropRepository.ACTION_LIVE_BACKDROP_UPDATED).apply {
                    setPackage(this@HearthMediaListener.packageName)
                    putExtra(BackdropRepository.EXTRA_PACKAGE_NAME, packageName)
                }
                sendBroadcast(intent)
            }

            mediaHistoryRepository.recordMediaSession(
                packageName = packageName,
                title = title,
                subtitle = subtitle,
                durationMs = durationMs,
                positionMs = positionMs,
                isPlaying = isPlaying,
                mediaId = mediaId,
                mediaUri = mediaUri,
                bitmap = bitmap,
                imageUrl = imageUrl,
            )
        }
    }
}
