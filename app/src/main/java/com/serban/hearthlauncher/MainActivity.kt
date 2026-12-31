package com.serban.hearthlauncher

import android.app.Activity
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.NestedScrollView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.serban.hearthlauncher.data.AppEntry
import com.serban.hearthlauncher.data.AppRepository
import com.serban.hearthlauncher.data.BackdropRepository
import com.serban.hearthlauncher.data.DashboardSyncManager
import com.serban.hearthlauncher.data.HearthSyncReceiver
import com.serban.hearthlauncher.data.MediaHistoryRepository
import com.serban.hearthlauncher.data.RecentMediaItem
import com.serban.hearthlauncher.data.ShowSearchResult
import com.serban.hearthlauncher.data.TrackedShow
import com.serban.hearthlauncher.data.UpcomingShowItem
import com.serban.hearthlauncher.data.UpcomingShowsRepository
import com.serban.hearthlauncher.data.WeatherRepository
import com.serban.hearthlauncher.data.WeatherSnapshot
import com.serban.hearthlauncher.ui.AppGridAdapter
import com.serban.hearthlauncher.ui.ResumeMediaAdapter
import com.serban.hearthlauncher.ui.UpcomingShowsAdapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

class MainActivity : Activity() {

    private enum class FocusSection { APP, RESUME, UPCOMING, WEATHER, OTHER }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var repository: AppRepository
    private lateinit var weatherRepository: WeatherRepository
    private lateinit var backdropRepository: BackdropRepository
    private lateinit var mediaHistoryRepository: MediaHistoryRepository
    private lateinit var upcomingShowsRepository: UpcomingShowsRepository
    private lateinit var dashboardSyncManager: DashboardSyncManager

    private lateinit var appAdapter: AppGridAdapter
    private lateinit var resumeAdapter: ResumeMediaAdapter
    private lateinit var upcomingAdapter: UpcomingShowsAdapter

    private var packageReceiver: BroadcastReceiver? = null
    private var dashboardReceiver: BroadcastReceiver? = null

    private lateinit var ambientGlowView: ImageView
    private lateinit var backdropImageA: ImageView
    private lateinit var backdropImageB: ImageView
    private lateinit var dateText: TextView
    private lateinit var appCountText: TextView
    private lateinit var tempText: TextView
    private lateinit var clockText: TextView
    private lateinit var wifiDot: View
    private lateinit var wifiIcon: ImageView
    private lateinit var btnBluetooth: LinearLayout
    private lateinit var iconBluetooth: ImageView
    private lateinit var btnSystem: LinearLayout
    private lateinit var iconSystem: ImageView
    private lateinit var labelSystem: TextView

    private lateinit var dashboardScroll: NestedScrollView
    private lateinit var spotlightTitle: TextView
    private lateinit var spotlightPinDot: View
    private lateinit var spotlightActiveBadge: TextView
    private lateinit var spotlightPinnedLabel: TextView
    private lateinit var spotlightFeatureText: TextView

    private lateinit var weatherCard: FrameLayout
    private lateinit var weatherMainIcon: ImageView
    private lateinit var weatherMainTemp: TextView
    private lateinit var weatherConditionCity: TextView
    private lateinit var weatherMetaText: TextView
    private lateinit var weatherForecastRow: LinearLayout
    private lateinit var weatherBorderOverlay: View

    private lateinit var continueWatchingSection: View
    private lateinit var continueCountText: TextView
    private lateinit var btnContinueSettings: LinearLayout
    private lateinit var iconContinueSettings: ImageView
    private lateinit var labelContinueSettings: TextView
    private lateinit var continueWatchingGrid: RecyclerView
    private lateinit var continueEmptyCard: TextView

    private lateinit var upcomingSection: View
    private lateinit var upcomingModeBadge: TextView
    private lateinit var btnManageShows: LinearLayout
    private lateinit var iconManageShows: ImageView
    private lateinit var labelManageShows: TextView
    private lateinit var upcomingGrid: RecyclerView
    private lateinit var upcomingEmptyCard: TextView

    private lateinit var appsSection: View
    private lateinit var appsSectionCount: TextView
    private lateinit var appGrid: RecyclerView
    private lateinit var emptyMessage: TextView

    private var visibleApps: List<AppEntry> = emptyList()
    private var hiddenApps: List<AppEntry> = emptyList()
    private var activePackages: Set<String> = emptySet()
    private var currentWeather: WeatherSnapshot? = null
    private var currentResumeItems: List<RecentMediaItem> = emptyList()
    private var currentUpcoming: List<UpcomingShowItem> = emptyList()

    private var focusedApp: AppEntry? = null
    private var focusSection: FocusSection = FocusSection.APP
    private var didRequestInitialFocus = false
    private var activeDialog: Dialog? = null
    private var lastGlowColor: Int = 0
    private var pendingGlowColor: Int = AppRepository.DEFAULT_TERRACOTTA
    private var showingLayerA = false
    private var shownBackdropPkg: String? = null
    private var pendingBackdropPkg: String? = null

    private val applyGlowRunnable = Runnable {
        if (lastGlowColor != pendingGlowColor) {
            lastGlowColor = pendingGlowColor
            ambientGlowView.setColorFilter(pendingGlowColor, PorterDuff.Mode.SRC_IN)
        }
    }

    private val applyBackdropRunnable = Runnable {
        applyBackdropFor(pendingBackdropPkg)
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            updateStatusBar()
            refreshWeather(force = false)
            refreshResumeItems()
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        setContentView(R.layout.activity_main)
        repository = AppRepository(applicationContext)
        weatherRepository = WeatherRepository(applicationContext)
        backdropRepository = BackdropRepository(applicationContext)
        mediaHistoryRepository = MediaHistoryRepository(applicationContext)
        upcomingShowsRepository = UpcomingShowsRepository(applicationContext)
        dashboardSyncManager = DashboardSyncManager(applicationContext)

        bindViews()
        setupAmbientGlow()
        setupTopPills()
        setupWeatherCard()
        setupContinueSettingsButton()
        setupManageShowsButton()
        setupResumeRail()
        setupUpcomingRail()
        setupAppGrid()
        updateStatusBar()

        // Instant cached paint on cold start
        currentWeather = weatherRepository.getCachedSnapshot()
        renderWeather(currentWeather)
        currentUpcoming = upcomingShowsRepository.getCachedUpcoming()
        renderUpcoming(currentUpcoming)
        refreshResumeItems()

        packageReceiver = repository.registerPackageReceiver { reloadApps() }
        registerDashboardReceiver()

        reloadApps()
        refreshWeather(force = false)
        refreshUpcoming(force = false)
    }

    private fun registerDashboardReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    BackdropRepository.ACTION_LIVE_BACKDROP_UPDATED -> {
                        val updatedPkg = intent.getStringExtra(BackdropRepository.EXTRA_PACKAGE_NAME) ?: return
                        if (updatedPkg == shownBackdropPkg) shownBackdropPkg = null
                        val current = focusedApp
                        if (focusSection == FocusSection.APP && current != null && current.packageName == updatedPkg) {
                            updateAppSpotlight(current)
                        }
                        refreshResumeItems()
                    }
                    MediaHistoryRepository.ACTION_MEDIA_HISTORY_UPDATED -> {
                        refreshResumeItems()
                    }
                    UpcomingShowsRepository.ACTION_UPCOMING_UPDATED -> {
                        refreshUpcoming(force = true)
                    }
                    HearthSyncReceiver.ACTION_DASHBOARD_REFRESH_REQUIRED -> {
                        refreshWeather(force = true)
                        refreshUpcoming(force = true)
                        refreshResumeItems()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BackdropRepository.ACTION_LIVE_BACKDROP_UPDATED)
            addAction(MediaHistoryRepository.ACTION_MEDIA_HISTORY_UPDATED)
            addAction(UpcomingShowsRepository.ACTION_UPCOMING_UPDATED)
            addAction(HearthSyncReceiver.ACTION_DASHBOARD_REFRESH_REQUIRED)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        dashboardReceiver = receiver
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        activePackages = repository.getRecentlyActivePackages()
        shownBackdropPkg = null
        refreshResumeItems()
        focusedApp?.let {
            updateAppSpotlight(it)
            applyBackdropFor(it.packageName, force = true)
        }
        val pkgs = visibleApps.map { it.packageName }
        if (pkgs.isNotEmpty()) {
            scope.launch {
                backdropRepository.rotateCatalogBackdrops(pkgs)
                focusedApp?.let { current ->
                    if (backdropRepository.isBackdropsEnabled()) {
                        applyBackdropFor(current.packageName, force = true)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val remoteChanged = dashboardSyncManager.importPendingRemoteConfig(
            upcomingShowsRepository,
            weatherRepository,
            mediaHistoryRepository,
        )
        activePackages = repository.getRecentlyActivePackages()
        shownBackdropPkg = null
        updateStatusBar()
        refreshResumeItems()
        refreshWeather(force = remoteChanged)
        refreshUpcoming(force = remoteChanged)
        focusedApp?.let {
            applyBackdropFor(it.packageName, force = true)
        }
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, 15_000L)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(applyGlowRunnable)
        mainHandler.removeCallbacks(applyBackdropRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(applyGlowRunnable)
        mainHandler.removeCallbacks(applyBackdropRunnable)
        packageReceiver?.let { runCatching { unregisterReceiver(it) } }
        dashboardReceiver?.let { runCatching { unregisterReceiver(it) } }
        activeDialog?.dismiss()
        scope.cancel()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (activeDialog?.isShowing == true) {
            activeDialog?.dismiss()
            activeDialog = null
        }
    }

    private fun bindViews() {
        ambientGlowView = findViewById(R.id.ambientGlowView)
        backdropImageA = findViewById(R.id.backdropImageA)
        backdropImageB = findViewById(R.id.backdropImageB)
        dateText = findViewById(R.id.dateText)
        appCountText = findViewById(R.id.appCountText)
        tempText = findViewById(R.id.tempText)
        clockText = findViewById(R.id.clockText)
        wifiDot = findViewById(R.id.wifiDot)
        wifiIcon = findViewById(R.id.wifiIcon)
        btnBluetooth = findViewById(R.id.btnBluetooth)
        iconBluetooth = findViewById(R.id.iconBluetooth)
        btnSystem = findViewById(R.id.btnSystem)
        iconSystem = findViewById(R.id.iconSystem)
        labelSystem = findViewById(R.id.labelSystem)

        dashboardScroll = findViewById(R.id.dashboardScroll)
        spotlightTitle = findViewById(R.id.spotlightTitle)
        spotlightPinDot = findViewById(R.id.spotlightPinDot)
        spotlightActiveBadge = findViewById(R.id.spotlightActiveBadge)
        spotlightPinnedLabel = findViewById(R.id.spotlightPinnedLabel)
        spotlightFeatureText = findViewById(R.id.spotlightFeatureText)

        weatherCard = findViewById(R.id.weatherCard)
        weatherMainIcon = findViewById(R.id.weatherMainIcon)
        weatherMainTemp = findViewById(R.id.weatherMainTemp)
        weatherConditionCity = findViewById(R.id.weatherConditionCity)
        weatherMetaText = findViewById(R.id.weatherMetaText)
        weatherForecastRow = findViewById(R.id.weatherForecastRow)
        weatherBorderOverlay = findViewById(R.id.weatherBorderOverlay)

        continueWatchingSection = findViewById(R.id.continueWatchingSection)
        continueCountText = findViewById(R.id.continueCountText)
        btnContinueSettings = findViewById(R.id.btnContinueSettings)
        iconContinueSettings = findViewById(R.id.iconContinueSettings)
        labelContinueSettings = findViewById(R.id.labelContinueSettings)
        continueWatchingGrid = findViewById(R.id.continueWatchingGrid)
        continueEmptyCard = findViewById(R.id.continueEmptyCard)

        upcomingSection = findViewById(R.id.upcomingSection)
        upcomingModeBadge = findViewById(R.id.upcomingModeBadge)
        btnManageShows = findViewById(R.id.btnManageShows)
        iconManageShows = findViewById(R.id.iconManageShows)
        labelManageShows = findViewById(R.id.labelManageShows)
        upcomingGrid = findViewById(R.id.upcomingGrid)
        upcomingEmptyCard = findViewById(R.id.upcomingEmptyCard)

        appsSection = findViewById(R.id.appsSection)
        appsSectionCount = findViewById(R.id.appsSectionCount)
        appGrid = findViewById(R.id.appGrid)
        emptyMessage = findViewById(R.id.emptyMessage)
    }

    private fun setupAmbientGlow() {
        val w = 128
        val h = 72
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                w * 0.5f,
                h * 0.11f,
                w * 0.62f,
                intArrayOf(
                    Color.argb(44, 255, 255, 255),
                    Color.argb(14, 255, 255, 255),
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        ambientGlowView.setImageBitmap(bitmap)
        pendingGlowColor = AppRepository.DEFAULT_TERRACOTTA
        lastGlowColor = pendingGlowColor
        ambientGlowView.setColorFilter(pendingGlowColor, PorterDuff.Mode.SRC_IN)
    }

    private fun scheduleAmbientColor(color: Int) {
        pendingGlowColor = color
        mainHandler.removeCallbacks(applyGlowRunnable)
        mainHandler.postDelayed(applyGlowRunnable, 80L)
    }

    private fun scheduleBackdrop(packageName: String?) {
        pendingBackdropPkg = packageName
        mainHandler.removeCallbacks(applyBackdropRunnable)
        mainHandler.postDelayed(applyBackdropRunnable, 120L)
    }

    private fun applyBackdropFor(packageName: String?, force: Boolean = false) {
        if (!backdropRepository.isBackdropsEnabled() || packageName == null) {
            fadeOutBackdrops()
            return
        }
        val isActive = packageName in activePackages
        val resolved = backdropRepository.getCachedBackdrop(packageName, isActive = isActive)
        if (resolved == null) {
            fadeOutBackdrops()
            return
        }

        if (!force && shownBackdropPkg == packageName) return
        shownBackdropPkg = packageName

        val incoming = if (showingLayerA) backdropImageB else backdropImageA
        val outgoing = if (showingLayerA) backdropImageA else backdropImageB
        showingLayerA = !showingLayerA

        incoming.animate().cancel()
        outgoing.animate().cancel()
        incoming.setImageBitmap(resolved.bitmap)
        incoming.alpha = 0f
        incoming.animate().withLayer().alpha(1f).setDuration(220L).start()
        outgoing.animate().withLayer().alpha(0f).setDuration(220L).start()
    }

    private fun fadeOutBackdrops() {
        shownBackdropPkg = null
        backdropImageA.animate().cancel()
        backdropImageB.animate().cancel()
        backdropImageA.animate().withLayer().alpha(0f).setDuration(180L).start()
        backdropImageB.animate().withLayer().alpha(0f).setDuration(180L).start()
    }

    private fun scrollFocusedViewIntoView(target: View, sectionHeaderAnchor: View? = null) {
        val marginPx = (28f * resources.displayMetrics.density).toInt()
        dashboardScroll.post {
            runCatching {
                val rect = Rect(0, 0, target.width, target.height)
                dashboardScroll.offsetDescendantRectToMyCoords(target, rect)
                var topBound = rect.top
                if (sectionHeaderAnchor != null) {
                    val headerRect = Rect(0, 0, sectionHeaderAnchor.width, sectionHeaderAnchor.height)
                    dashboardScroll.offsetDescendantRectToMyCoords(sectionHeaderAnchor, headerRect)
                    topBound = minOf(topBound, headerRect.top)
                }
                val desiredTop = (topBound - marginPx).coerceAtLeast(0)
                val desiredBottom = rect.bottom + marginPx
                val scrollY = dashboardScroll.scrollY
                val visibleHeight = dashboardScroll.height
                if (desiredTop < scrollY) {
                    dashboardScroll.smoothScrollTo(0, desiredTop)
                } else if (desiredBottom > scrollY + visibleHeight) {
                    val maxTopShift = (desiredBottom - visibleHeight).coerceAtLeast(0)
                    dashboardScroll.smoothScrollTo(0, minOf(desiredTop, maxTopShift))
                }
            }
        }
    }

    private fun setupTopPills() {
        btnBluetooth.setOnFocusChangeListener { _, hasFocus ->
            val fg = if (hasFocus) COLOR_WARM_INK else COLOR_MUTED
            iconBluetooth.setColorFilter(fg, PorterDuff.Mode.SRC_IN)
        }
        btnBluetooth.setOnClickListener { repository.openBluetoothSettings() }

        btnSystem.setOnFocusChangeListener { _, hasFocus ->
            val fg = if (hasFocus) COLOR_WARM_INK else COLOR_MUTED
            labelSystem.setTextColor(fg)
            iconSystem.setColorFilter(fg, PorterDuff.Mode.SRC_IN)
        }
        btnSystem.setOnClickListener { showSystemModal() }
    }

    private fun setupWeatherCard() {
        weatherCard.setOnFocusChangeListener { _, hasFocus ->
            weatherCard.animate().cancel()
            weatherCard.animate()
                .withLayer()
                .scaleX(if (hasFocus) 1.03f else 1.0f)
                .scaleY(if (hasFocus) 1.03f else 1.0f)
                .setDuration(90L)
                .start()
            weatherBorderOverlay.setBackgroundResource(
                if (hasFocus) R.drawable.bg_tile_border_focused else R.drawable.bg_tile_border_idle
            )
            if (hasFocus) {
                focusSection = FocusSection.WEATHER
                dashboardScroll.smoothScrollTo(0, 0)
                val w = currentWeather
                spotlightTitle.text = w?.let { "${it.city} Weather" } ?: "Weather"
                spotlightPinDot.visibility = View.GONE
                spotlightActiveBadge.visibility = View.GONE
                spotlightPinnedLabel.visibility = View.GONE
                spotlightFeatureText.text = w?.let {
                    "${it.conditionLabel} · Feels ${it.feelsLikeC}° · Wind ${it.windKmh} km/h · Press OK to change city"
                } ?: "Press OK to refresh or pick a city"
            }
        }
        weatherCard.setOnClickListener { showWeatherModal() }
    }

    private fun setupContinueSettingsButton() {
        btnContinueSettings.setOnFocusChangeListener { _, hasFocus ->
            val fg = if (hasFocus) COLOR_WARM_INK else COLOR_MUTED
            labelContinueSettings.setTextColor(fg)
            iconContinueSettings.setColorFilter(fg, PorterDuff.Mode.SRC_IN)
            if (hasFocus) {
                focusSection = FocusSection.OTHER
                scrollFocusedViewIntoView(btnContinueSettings, continueWatchingSection)
            }
        }
        btnContinueSettings.setOnClickListener { showContinueWatchingSettingsModal() }
    }

    private fun updateContinueAutoClearLabel() {
        val mins = mediaHistoryRepository.getAutoClearMinutes()
        labelContinueSettings.text = if (mins <= 0) "Auto-clear: Off" else "Auto-clear < ${mins}m"
    }

    private fun setupManageShowsButton() {
        btnManageShows.setOnFocusChangeListener { _, hasFocus ->
            val fg = if (hasFocus) COLOR_WARM_INK else COLOR_MUTED
            labelManageShows.setTextColor(fg)
            iconManageShows.setColorFilter(fg, PorterDuff.Mode.SRC_IN)
            if (hasFocus) scrollFocusedViewIntoView(btnManageShows, upcomingSection)
        }
        btnManageShows.setOnClickListener { showManageShowsModal() }
    }

    private fun setupResumeRail() {
        resumeAdapter = ResumeMediaAdapter(
            scope = scope,
            mediaHistoryRepository = mediaHistoryRepository,
            onFocused = { item, view ->
                focusSection = FocusSection.RESUME
                scrollFocusedViewIntoView(view, continueWatchingSection)
                spotlightTitle.text = item.title
                spotlightPinDot.visibility = if (item.isPlaying) View.VISIBLE else View.GONE
                spotlightActiveBadge.visibility = if (item.isPlaying) View.VISIBLE else View.GONE
                spotlightPinnedLabel.visibility = View.GONE
                spotlightFeatureText.text = "${item.appLabel} · ${item.metaLine()} · Press OK to resume"
                scheduleBackdrop(item.packageName)
            },
            onClick = { item ->
                mediaHistoryRepository.resumeItem(item, repository)
            },
            onLongClick = { item ->
                showResumeContextModal(item)
            },
        )
        continueWatchingGrid.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        continueWatchingGrid.itemAnimator = null
        continueWatchingGrid.adapter = resumeAdapter
    }

    private fun setupUpcomingRail() {
        upcomingAdapter = UpcomingShowsAdapter(
            scope = scope,
            upcomingShowsRepository = upcomingShowsRepository,
            onFocused = { show, view ->
                focusSection = FocusSection.UPCOMING
                scrollFocusedViewIntoView(view, upcomingSection)
                spotlightTitle.text = show.showName
                spotlightPinDot.visibility = if (show.isUserChosen || show.isImminent()) View.VISIBLE else View.GONE
                spotlightActiveBadge.visibility = if (show.isImminent()) View.VISIBLE else View.GONE
                spotlightPinnedLabel.visibility = if (show.isUserChosen) View.VISIBLE else View.GONE
                val epLabel = listOfNotNull(show.episodeCode(), show.episodeTitle).joinToString(" · ")
                val src = if (show.isUserChosen) "My Show" else if (show.isFromWatched) "From History" else "Auto"
                spotlightFeatureText.text = listOfNotNull(
                    show.countdownLabel(),
                    epLabel.takeIf { it.isNotBlank() },
                    show.network,
                    src,
                ).joinToString(" · ")
            },
            onClick = { show ->
                showUpcomingDetailModal(show)
            },
            onLongClick = { show ->
                showUpcomingDetailModal(show)
            },
        )
        upcomingGrid.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        upcomingGrid.itemAnimator = null
        upcomingGrid.adapter = upcomingAdapter
    }

    private fun setupAppGrid() {
        appAdapter = AppGridAdapter(
            onAppFocused = { app ->
                focusSection = FocusSection.APP
                updateAppSpotlight(app)
                val idx = visibleApps.indexOfFirst { it.packageName == app.packageName }
                if (idx >= 0) {
                    appGrid.findViewHolderForAdapterPosition(idx)?.itemView?.let {
                        scrollFocusedViewIntoView(it, if (idx < 4) appsSection else null)
                    }
                }
            },
            onAppClick = { app -> repository.launchApp(app.packageName) },
            onAppLongClick = { app, pos -> showContextMenuModal(app, pos) },
        )
        appGrid.layoutManager = GridLayoutManager(this, 4)
        appGrid.itemAnimator = null
        appGrid.isNestedScrollingEnabled = false
        appGrid.setHasFixedSize(false)
        appGrid.adapter = appAdapter
    }

    private fun updateAppSpotlight(app: AppEntry?) {
        focusedApp = app
        spotlightTitle.text = app?.label ?: "Your Apps"
        val isActive = app != null && app.packageName in activePackages
        val pinned = app?.isPinned == true
        spotlightPinDot.visibility = if (isActive || pinned) View.VISIBLE else View.GONE
        spotlightActiveBadge.visibility = if (isActive) View.VISIBLE else View.GONE
        spotlightPinnedLabel.visibility = if (pinned) View.VISIBLE else View.GONE

        val caption = if (backdropRepository.isBackdropsEnabled() && app != null) {
            backdropRepository.getCaption(app.packageName, isActive = isActive)
        } else {
            null
        }
        spotlightFeatureText.text = caption ?: "Press OK to open · Hold OK for options"

        scheduleAmbientColor(app?.accentColor ?: AppRepository.DEFAULT_TERRACOTTA)
        scheduleBackdrop(app?.packageName)
    }

    private fun updateStatusBar() {
        val now = LocalDateTime.now()
        val locale = Locale.getDefault()
        clockText.text = now.format(DateTimeFormatter.ofPattern("HH:mm", locale))
        dateText.text = now.format(DateTimeFormatter.ofPattern("EEEE, MMM d", locale))

        val connected = isNetworkConnected()
        wifiDot.setBackgroundResource(if (connected) R.drawable.dot_wifi_on else R.drawable.dot_terracotta)
        wifiIcon.setImageResource(if (connected) R.drawable.ic_wifi else R.drawable.ic_wifi_off)
    }

    private fun renderWeather(snapshot: WeatherSnapshot?) {
        if (snapshot == null) {
            tempText.visibility = View.GONE
            weatherMainTemp.text = "--°"
            weatherConditionCity.text = "Weather unavailable"
            weatherMetaText.text = "Press OK to set city or retry"
            weatherForecastRow.removeAllViews()
            return
        }

        tempText.visibility = View.VISIBLE
        tempText.text = "${snapshot.tempC}°"

        weatherMainIcon.setImageResource(WeatherRepository.mapWmoIconRes(snapshot.weatherCode, snapshot.isDay))
        weatherMainTemp.text = "${snapshot.tempC}°"
        weatherConditionCity.text = "${snapshot.conditionLabel} · ${snapshot.city}"
        weatherMetaText.text = "Feels ${snapshot.feelsLikeC}° · H ${snapshot.highC}° L ${snapshot.lowC}° · ${snapshot.windKmh} km/h"

        weatherForecastRow.removeAllViews()
        val fontMed = ResourcesCompat.getFont(this, R.font.manrope_medium)
        val forecastDays = snapshot.daily.drop(1).take(3).ifEmpty { snapshot.daily.take(3) }
        forecastDays.forEach { day ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val label = TextView(this).apply {
                text = if (day.dayLabel == "Tomorrow") "Tmrw" else day.dayLabel.take(3)
                setTextColor(COLOR_MUTED)
                textSize = 11f
                typeface = fontMed
            }
            val icon = ImageView(this).apply {
                val sz = (14f * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    marginStart = (5f * resources.displayMetrics.density).toInt()
                    marginEnd = (5f * resources.displayMetrics.density).toInt()
                }
                setImageResource(WeatherRepository.mapWmoIconRes(day.weatherCode, true))
                setColorFilter(COLOR_MUTED, PorterDuff.Mode.SRC_IN)
            }
            val temps = TextView(this).apply {
                text = "${day.tempMaxC}°/${day.tempMinC}°"
                setTextColor(COLOR_ALABASTER)
                textSize = 11f
                fontFeatureSettings = "tnum"
                typeface = fontMed
            }
            col.addView(label)
            col.addView(icon)
            col.addView(temps)
            weatherForecastRow.addView(col)
        }
    }

    private fun refreshWeather(force: Boolean) {
        scope.launch {
            val snapshot = weatherRepository.refreshSnapshot(force = force)
            if (snapshot != null) {
                currentWeather = snapshot
                renderWeather(snapshot)
                exportDashboardStateAsync()
            }
        }
    }

    private fun refreshResumeItems() {
        updateContinueAutoClearLabel()
        val items = mediaHistoryRepository.getResumeItems(activePackages)
        currentResumeItems = items
        if (items.isEmpty()) {
            continueWatchingGrid.visibility = View.GONE
            continueEmptyCard.visibility = View.VISIBLE
            continueCountText.text = ""
        } else {
            continueWatchingGrid.visibility = View.VISIBLE
            continueEmptyCard.visibility = View.GONE
            continueCountText.text = "${items.size} recent"
            resumeAdapter.submitList(items)
        }
        exportDashboardStateAsync()
    }

    private fun renderUpcoming(items: List<UpcomingShowItem>) {
        upcomingModeBadge.text = upcomingShowsRepository.getMode().displayLabel()
        if (items.isEmpty()) {
            upcomingGrid.visibility = View.GONE
            upcomingEmptyCard.visibility = View.VISIBLE
        } else {
            upcomingGrid.visibility = View.VISIBLE
            upcomingEmptyCard.visibility = View.GONE
            upcomingAdapter.submitList(items)
        }
    }

    private fun refreshUpcoming(force: Boolean) {
        scope.launch {
            val items = upcomingShowsRepository.refreshUpcoming(force = force)
            currentUpcoming = items
            renderUpcoming(items)
            exportDashboardStateAsync()
        }
    }

    private fun exportDashboardStateAsync() {
        val weather = currentWeather
        val resume = currentResumeItems
        val upcoming = currentUpcoming
        val autoClearMinutes = mediaHistoryRepository.getAutoClearMinutes()
        scope.launch(Dispatchers.IO) {
            dashboardSyncManager.exportState(
                weather = weather,
                resumeItems = resume,
                upcoming = upcoming,
                userShows = upcomingShowsRepository.getUserShows(),
                mode = upcomingShowsRepository.getMode(),
                customCity = weatherRepository.getCustomCityName(),
                autoClearMinutes = autoClearMinutes,
            )
        }
    }

    private fun reloadApps(focusPackage: String? = null) {
        scope.launch {
            activePackages = repository.getRecentlyActivePackages()
            val loaded = repository.loadApps()
            visibleApps = loaded.filterNot { it.isHidden }
            hiddenApps = loaded.filter { it.isHidden }

            appCountText.text = "${visibleApps.size} apps"
            appsSectionCount.text = "${visibleApps.size} installed"

            if (visibleApps.isEmpty()) {
                appGrid.visibility = View.GONE
                emptyMessage.visibility = View.VISIBLE
                emptyMessage.text = if (hiddenApps.isNotEmpty()) {
                    "All apps are hidden. Open System → Hidden Apps to restore them."
                } else {
                    "No apps found."
                }
                updateAppSpotlight(null)
            } else {
                appGrid.visibility = View.VISIBLE
                emptyMessage.visibility = View.GONE
                appAdapter.submitList(visibleApps, repository.isDarkEditorialMode())
                val focusIdx = focusPackage?.let { pkg ->
                    visibleApps.indexOfFirst { it.packageName == pkg }
                }?.takeIf { it >= 0 } ?: 0
                val shouldFocusAppGrid = focusPackage != null ||
                    (currentResumeItems.isEmpty() && currentUpcoming.isEmpty())
                if (focusedApp == null && shouldFocusAppGrid) {
                    updateAppSpotlight(visibleApps[focusIdx])
                }
                if (!didRequestInitialFocus || focusPackage != null) {
                    didRequestInitialFocus = true
                    if (focusPackage != null) {
                        focusSection = FocusSection.APP
                        appGrid.post {
                            appGrid.findViewHolderForAdapterPosition(focusIdx)?.itemView?.requestFocus()
                        }
                    } else if (currentResumeItems.isNotEmpty()) {
                        focusSection = FocusSection.RESUME
                        continueWatchingGrid.post {
                            continueWatchingGrid.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        }
                    } else if (currentUpcoming.isNotEmpty()) {
                        focusSection = FocusSection.UPCOMING
                        upcomingGrid.post {
                            upcomingGrid.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        }
                    } else {
                        focusSection = FocusSection.APP
                        appGrid.post {
                            appGrid.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
                        }
                    }
                }

                launch {
                    backdropRepository.prefetchBackdrops(visibleApps.map { it.packageName })
                    focusedApp?.let { current ->
                        if (backdropRepository.isBackdropsEnabled()) {
                            applyBackdropFor(current.packageName)
                        }
                    }
                }
            }
            refreshResumeItems()
        }
    }

    // --- Modals ---

    private fun dpToPx(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()

    private fun inflateDialogView(dialog: Dialog, layoutRes: Int): View {
        val decor = dialog.window?.decorView as? ViewGroup
        return LayoutInflater.from(this).inflate(layoutRes, decor, false)
    }

    private fun showDialogSized(dialog: Dialog, root: View, widthDp: Int) {
        dialog.setContentView(root)
        dialog.setOnDismissListener { activeDialog = null }
        activeDialog = dialog
        dialog.show()
        dialog.window?.setLayout(dpToPx(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun showWeatherModal() {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        val w = currentWeather
        root.findViewById<TextView>(R.id.modalTitle).text = w?.let { "${it.city} · ${it.tempC}°" } ?: "Weather"
        root.findViewById<TextView>(R.id.modalSubtitle).text = w?.let {
            "${it.conditionLabel} · Feels ${it.feelsLikeC}° · Wind ${it.windKmh} km/h"
        } ?: "Configure location or refresh forecast"
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        if (w != null && w.daily.isNotEmpty()) {
            val fontMed = ResourcesCompat.getFont(this, R.font.manrope_medium)
            val summaryBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, dpToPx(12))
            }
            w.daily.forEach { d ->
                val line = TextView(this).apply {
                    text = "${d.dayLabel.padEnd(9)} ${WeatherRepository.mapWmoCondition(d.weatherCode)} · ${d.tempMaxC}° / ${d.tempMinC}° · ${d.precipProb}% rain"
                    setTextColor(COLOR_MUTED)
                    textSize = 12f
                    fontFeatureSettings = "tnum"
                    typeface = fontMed
                    setPadding(0, 3, 0, 3)
                }
                summaryBox.addView(line)
            }
            actions.addView(summaryBox)
        }

        val refreshRow = createModalRow(actions, R.drawable.ic_refresh, "Refresh Forecast") {
            dialog.dismiss()
            refreshWeather(force = true)
        }
        val cityRow = createModalRow(actions, R.drawable.ic_location, "Set Custom City…") {
            dialog.dismiss()
            showCitySearchModal()
        }
        actions.addView(refreshRow)
        actions.addView(cityRow)

        if (weatherRepository.getCustomCityName() != null) {
            val autoRow = createModalRow(actions, R.drawable.ic_wifi, "Use Automatic Location") {
                weatherRepository.clearCustomLocation()
                dialog.dismiss()
                refreshWeather(force = true)
            }
            actions.addView(autoRow)
        }

        showDialogSized(dialog, root, 420)
        refreshRow.requestFocus()
    }

    private fun showCitySearchModal() {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_search_modal)
        root.findViewById<TextView>(R.id.searchModalTitle).text = "Weather City"
        root.findViewById<TextView>(R.id.searchModalSubtitle).text = "Search for your city using Open-Meteo"
        val input = root.findViewById<EditText>(R.id.searchModalInput)
        val submitBtn = root.findViewById<LinearLayout>(R.id.searchModalSubmit)
        val submitIcon = root.findViewById<ImageView>(R.id.searchModalSubmitIcon)
        val submitLabel = root.findViewById<TextView>(R.id.searchModalSubmitLabel)
        val status = root.findViewById<TextView>(R.id.searchModalStatus)
        val resultsContainer = root.findViewById<LinearLayout>(R.id.searchModalResults)
        input.hint = "e.g. Bucharest, London, Paris"

        submitBtn.setOnFocusChangeListener { _, hasFocus ->
            val fg = if (hasFocus) COLOR_WARM_INK else COLOR_ALABASTER
            submitLabel.setTextColor(fg)
            submitIcon.setColorFilter(fg, PorterDuff.Mode.SRC_IN)
        }

        val runSearch = {
            val q = input.text.toString().trim()
            if (q.length >= 2) {
                status.visibility = View.VISIBLE
                status.text = "Searching..."
                resultsContainer.removeAllViews()
                scope.launch {
                    val found = weatherRepository.searchCities(q)
                    if (!dialog.isShowing || isFinishing || isDestroyed) return@launch
                    if (found.isEmpty()) {
                        status.text = "No cities found for \"$q\""
                    } else {
                        status.visibility = View.GONE
                        found.forEach { loc ->
                            val row = createModalRow(resultsContainer, R.drawable.ic_location, loc.displayLabel()) {
                                weatherRepository.setCustomLocation(loc.name, loc.lat, loc.lon)
                                dialog.dismiss()
                                refreshWeather(force = true)
                            }
                            resultsContainer.addView(row)
                        }
                        resultsContainer.getChildAt(0)?.requestFocus()
                    }
                }
            }
        }

        submitBtn.setOnClickListener { runSearch() }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                runSearch()
                true
            } else {
                false
            }
        }

        showDialogSized(dialog, root, 500)
        input.requestFocus()
    }

    private fun showResumeContextModal(item: RecentMediaItem) {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        root.findViewById<TextView>(R.id.modalTitle).text = item.title
        root.findViewById<TextView>(R.id.modalSubtitle).text = "${item.appLabel} · ${item.metaLine()}"
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        val resumeRow = createModalRow(actions, R.drawable.ic_play, "Resume") {
            dialog.dismiss()
            mediaHistoryRepository.resumeItem(item, repository)
        }
        val openAppRow = createModalRow(actions, R.drawable.ic_open, "Open ${item.appLabel}") {
            dialog.dismiss()
            repository.launchApp(item.packageName)
        }
        actions.addView(resumeRow)
        actions.addView(openAppRow)

        if (!item.isSnapshotFallback) {
            val trackRow = createModalRow(actions, R.drawable.ic_star_outline, "Track Upcoming Episodes") {
                dialog.dismiss()
                scope.launch {
                    val matches = upcomingShowsRepository.searchShows(item.title)
                    if (isFinishing || isDestroyed) return@launch
                    val top = matches.firstOrNull()
                    if (top != null) {
                        val resolved = upcomingShowsRepository.resolveShow(top)
                        if (isFinishing || isDestroyed) return@launch
                        if (resolved != null) {
                            upcomingShowsRepository.addUserShow(resolved)
                            refreshUpcoming(force = true)
                        }
                    } else {
                        showShowSearchModal(initialQuery = item.title)
                    }
                }
            }
            val removeRow = createModalRow(actions, R.drawable.ic_delete, "Remove from Continue Watching") {
                mediaHistoryRepository.removeItem(item.id)
                dialog.dismiss()
                refreshResumeItems()
            }
            actions.addView(trackRow)
            actions.addView(removeRow)
        }

        showDialogSized(dialog, root, 420)
        resumeRow.requestFocus()
    }

    private fun showUpcomingDetailModal(show: UpcomingShowItem) {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        root.findViewById<TextView>(R.id.modalTitle).text = show.showName
        val subParts = listOfNotNull(
            show.countdownLabel(),
            show.episodeCode(),
            show.episodeTitle,
            show.network,
        )
        root.findViewById<TextView>(R.id.modalSubtitle).text = subParts.joinToString(" · ")
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        if (!show.summary.isNullOrBlank()) {
            val summaryText = TextView(this).apply {
                text = show.summary.take(220).let { if (show.summary.length > 220) "$it…" else it }
                setTextColor(COLOR_MUTED)
                textSize = 12f
                typeface = ResourcesCompat.getFont(this@MainActivity, R.font.manrope_medium)
                setPadding(0, 0, 0, dpToPx(12))
            }
            actions.addView(summaryText)
        }

        var firstFocusable: View? = null
        val bestApp = upcomingShowsRepository.findBestAppForShow(show, repository)
        if (bestApp != null) {
            val openRow = createModalRow(actions, R.drawable.ic_open, "Open in ${bestApp.second}") {
                dialog.dismiss()
                upcomingShowsRepository.openShowInApp(show, repository)
            }
            actions.addView(openRow)
            firstFocusable = openRow
        }

        val pinRow = createModalRow(
            actions,
            if (show.isUserChosen) R.drawable.ic_star else R.drawable.ic_star_outline,
            if (show.isUserChosen) "Remove from My Shows" else "Pin to My Shows",
        ) {
            if (show.isUserChosen) {
                upcomingShowsRepository.removeUserShow(show.tvmazeId)
            } else {
                upcomingShowsRepository.addUserShow(
                    TrackedShow(
                        tvmazeId = show.tvmazeId,
                        name = show.showName,
                        imdbId = show.imdbId,
                        network = show.network,
                        imageUrl = show.imageUrl,
                        status = null,
                        source = "user",
                    )
                )
            }
            dialog.dismiss()
            refreshUpcoming(force = true)
        }
        actions.addView(pinRow)
        if (firstFocusable == null) firstFocusable = pinRow

        if (!show.isUserChosen) {
            val hideRow = createModalRow(actions, R.drawable.ic_visibility_off, "Hide from Upcoming") {
                upcomingShowsRepository.hideAutoShow(show.tvmazeId)
                dialog.dismiss()
                refreshUpcoming(force = true)
            }
            actions.addView(hideRow)
        }

        showDialogSized(dialog, root, 420)
        firstFocusable.requestFocus()
    }

    private fun showManageShowsModal() {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        val userShows = upcomingShowsRepository.getUserShows()
        root.findViewById<TextView>(R.id.modalTitle).text = "Upcoming Shows"
        root.findViewById<TextView>(R.id.modalSubtitle).text = "${userShows.size} pinned · ${upcomingShowsRepository.getMode().displayLabel()}"
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        val modeRow = createModalRow(
            actions,
            R.drawable.ic_calendar,
            "Source: ${upcomingShowsRepository.getMode().displayLabel()}",
        ) {
            upcomingShowsRepository.cycleMode()
            dialog.dismiss()
            refreshUpcoming(force = true)
            showManageShowsModal()
        }
        val searchRow = createModalRow(actions, R.drawable.ic_search, "Search Show by Name…") {
            dialog.dismiss()
            showShowSearchModal()
        }
        val browseRow = createModalRow(actions, R.drawable.ic_star_outline, "Browse Trending Shows") {
            dialog.dismiss()
            showTrendingShowsBrowserModal()
        }
        val refreshRow = createModalRow(actions, R.drawable.ic_refresh, "Refresh Schedule") {
            dialog.dismiss()
            refreshUpcoming(force = true)
        }

        actions.addView(modeRow)
        actions.addView(searchRow)
        actions.addView(browseRow)
        actions.addView(refreshRow)

        if (userShows.isNotEmpty()) {
            val header = TextView(this).apply {
                text = "Remove a tracked show:"
                setTextColor(COLOR_SUBTLE)
                textSize = 12f
                typeface = ResourcesCompat.getFont(this@MainActivity, R.font.manrope_medium)
                setPadding(4, dpToPx(10), 0, 6)
            }
            actions.addView(header)
            userShows.forEach { tracked ->
                val row = createModalRow(actions, R.drawable.ic_delete, tracked.name) {
                    upcomingShowsRepository.removeUserShow(tracked.tvmazeId)
                    dialog.dismiss()
                    refreshUpcoming(force = true)
                    showManageShowsModal()
                }
                actions.addView(row)
            }
        }

        showDialogSized(dialog, root, 420)
        modeRow.requestFocus()
    }

    private fun showShowSearchModal(initialQuery: String = "") {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_search_modal)
        root.findViewById<TextView>(R.id.searchModalTitle).text = "Add Show to Track"
        root.findViewById<TextView>(R.id.searchModalSubtitle).text = "Search TVMaze to pin upcoming episodes"
        val input = root.findViewById<EditText>(R.id.searchModalInput)
        val submitBtn = root.findViewById<LinearLayout>(R.id.searchModalSubmit)
        val submitIcon = root.findViewById<ImageView>(R.id.searchModalSubmitIcon)
        val submitLabel = root.findViewById<TextView>(R.id.searchModalSubmitLabel)
        val status = root.findViewById<TextView>(R.id.searchModalStatus)
        val resultsContainer = root.findViewById<LinearLayout>(R.id.searchModalResults)
        input.hint = "e.g. Severance, The Bear, Andor"
        if (initialQuery.isNotBlank()) input.setText(initialQuery)

        submitBtn.setOnFocusChangeListener { _, hasFocus ->
            val fg = if (hasFocus) COLOR_WARM_INK else COLOR_ALABASTER
            submitLabel.setTextColor(fg)
            submitIcon.setColorFilter(fg, PorterDuff.Mode.SRC_IN)
        }

        val runSearch = {
            val q = input.text.toString().trim()
            if (q.length >= 2) {
                status.visibility = View.VISIBLE
                status.text = "Searching TVMaze..."
                resultsContainer.removeAllViews()
                scope.launch {
                    val found = upcomingShowsRepository.searchShows(q)
                    if (!dialog.isShowing || isFinishing || isDestroyed) return@launch
                    if (found.isEmpty()) {
                        status.text = "No shows found for \"$q\""
                    } else {
                        status.visibility = View.GONE
                        val trackedIds = upcomingShowsRepository.getUserShows().map { it.tvmazeId }.toSet()
                        found.forEach { res ->
                            val isTracked = res.tvmazeId in trackedIds
                            val label = buildString {
                                append(res.name)
                                listOfNotNull(res.premieredYear, res.network).takeIf { it.isNotEmpty() }?.let {
                                    append(" · ").append(it.joinToString(" · "))
                                }
                                if (isTracked) append("  (Tracked)")
                            }
                            val row = createModalRow(
                                resultsContainer,
                                if (isTracked) R.drawable.ic_star else R.drawable.ic_add,
                                label,
                            ) {
                                scope.launch {
                                    if (isTracked) {
                                        upcomingShowsRepository.removeUserShow(res.tvmazeId)
                                    } else {
                                        upcomingShowsRepository.resolveShow(res)?.let {
                                            upcomingShowsRepository.addUserShow(it)
                                        }
                                    }
                                    if (!dialog.isShowing || isFinishing || isDestroyed) return@launch
                                    dialog.dismiss()
                                    refreshUpcoming(force = true)
                                }
                            }
                            resultsContainer.addView(row)
                        }
                        resultsContainer.getChildAt(0)?.requestFocus()
                    }
                }
            }
        }

        submitBtn.setOnClickListener { runSearch() }
        input.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                runSearch()
                true
            } else {
                false
            }
        }

        showDialogSized(dialog, root, 500)
        input.requestFocus()
        if (initialQuery.isNotBlank()) runSearch()
    }

    private fun showTrendingShowsBrowserModal() {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_search_modal)
        root.findViewById<TextView>(R.id.searchModalTitle).text = "Trending Shows"
        root.findViewById<TextView>(R.id.searchModalSubtitle).text = "Select any show to pin or unpin it"
        root.findViewById<EditText>(R.id.searchModalInput).visibility = View.GONE
        root.findViewById<LinearLayout>(R.id.searchModalSubmit).visibility = View.GONE
        val status = root.findViewById<TextView>(R.id.searchModalStatus)
        val resultsContainer = root.findViewById<LinearLayout>(R.id.searchModalResults)
        status.visibility = View.VISIBLE
        status.text = "Loading trending series..."

        showDialogSized(dialog, root, 500)

        scope.launch {
            val trending: List<ShowSearchResult> = upcomingShowsRepository.fetchPopularShowsForBrowser()
            if (!dialog.isShowing || isFinishing || isDestroyed) return@launch
            if (trending.isEmpty()) {
                status.text = "Unable to load trending series right now."
                return@launch
            }
            status.visibility = View.GONE
            val userShows = upcomingShowsRepository.getUserShows()
            trending.forEach { res ->
                val existingTracked = userShows.firstOrNull { tracked ->
                    (!res.imdbId.isNullOrBlank() && res.imdbId == tracked.imdbId) ||
                        tracked.name.equals(res.name, ignoreCase = true)
                }
                val alreadyTracked = existingTracked != null
                val label = if (alreadyTracked) "${res.name} (Tracked)" else res.name
                val row = createModalRow(
                    resultsContainer,
                    if (alreadyTracked) R.drawable.ic_star else R.drawable.ic_add,
                    label,
                ) {
                    if (existingTracked != null) {
                        upcomingShowsRepository.removeUserShow(existingTracked.tvmazeId)
                        dialog.dismiss()
                        refreshUpcoming(force = true)
                    } else {
                        status.visibility = View.VISIBLE
                        status.text = "Adding ${res.name}..."
                        scope.launch {
                            val resolved = upcomingShowsRepository.resolveShow(res)
                            if (resolved != null) {
                                upcomingShowsRepository.addUserShow(resolved)
                                refreshUpcoming(force = true)
                            }
                            if (!dialog.isShowing || isFinishing || isDestroyed) return@launch
                            dialog.dismiss()
                        }
                    }
                }
                resultsContainer.addView(row)
            }
            resultsContainer.getChildAt(0)?.requestFocus()
        }
    }

    private fun showSystemModal() {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        root.findViewById<TextView>(R.id.modalTitle).text = "System"
        root.findViewById<TextView>(R.id.modalSubtitle).text = repository.getSystemSummary()
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        val settingsRow = createModalRow(actions, R.drawable.ic_settings, "Android TV Settings") {
            dialog.dismiss()
            repository.openSystemSettings()
        }
        val btRow = createModalRow(actions, R.drawable.ic_bluetooth, "Bluetooth & Remotes") {
            dialog.dismiss()
            repository.openBluetoothSettings()
        }
        val showsRow = createModalRow(
            actions,
            R.drawable.ic_calendar,
            "Upcoming: ${upcomingShowsRepository.getMode().displayLabel()}",
        ) {
            dialog.dismiss()
            showManageShowsModal()
        }
        val weatherRow = createModalRow(actions, R.drawable.ic_location, "Weather Location") {
            dialog.dismiss()
            showWeatherModal()
        }
        val autoClearMins = mediaHistoryRepository.getAutoClearMinutes()
        val continueLabel = if (autoClearMins <= 0) {
            "Continue Watching: Keep all"
        } else {
            "Continue Watching: Clear < ${autoClearMins}m"
        }
        val continueRow = createModalRow(actions, R.drawable.ic_timer, continueLabel) {
            dialog.dismiss()
            showContinueWatchingSettingsModal()
        }
        val styleLabel = if (repository.isDarkEditorialMode()) {
            "Card Style: Dark Editorial"
        } else {
            "Card Style: Soft Banners"
        }
        val styleRow = createModalRow(actions, R.drawable.ic_palette, styleLabel) {
            repository.toggleDarkEditorialMode()
            dialog.dismiss()
            reloadApps()
        }
        val backdropLabel = if (backdropRepository.isBackdropsEnabled()) {
            "Backdrops: Cinema"
        } else {
            "Backdrops: Minimal"
        }
        val backdropRow = createModalRow(actions, R.drawable.ic_visibility, backdropLabel) {
            val enabled = backdropRepository.toggleBackdropsEnabled()
            dialog.dismiss()
            if (!enabled) fadeOutBackdrops()
            focusedApp?.let { updateAppSpotlight(it) }
        }

        actions.addView(settingsRow)
        actions.addView(btRow)
        actions.addView(continueRow)
        actions.addView(showsRow)
        actions.addView(weatherRow)
        actions.addView(styleRow)
        actions.addView(backdropRow)

        if (hiddenApps.isNotEmpty()) {
            val hiddenRow = createModalRow(
                actions,
                R.drawable.ic_visibility_off,
                "Hidden Apps (${hiddenApps.size})",
            ) {
                dialog.dismiss()
                showHiddenAppsModal()
            }
            actions.addView(hiddenRow)
        }

        showDialogSized(dialog, root, 420)
        settingsRow.requestFocus()
    }

    private fun showContinueWatchingSettingsModal() {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        val subtitleView = root.findViewById<TextView>(R.id.modalSubtitle)
        root.findViewById<TextView>(R.id.modalTitle).text = "Continue Watching"
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        fun updateHeader() {
            val mins = mediaHistoryRepository.getAutoClearMinutes()
            subtitleView.text = if (mins <= 0) {
                "Auto-clear is off · keeping all entries"
            } else {
                "Clear entries with less than $mins min remaining"
            }
        }

        val presets = listOf(
            0 to "Off (keep all)",
            1 to "1 minute",
            3 to "3 minutes (Default)",
            5 to "5 minutes",
            10 to "10 minutes",
            15 to "15 minutes",
        )
        val presetLabelViews = mutableListOf<Pair<Int, TextView>>()

        fun refreshPresetLabels() {
            val current = mediaHistoryRepository.getAutoClearMinutes()
            presetLabelViews.forEach { (value, textView) ->
                val base = presets.first { it.first == value }.second
                textView.text = if (value == current) "$base · Active" else base
            }
        }

        val plusRow = createModalRow(actions, R.drawable.ic_add, "+ 1 minute") {
            val next = (mediaHistoryRepository.getAutoClearMinutes() + 1)
                .coerceAtMost(MediaHistoryRepository.MAX_AUTO_CLEAR_MINUTES)
            mediaHistoryRepository.setAutoClearMinutes(next)
            updateHeader()
            refreshPresetLabels()
            refreshResumeItems()
        }
        val minusRow = createModalRow(actions, R.drawable.ic_arrow_left, "− 1 minute") {
            val next = (mediaHistoryRepository.getAutoClearMinutes() - 1)
                .coerceAtLeast(MediaHistoryRepository.MIN_AUTO_CLEAR_MINUTES)
            mediaHistoryRepository.setAutoClearMinutes(next)
            updateHeader()
            refreshPresetLabels()
            refreshResumeItems()
        }
        actions.addView(plusRow)
        actions.addView(minusRow)

        val header = TextView(this).apply {
            text = "Quick presets:"
            setTextColor(COLOR_SUBTLE)
            textSize = 12f
            typeface = ResourcesCompat.getFont(this@MainActivity, R.font.manrope_medium)
            setPadding(4, dpToPx(8), 0, 6)
        }
        actions.addView(header)

        presets.forEach { (value, baseLabel) ->
            val row = createModalRow(actions, R.drawable.ic_timer, baseLabel) {
                mediaHistoryRepository.setAutoClearMinutes(value)
                refreshResumeItems()
                dialog.dismiss()
            }
            presetLabelViews.add(value to row.findViewById(R.id.rowLabel))
            actions.addView(row)
        }

        updateHeader()
        refreshPresetLabels()
        showDialogSized(dialog, root, 420)
        plusRow.requestFocus()
    }

    private fun showContextMenuModal(app: AppEntry, position: Int) {
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        root.findViewById<TextView>(R.id.modalTitle).text = app.label
        root.findViewById<TextView>(R.id.modalSubtitle).text = app.packageName
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        val openRow = createModalRow(actions, R.drawable.ic_open, "Open") {
            dialog.dismiss()
            repository.launchApp(app.packageName)
        }
        actions.addView(openRow)

        val pinnedCount = visibleApps.count { it.isPinned }
        val groupStart = if (app.isPinned) 0 else pinnedCount
        val groupEnd = if (app.isPinned) (pinnedCount - 1) else visibleApps.lastIndex

        if (position > groupStart) {
            val moveLeftRow = createModalRow(actions, R.drawable.ic_arrow_left, "Move left") {
                repository.moveApp(app.packageName, -1, appAdapter.currentPackages())
                dialog.dismiss()
                reloadApps(focusPackage = app.packageName)
            }
            actions.addView(moveLeftRow)
        }

        if (position < groupEnd) {
            val moveRightRow = createModalRow(actions, R.drawable.ic_arrow_right, "Move right") {
                repository.moveApp(app.packageName, +1, appAdapter.currentPackages())
                dialog.dismiss()
                reloadApps(focusPackage = app.packageName)
            }
            actions.addView(moveRightRow)
        }

        val pinRow = createModalRow(
            actions,
            R.drawable.ic_pin,
            if (app.isPinned) "Unpin from top" else "Pin to top",
        ) {
            repository.togglePin(app.packageName)
            dialog.dismiss()
            reloadApps(focusPackage = app.packageName)
        }
        val hideRow = createModalRow(actions, R.drawable.ic_visibility_off, "Hide from Home") {
            repository.hideApp(app.packageName)
            dialog.dismiss()
            reloadApps()
        }
        val infoRow = createModalRow(actions, R.drawable.ic_info, "App info") {
            dialog.dismiss()
            repository.openAppInfo(app.packageName)
        }

        actions.addView(pinRow)
        actions.addView(hideRow)
        actions.addView(infoRow)

        showDialogSized(dialog, root, 420)
        openRow.requestFocus()
    }

    private fun showHiddenAppsModal() {
        if (hiddenApps.isEmpty()) return
        activeDialog?.dismiss()
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = inflateDialogView(dialog, R.layout.dialog_modal)
        root.findViewById<TextView>(R.id.modalTitle).text = "Hidden Apps"
        root.findViewById<TextView>(R.id.modalSubtitle).text = "Select an app to restore it to Home"
        val actions = root.findViewById<LinearLayout>(R.id.modalActions)

        var firstRow: View? = null
        hiddenApps.forEach { app ->
            val row = createModalRow(actions, R.drawable.ic_visibility, app.label) {
                repository.unhideApp(app.packageName)
                dialog.dismiss()
                reloadApps(focusPackage = app.packageName)
            }
            if (firstRow == null) firstRow = row
            actions.addView(row)
        }

        showDialogSized(dialog, root, 420)
        firstRow?.requestFocus()
    }

    private fun createModalRow(parent: ViewGroup, iconRes: Int, label: String, onClick: () -> Unit): View {
        val row = LayoutInflater.from(this).inflate(R.layout.item_modal_row, parent, false)
        val icon = row.findViewById<ImageView>(R.id.rowIcon)
        val text = row.findViewById<TextView>(R.id.rowLabel)
        icon.setImageResource(iconRes)
        text.text = label
        row.setOnFocusChangeListener { _, hasFocus ->
            val fg = if (hasFocus) COLOR_WARM_INK else COLOR_ALABASTER
            text.setTextColor(fg)
            icon.setColorFilter(fg, PorterDuff.Mode.SRC_IN)
        }
        row.setOnClickListener { onClick() }
        return row
    }

    private fun isNetworkConnected(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val COLOR_WARM_INK = 0xFF141312.toInt()
        private const val COLOR_ALABASTER = 0xFFF5F1EA.toInt()
        private const val COLOR_MUTED = 0xFFA8A29A.toInt()
        private const val COLOR_SUBTLE = 0xFF7D7770.toInt()
    }
}
