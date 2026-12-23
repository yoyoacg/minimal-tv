package com.minimal.tvlauncher

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

// 第 2 列国家/地区条目（海外模式用）
private data class RegionBucket(
    val name: String,
    val channels: List<TvChannel>
)

@OptIn(UnstableApi::class)
class MainActivity : Activity(), DlnaReceiver.Listener {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var httpMediaSourceFactory: DefaultMediaSourceFactory
    private lateinit var rtspMediaSourceFactory: RtspMediaSource.Factory

    private lateinit var clockDateText: TextView
    private lateinit var clockTimeText: TextView
    private lateinit var statusPill: TextView
    private lateinit var castBanner: TextView

    // 左侧动态三列容器（国内：分类→频道→今天/明天；海外：分类→国家→频道；影视仓：分类→列表）
    private lateinit var drawerRoot: LinearLayout
    private lateinit var categoryListView: ListView
    private lateinit var col2Container: LinearLayout
    private lateinit var col2ListView: ListView
    private lateinit var divider2: View
    private lateinit var col3Container: LinearLayout
    private lateinit var dayTabRow: LinearLayout
    private lateinit var epgTabToday: TextView
    private lateinit var epgTabTomorrow: TextView
    private lateinit var overseasColHeader: TextView
    private lateinit var col3ListView: ListView

    // 底部经典换台信息条
    private lateinit var bottomOsdPanel: LinearLayout
    private lateinit var osdChannelNum: TextView
    private lateinit var osdChannelName: TextView
    private lateinit var osdClockNow: TextView
    private lateinit var osdCurProg: TextView
    private lateinit var osdCurTime: TextView
    private lateinit var osdNextProg: TextView
    private lateinit var osdNextTime: TextView

    // 右侧控制面板
    private lateinit var sideMenuPanel: LinearLayout
    private lateinit var sideNetInfo: TextView
    private lateinit var sideCastInfo: TextView
    private lateinit var btnSwitchLine: TextView
    private lateinit var btnNetMode: TextView
    private lateinit var btnSubtitle: TextView
    private lateinit var btnAutoBoot: TextView
    private lateinit var btnOverlayPerm: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private var dlnaReceiver: DlnaReceiver? = null

    private var categories: List<CategoryBucket> = emptyList()
    private var selectedCategoryIdx = 0
    private var displayedChannels: List<TvChannel> = emptyList()
    private var regionBuckets: List<RegionBucket> = emptyList()
    private var selectedRegionIdx = 0
    private var overseasFilteredChannels: List<TvChannel> = emptyList()

    private var playingChannelKey: String = ""
    private var focusedChannelKey: String = ""
    private var selectedEpgDayOffset = 0
    private var playingLineIdx = 0
    private var currentPlayingUrl: String = ""
    private var playGeneration = 0L
    private var currentNetMode = NetMode.AUTO
    private var subtitlesEnabled = true
    private var epgScheduleMap: Map<String, List<EpgProgram>> = emptyMap()

    private var isCastingMode = false
    private var pausedForVod = false
    private var pausedByLifecycle = false
    private var autoLaunchOnBoot = true
    private var bootWakeTimestampMs = 0L
    private var bootReclaimCount = 0
    private var lastBackPressedMs = 0L
    // 播放卡顿看门狗状态：区分首次缓冲与播放中途重缓冲
    private var currentLineReachedReady = false
    private val rebufferTimestampsMs = ArrayDeque<Long>()

    private val prefsName = "minimal_tv_v3"
    private val wakeLaunchRunnable = Runnable { bringSelfToFront("screen_on") }
    private val reclaimFocusRunnable = Runnable { bringSelfToFront("reclaim_focus") }
    private val bufferingStallRunnable = Runnable { handleLineStall("缓冲超时") }
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON || !autoLaunchOnBoot) return
            bootWakeTimestampMs = SystemClock.elapsedRealtime()
            bootReclaimCount = 0
            // STR 待机亮屏后延迟 2000ms 拉回前台，避开原厂桌面抢占显示图层
            uiHandler.removeCallbacks(wakeLaunchRunnable)
            uiHandler.postDelayed(wakeLaunchRunnable, 2_000L)
        }
    }
    private val autoHideDrawerRunnable = Runnable {
        if (drawerRoot.visibility == View.VISIBLE) closeDrawer()
    }
    private val autoHideBottomOsdRunnable = Runnable {
        bottomOsdPanel.visibility = View.GONE
    }
    private val preloadAdjacentRunnable = Runnable {
        preloadAdjacentChannels()
    }
    private val clockRunnable = object : Runnable {
        override fun run() {
            updateClock()
            uiHandler.postDelayed(this, 15_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }

        val prefs = getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        currentNetMode = runCatching {
            NetMode.valueOf(prefs.getString("net_mode", NetMode.AUTO.name) ?: NetMode.AUTO.name)
        }.getOrDefault(NetMode.AUTO)
        subtitlesEnabled = prefs.getBoolean("subtitles_enabled", true)
        autoLaunchOnBoot = prefs.getBoolean("auto_launch_on_boot", true)
        if (intent?.getBooleanExtra("from_boot_or_wake", false) == true) {
            bootWakeTimestampMs = SystemClock.elapsedRealtime()
            bootReclaimCount = 0
        }
        playingChannelKey = prefs.getString("last_channel_key", "").orEmpty()
        focusedChannelKey = playingChannelKey

        // 1. 初始化纯内存直连低延迟播放器（适当放宽读超时减少弱网瞬断）
        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(4000)
            .setReadTimeoutMs(8000)
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("ExoPlayer/1.4.1")

        httpMediaSourceFactory = DefaultMediaSourceFactory(httpFactory)
        rtspMediaSourceFactory = RtspMediaSource.Factory()
            .setForceUseRtpTcp(true)
            .setTimeoutMs(3000L)

        player = buildLowLatencyPlayer()
        applySubtitlePreference(player)
        attachMainPlayerListener(player)

        // 2. 构建全屏界面层
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        playerView = PlayerView(this).apply {
            useController = false
            setKeepContentOnPlayerReset(true)
            player = this@MainActivity.player
            setOnClickListener {
                if (sideMenuPanel.visibility == View.VISIBLE) {
                    sideMenuPanel.visibility = View.GONE
                } else if (drawerRoot.visibility == View.VISIBLE) {
                    closeDrawer()
                } else {
                    openDrawer()
                }
            }
        }
        root.addView(playerView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        castBanner = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(22), dp(10), dp(22), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xCC1D4ED8.toInt())
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(20) }
        }
        root.addView(castBanner)

        val topRightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(18)
                rightMargin = dp(18)
            }
        }

        val clockPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(0x99000000.toInt())
            }
            setOnClickListener { toggleSideMenu() }
        }
        clockDateText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.END
        }
        clockTimeText = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.END
        }
        clockPanel.addView(clockDateText)
        clockPanel.addView(clockTimeText)

        statusPill = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFE2E8F0.toInt())
            setPadding(dp(14), dp(6), dp(14), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(6).toFloat()
                setColor(0xAA0F172A.toInt())
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        topRightCol.addView(clockPanel)
        topRightCol.addView(statusPill)
        root.addView(topRightCol)

        drawerRoot = buildLeftDrawer()
        root.addView(drawerRoot)

        bottomOsdPanel = buildBottomOsdPanel()
        root.addView(bottomOsdPanel)

        sideMenuPanel = buildRightSideMenu()
        root.addView(sideMenuPanel)

        setContentView(root)
        uiHandler.post(clockRunnable)

        dlnaReceiver = DlnaReceiver(this, "极简客厅电视", this).also { it.start() }
        // 动态监听亮屏广播以兼容电视 STR 待机唤醒
        registerReceiver(screenOnReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))

        openDrawer()
        loadChannelsAndPlay(forceRefresh = false)
    }

    private fun buildLowLatencyPlayer(): ExoPlayer {
        // 1 秒快开 + 12 秒~30 秒安全缓冲池 + 卡顿后攒够 3.5 秒续播，显著抑制直播碎卡
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(12_000, 30_000, 1_000, 3_500)
            .build()
        return ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build()
    }

    private fun applySubtitlePreference(target: ExoPlayer) {
        val builder = target.trackSelectionParameters.buildUpon()
        if (subtitlesEnabled) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            builder.setPreferredTextLanguages("zh", "zh-CN", "zh-TW", "en")
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        }
        target.trackSelectionParameters = builder.build()
    }

    private val mainPlayerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_READY) {
                uiHandler.removeCallbacks(bufferingStallRunnable)
                currentLineReachedReady = true
                statusPill.visibility = View.GONE
                if (!isCastingMode && currentPlayingUrl.isNotEmpty()) {
                    ChannelRepository.markLineSuccess(playingChannelKey, currentPlayingUrl)
                    // 播放稳定 4 秒后再轻量预热相邻台，避开开播前几秒的带宽高峰
                    uiHandler.removeCallbacks(preloadAdjacentRunnable)
                    uiHandler.postDelayed(preloadAdjacentRunnable, 4000L)
                }
            } else if (state == Player.STATE_BUFFERING && !isCastingMode && !pausedByLifecycle && !pausedForVod) {
                val ch = findPlayingChannel()
                val proto = ch?.lines?.getOrNull(playingLineIdx)?.proto ?: ""
                showCornerStatus("连接 ${ch?.name ?: "频道"} ($proto)...")

                // 单次缓冲超过 6.5 秒自动换线，避免死磕假活/拥堵源
                uiHandler.removeCallbacks(bufferingStallRunnable)
                uiHandler.postDelayed(bufferingStallRunnable, 6_500L)

                // 若播后 30 秒内连续卡顿达到 3 次，判定该源带宽不足，自动切到下一条流畅源
                if (currentLineReachedReady) {
                    val now = SystemClock.elapsedRealtime()
                    rebufferTimestampsMs.addLast(now)
                    while (rebufferTimestampsMs.isNotEmpty() && now - rebufferTimestampsMs.first() > 30_000L) {
                        rebufferTimestampsMs.removeFirst()
                    }
                    if (rebufferTimestampsMs.size >= 3) {
                        handleLineStall("频繁卡顿")
                    }
                }
            } else if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
                uiHandler.removeCallbacks(bufferingStallRunnable)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            uiHandler.removeCallbacks(bufferingStallRunnable)
            if (isCastingMode) {
                showCornerStatus("投屏播放失败，请检查手机网络")
                return
            }
            ChannelRepository.markLineStalled(playingChannelKey, currentPlayingUrl)
            switchToNextHealthyLine(reason = null)
        }
    }

    // 卡顿看门狗触发：仅当该频道存在其他可用备用线路时才自动切线
    private fun handleLineStall(reason: String) {
        if (isCastingMode || pausedByLifecycle || pausedForVod || isFinishing || isDestroyed) return
        val ch = findPlayingChannel() ?: return
        val hasAnotherLine = ch.lines.indices.any {
            it != playingLineIdx && !ChannelRepository.isLineFailed(ch.lines[it].url)
        }
        if (!hasAnotherLine) return
        ChannelRepository.markLineStalled(playingChannelKey, currentPlayingUrl)
        switchToNextHealthyLine(reason)
    }

    // 统一故障/卡顿切线逻辑：优先在同协议层赛马选出最快可用线路
    private fun switchToNextHealthyLine(reason: String?) {
        val ch = findPlayingChannel() ?: return
        val gen = playGeneration
        val nextIdx = ((playingLineIdx + 1 until ch.lines.size) + (0 until playingLineIdx))
            .firstOrNull { !ChannelRepository.isLineFailed(ch.lines[it].url) }

        if (nextIdx != null) {
            if (!reason.isNullOrEmpty()) {
                showCornerStatus("当前线路$reason，自动切换流畅线路...")
            }
            val nextLine = ch.lines[nextIdx]
            if (nextLine.proto != "RTSP" && ch.lines.size > 1) {
                thread {
                    val fastestIdx = ChannelRepository.probeFastestHttpLineIndex(ch, nextIdx)
                    runOnUiThread {
                        if (playGeneration != gen || isCastingMode) return@runOnUiThread
                        playingLineIdx = fastestIdx
                        playUrl(ch.lines[playingLineIdx].url)
                        refreshDrawerListsOnly()
                    }
                }
            } else {
                playingLineIdx = nextIdx
                playUrl(nextLine.url)
                refreshDrawerListsOnly()
            }
        } else {
            showCornerStatus("${ch.name} 暂无可用线路，请按上下键换台")
        }
    }

    private fun attachMainPlayerListener(target: ExoPlayer) {
        target.removeListener(mainPlayerListener)
        target.addListener(mainPlayerListener)
    }

    private fun activePlaybackChannelList(): List<TvChannel> {
        val base = if (isOverseasCategory()) overseasFilteredChannels else displayedChannels
        return base.filter { it.actionType == "STREAM" }
    }

    private fun preloadAdjacentChannels() {
        val list = activePlaybackChannelList()
        if (isCastingMode || list.size < 2) return
        val curIdx = list.indexOfFirst { it.key == playingChannelKey }
        if (curIdx < 0) return

        val prevCh = list[(curIdx - 1 + list.size) % list.size]
        val nextCh = list[(curIdx + 1) % list.size]
        thread {
            ChannelRepository.warmUpSingleChannelLine(nextCh)
            if (prevCh.key != nextCh.key) {
                ChannelRepository.warmUpSingleChannelLine(prevCh)
            }
        }
    }

    private fun isOverseasCategory(): Boolean {
        val name = categories.getOrNull(selectedCategoryIdx)?.name.orEmpty()
        return name == "海外综艺" || name == "海外频道"
    }

    private fun isMovieBoxCategory(): Boolean {
        return categories.getOrNull(selectedCategoryIdx)?.name == "影视仓"
    }

    private fun buildLeftDrawer(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xEB0A101D.toInt(), 0xCC111C2E.toInt())
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START
            )
        }

        // 第 1 列：分类列表
        val catCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(14), dp(6), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(148), LinearLayout.LayoutParams.MATCH_PARENT)
        }
        val catHeader = TextView(this).apply {
            text = "📺 频道列表"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(6), dp(4), dp(4), dp(12))
        }
        categoryListView = ListView(this).apply {
            divider = null
            dividerHeight = dp(4)
            isVerticalScrollBarEnabled = false
            setOnItemClickListener { _, _, position, _ ->
                if (categories.getOrNull(position)?.name == "影视仓") {
                    openInternalVod(siteIdx = 0, openSearch = false)
                } else {
                    selectCategory(position)
                }
                scheduleDrawerAutoHide()
            }
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (selectedCategoryIdx != pos) selectCategory(pos)
                    scheduleDrawerAutoHide()
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            })
        }
        catCol.addView(catHeader)
        catCol.addView(categoryListView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val divider1 = View(this).apply {
            setBackgroundColor(0x22FFFFFF)
            layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        // 第 2 列：国内为频道列表 / 海外为国家地区列表
        col2Container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(12), dp(8), dp(12))
            layoutParams = LinearLayout.LayoutParams(dp(272), LinearLayout.LayoutParams.MATCH_PARENT)
        }
        col2ListView = ListView(this).apply {
            divider = null
            dividerHeight = dp(5)
            isVerticalScrollBarEnabled = false
            setOnItemClickListener { _, _, position, _ ->
                if (isOverseasCategory()) {
                    selectRegion(position)
                } else if (position in displayedChannels.indices) {
                    val ch = displayedChannels[position]
                    focusedChannelKey = ch.key
                    playChannel(ch, ChannelRepository.pickBestAvailableLineIndex(ch))
                    updateCol3DomesticEpg(ch)
                }
                scheduleDrawerAutoHide()
            }
            setOnItemSelectedListener(object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                    if (isOverseasCategory()) {
                        if (selectedRegionIdx != pos) selectRegion(pos)
                    } else if (pos in displayedChannels.indices) {
                        val ch = displayedChannels[pos]
                        focusedChannelKey = ch.key
                        updateCol3DomesticEpg(ch)
                    }
                    scheduleDrawerAutoHide()
                }
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            })
        }
        col2Container.addView(col2ListView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT
        ))

        divider2 = View(this).apply {
            setBackgroundColor(0x22FFFFFF)
            layoutParams = LinearLayout.LayoutParams(dp(1), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        // 第 3 列：国内为今天/明天节目单 / 海外为所选国家下的频道列表
        col3Container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(12))
            setBackgroundColor(0x33070B14)
            layoutParams = LinearLayout.LayoutParams(dp(276), LinearLayout.LayoutParams.MATCH_PARENT)
        }

        dayTabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val todayStr = SimpleDateFormat("MM-dd", Locale.CHINA).format(Date())
        epgTabToday = TextView(this).apply {
            text = "今天  $todayStr"
            textSize = 15f
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(dp(8), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
            setOnClickListener { switchEpgDay(0) }
        }
        epgTabTomorrow = TextView(this).apply {
            text = "明天"
            textSize = 15f
            gravity = Gravity.CENTER
            isFocusable = true
            setPadding(dp(8), dp(10), dp(8), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { switchEpgDay(1) }
        }
        dayTabRow.addView(epgTabToday)
        dayTabRow.addView(epgTabTomorrow)

        overseasColHeader = TextView(this).apply {
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            visibility = View.GONE
            setPadding(dp(6), dp(4), dp(6), dp(10))
        }

        col3ListView = ListView(this).apply {
            divider = null
            dividerHeight = dp(5)
            isVerticalScrollBarEnabled = false
            setOnItemClickListener { _, _, position, _ ->
                if (isOverseasCategory() && position in overseasFilteredChannels.indices) {
                    val ch = overseasFilteredChannels[position]
                    focusedChannelKey = ch.key
                    playChannel(ch, ChannelRepository.pickBestAvailableLineIndex(ch))
                    scheduleDrawerAutoHide()
                }
            }
        }

        col3Container.addView(dayTabRow)
        col3Container.addView(overseasColHeader)
        col3Container.addView(col3ListView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        container.addView(catCol)
        container.addView(divider1)
        container.addView(col2Container)
        container.addView(divider2)
        container.addView(col3Container)

        updateEpgDayTabsUi()
        return container
    }

    private fun buildBottomOsdPanel(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xD90E1B33.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            layoutParams = FrameLayout.LayoutParams(dp(740), dp(112), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(26)
            }
        }

        val leftBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply { setColor(0xE6081020.toInt()) }
            layoutParams = LinearLayout.LayoutParams(dp(166), LinearLayout.LayoutParams.MATCH_PARENT)
        }
        val brandTag = TextView(this).apply {
            text = "极简电视"
            textSize = 11f
            setTextColor(0xFF60A5FA.toInt())
            gravity = Gravity.CENTER
        }
        osdChannelNum = TextView(this).apply {
            textSize = 30f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        osdChannelName = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFE2E8F0.toInt())
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        osdClockNow = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFF94A3B8.toInt())
            gravity = Gravity.CENTER
        }
        leftBox.addView(brandTag)
        leftBox.addView(osdChannelNum)
        leftBox.addView(osdChannelName)
        leftBox.addView(osdClockNow)

        val rightBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        osdCurProg = TextView(this).apply {
            textSize = 19f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        osdCurTime = TextView(this).apply {
            textSize = 15f
            setTextColor(0xFFE2E8F0.toInt())
            setPadding(dp(12), 0, 0, 0)
        }
        row1.addView(osdCurProg)
        row1.addView(osdCurTime)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(8))
        }
        osdNextProg = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFCBD5E1.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        osdNextTime = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFCBD5E1.toInt())
            setPadding(dp(12), 0, 0, 0)
        }
        row2.addView(osdNextProg)
        row2.addView(osdNextTime)

        val row3 = TextView(this).apply {
            text = "OK 频道导航      ▲▼ 换台      菜单 设置与投屏"
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
        }

        rightBox.addView(row1)
        rightBox.addView(row2)
        rightBox.addView(row3)

        outer.addView(leftBox)
        outer.addView(rightBox)
        return outer
    }

    private fun showBottomOsd(ch: TvChannel) {
        if (drawerRoot.visibility == View.VISIBLE || isCastingMode) return
        val list = activePlaybackChannelList()
        val idxInList = list.indexOfFirst { it.key == ch.key }
        val numStr = String.format(Locale.US, "%03d", (if (idxInList >= 0) idxInList else 0) + 1)
        osdChannelNum.text = numStr
        osdChannelName.text = ch.name
        osdClockNow.text = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date())

        val nowMs = System.currentTimeMillis()
        val programs = epgScheduleMap[ch.key].orEmpty()
        val curIdx = programs.indexOfFirst { nowMs >= it.startMs && nowMs < it.stopMs }
        val nextIdx = when {
            curIdx >= 0 && curIdx + 1 < programs.size -> curIdx + 1
            curIdx < 0 -> programs.indexOfFirst { it.startMs > nowMs }
            else -> -1
        }

        if (curIdx >= 0) {
            val cur = programs[curIdx]
            osdCurProg.text = "ılıl  ${cur.title}"
            osdCurTime.text = "${cur.startTime}-${cur.stopTime}"
        } else {
            osdCurProg.text = "ılıl  ${ch.name} 直播中"
            osdCurTime.text = if (ch.region.isNotEmpty()) ch.region else "线路 ${playingLineIdx + 1}/${ch.lines.size}"
        }

        if (nextIdx >= 0) {
            val nxt = programs[nextIdx]
            osdNextProg.text = "下一个节目：${nxt.title}"
            osdNextTime.text = "${nxt.startTime}-${nxt.stopTime}"
        } else {
            osdNextProg.text = if (ch.region.isNotEmpty()) "地区：${ch.region} (${ch.category})" else "下一个节目：暂无预报"
            osdNextTime.text = ""
        }

        bottomOsdPanel.visibility = View.VISIBLE
        uiHandler.removeCallbacks(autoHideBottomOsdRunnable)
        uiHandler.postDelayed(autoHideBottomOsdRunnable, 4500L)
    }

    private fun switchEpgDay(dayOffset: Int) {
        selectedEpgDayOffset = dayOffset
        updateEpgDayTabsUi()
        findFocusedOrPlayingChannel()?.let { updateCol3DomesticEpg(it) }
        scheduleDrawerAutoHide()
    }

    private fun updateEpgDayTabsUi() {
        val activeBg = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(0xFF06B6D4.toInt())
        }
        val inactiveBg = GradientDrawable().apply {
            cornerRadius = dp(6).toFloat()
            setColor(0x1EFFFFFF)
        }
        epgTabToday.background = if (selectedEpgDayOffset == 0) activeBg else inactiveBg
        epgTabToday.typeface = if (selectedEpgDayOffset == 0) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        epgTabToday.setTextColor(if (selectedEpgDayOffset == 0) Color.WHITE else 0xFFCBD5E1.toInt())

        epgTabTomorrow.background = if (selectedEpgDayOffset == 1) activeBg else inactiveBg
        epgTabTomorrow.typeface = if (selectedEpgDayOffset == 1) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        epgTabTomorrow.setTextColor(if (selectedEpgDayOffset == 1) Color.WHITE else 0xFFCBD5E1.toInt())
    }

    private fun updateCol3DomesticEpg(ch: TvChannel) {
        if (isOverseasCategory() || isMovieBoxCategory()) return
        val allPrograms = epgScheduleMap[ch.key].orEmpty()
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStart = cal.timeInMillis
        val tomorrowStart = todayStart + 24 * 3600 * 1000L
        val tomorrowEnd = todayStart + 48 * 3600 * 1000L

        val dayPrograms = if (selectedEpgDayOffset == 0) {
            allPrograms.filter { it.stopMs > todayStart && it.startMs < tomorrowStart }
        } else {
            allPrograms.filter { it.startMs >= tomorrowStart && it.startMs < tomorrowEnd }
        }

        if (dayPrograms.isEmpty()) {
            col3ListView.adapter = object : ArrayAdapter<String>(this, 0, listOf("暂无该频道节目预报")) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    return TextView(this@MainActivity).apply {
                        text = getItem(position)
                        textSize = 14f
                        setTextColor(0xFF94A3B8.toInt())
                        setPadding(dp(8), dp(24), dp(8), dp(8))
                    }
                }
            }
            return
        }

        val nowMs = System.currentTimeMillis()
        val curIdx = if (selectedEpgDayOffset == 0) {
            dayPrograms.indexOfFirst { nowMs >= it.startMs && nowMs < it.stopMs }
        } else -1

        col3ListView.adapter = object : ArrayAdapter<EpgProgram>(this, 0, dayPrograms) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val p = dayPrograms[position]
                val isCurrent = position == curIdx
                val isPast = p.stopMs <= nowMs

                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(6).toFloat()
                        setColor(if (isCurrent) 0x3338BDF8 else Color.TRANSPARENT)
                    }
                }

                val titleTv = TextView(this@MainActivity).apply {
                    text = p.title
                    textSize = 15f
                    typeface = if (isCurrent) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(when {
                        isCurrent -> Color.WHITE
                        isPast -> 0xFF64748B.toInt()
                        else -> 0xFFF1F5F9.toInt()
                    })
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                val subLine = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(3), 0, 0)
                }
                val timeTv = TextView(this@MainActivity).apply {
                    text = "${p.startTime}-${p.stopTime}"
                    textSize = 12f
                    setTextColor(if (isCurrent) 0xFFE2E8F0.toInt() else if (isPast) 0xFF64748B.toInt() else 0xFF94A3B8.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val statusTv = TextView(this@MainActivity).apply {
                    text = when {
                        isCurrent -> "▶ 正在播放"
                        isPast -> "已播"
                        else -> "未开始"
                    }
                    textSize = 12f
                    setTextColor(when {
                        isCurrent -> Color.WHITE
                        isPast -> 0xFF64748B.toInt()
                        else -> 0xFFCBD5E1.toInt()
                    })
                }
                subLine.addView(timeTv)
                subLine.addView(statusTv)

                row.addView(titleTv)
                row.addView(subLine)
                return row
            }
        }

        if (selectedEpgDayOffset == 0 && curIdx >= 0) {
            col3ListView.post { col3ListView.setSelection(curIdx) }
        } else {
            col3ListView.post { col3ListView.setSelection(0) }
        }
    }

    private fun buildRightSideMenu(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xEB0F172A.toInt())
            setPadding(dp(22), dp(26), dp(22), dp(24))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(336), FrameLayout.LayoutParams.MATCH_PARENT, Gravity.END)
        }

        val title = TextView(this).apply {
            text = "极简设置与投屏"
            textSize = 21f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, dp(14))
        }
        sideNetInfo = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 0, 0, dp(8))
        }
        sideCastInfo = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFF60A5FA.toInt())
            setPadding(0, 0, 0, dp(16))
        }

        btnSwitchLine = createSideButton("切换当前频道线路") { switchNextLine() }
        btnNetMode = createSideButton("网络模式：自动") { cycleNetMode() }
        btnSubtitle = createSideButton("流内嵌字幕：开（优先中文）") { toggleSubtitles() }
        btnAutoBoot = createSideButton("开机/唤醒自动进入：开") { toggleAutoBoot() }
        btnOverlayPerm = createSideButton("授予唤醒置顶权限") { requestOverlayPermission() }
        val btnTvBox = createSideButton("打开内置影视仓点播（免插件）") {
            sideMenuPanel.visibility = View.GONE
            openInternalVod()
        }
        val btnRefresh = createSideButton("刷新频道与节目单") {
            sideMenuPanel.visibility = View.GONE
            loadChannelsAndPlay(forceRefresh = true)
        }
        val btnOtherApps = createSideButton("打开其他已装应用") {
            sideMenuPanel.visibility = View.GONE
            showOtherAppsDialog()
        }
        val btnSysSettings = createSideButton("系统网络与设置") { openSystemSettings() }
        val btnCloseMenu = createSideButton("返回观看电视") { sideMenuPanel.visibility = View.GONE }

        panel.addView(title)
        panel.addView(sideNetInfo)
        panel.addView(sideCastInfo)
        panel.addView(btnSwitchLine)
        panel.addView(btnNetMode)
        panel.addView(btnSubtitle)
        panel.addView(btnAutoBoot)
        panel.addView(btnOverlayPerm)
        panel.addView(btnTvBox)
        panel.addView(btnRefresh)
        panel.addView(btnOtherApps)
        panel.addView(btnSysSettings)
        panel.addView(btnCloseMenu)
        return panel
    }

    private fun createSideButton(label: String, onClick: () -> Unit): TextView {
        val normalBg = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xFF1E293B.toInt())
        }
        val focusBg = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xFF2563EB.toInt())
            setStroke(dp(2), Color.WHITE)
        }
        return TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(11), dp(16), dp(11))
            isFocusable = true
            isFocusableInTouchMode = true
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) focusBg else normalBg
            }
            setOnClickListener { onClick() }
        }
    }

    private fun loadChannelsAndPlay(forceRefresh: Boolean) {
        showCornerStatus("正在加载直播频道列表...")
        thread {
            val baseLoaded = ChannelRepository.loadCategories(this, currentNetMode, forceRefresh)
            runOnUiThread {
                categories = baseLoaded
                val firstValidCat = categories.indexOfFirst { it.name == "全部" }.takeIf { it >= 0 } ?: 0
                selectedCategoryIdx = firstValidCat
                bindCategoryAdapter()
                selectCategory(selectedCategoryIdx)

                val allChannels = categories.firstOrNull()?.channels.orEmpty()
                if (allChannels.isNotEmpty()) {
                    val target = allChannels.firstOrNull { it.key == playingChannelKey } ?: allChannels.first()
                    if (!isCastingMode) {
                        playChannel(target, ChannelRepository.pickBestAvailableLineIndex(target))
                    }
                    updateCol3DomesticEpg(target)
                } else {
                    showCornerStatus("未获取到可用直播源，请检查网络")
                }
            }

            val allChannels = baseLoaded.firstOrNull()?.channels.orEmpty()
            if (allChannels.isNotEmpty() && currentNetMode != NetMode.CHENGDU_TELECOM) {
                thread { ChannelRepository.warmUpTopChannels(allChannels, 20) }
            }

            // 异步合入：影视仓、海外综艺、海外频道
            thread {
                val movieBox = ChannelRepository.loadMovieBoxChannels(this, forceRefresh)
                val (overseasVariety, overseasChannels) = ChannelRepository.loadOverseasBuckets(this, forceRefresh)
                val merged = ChannelRepository.mergeExtraBuckets(baseLoaded, movieBox, overseasVariety, overseasChannels)
                runOnUiThread {
                    val curCatName = categories.getOrNull(selectedCategoryIdx)?.name ?: "全部"
                    categories = merged
                    selectedCategoryIdx = categories.indexOfFirst { it.name == curCatName }.takeIf { it >= 0 } ?: 0
                    bindCategoryAdapter()
                    refreshSelectedCategoryContent()
                }
            }

            val schedule = ChannelRepository.loadTodayEpgSchedule()
            if (schedule.isNotEmpty()) {
                runOnUiThread {
                    epgScheduleMap = schedule
                    if (!isOverseasCategory() && !isMovieBoxCategory()) {
                        refreshCol2DomesticChannels()
                        findFocusedOrPlayingChannel()?.let { updateCol3DomesticEpg(it) }
                    }
                }
            }
        }
    }

    private fun bindCategoryAdapter() {
        categoryListView.adapter = object : ArrayAdapter<CategoryBucket>(this, 0, categories) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val bucket = categories[position]
                val isSelected = position == selectedCategoryIdx

                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(8), dp(9), dp(6), dp(9))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        if (isSelected) {
                            setColor(0x442563EB)
                            setStroke(dp(1), 0xFF60A5FA.toInt())
                        } else {
                            setColor(Color.TRANSPARENT)
                        }
                    }
                }

                val nameTv = TextView(this@MainActivity).apply {
                    text = "${bucket.icon} ${bucket.name}"
                    textSize = 14f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (isSelected) Color.WHITE else 0xFFCBD5E1.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val countTv = TextView(this@MainActivity).apply {
                    text = if (bucket.name == "影视仓") "点播" else bucket.channels.size.toString()
                    textSize = 11f
                    setTextColor(0xFFFBBF24.toInt())
                    setPadding(dp(5), dp(1), dp(5), dp(1))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(6).toFloat()
                        setColor(0x2AFBBF24)
                    }
                }

                row.addView(nameTv)
                row.addView(countTv)
                return row
            }
        }
    }

    private fun selectCategory(idx: Int) {
        if (idx !in categories.indices) return
        selectedCategoryIdx = idx
        (categoryListView.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
        refreshSelectedCategoryContent()
    }

    // 根据当前所选分类动态切换三列形态
    private fun refreshSelectedCategoryContent() {
        displayedChannels = categories.getOrNull(selectedCategoryIdx)?.channels.orEmpty()
        when {
            isOverseasCategory() -> {
                // 海外分类：第 2 列国家/地区(168dp) + 第 3 列频道列表(340dp)，彻底隐藏今天/明天预告
                col2Container.layoutParams = (col2Container.layoutParams as LinearLayout.LayoutParams).apply { width = dp(168) }
                divider2.visibility = View.VISIBLE
                col3Container.visibility = View.VISIBLE
                col3Container.layoutParams = (col3Container.layoutParams as LinearLayout.LayoutParams).apply { width = dp(340) }
                dayTabRow.visibility = View.GONE
                overseasColHeader.visibility = View.VISIBLE

                buildRegionBucketsForCurrentCategory()
                selectedRegionIdx = 0
                bindCol2Regions()
                selectRegion(0)
            }
            isMovieBoxCategory() -> {
                // 影视仓：第 2 列列表(340dp)，隐藏第 3 列预告
                col2Container.layoutParams = (col2Container.layoutParams as LinearLayout.LayoutParams).apply { width = dp(340) }
                divider2.visibility = View.GONE
                col3Container.visibility = View.GONE
                refreshCol2DomesticChannels()
            }
            else -> {
                // 国内直播：第 2 列频道(272dp) + 第 3 列今天/明天节目单(276dp)
                col2Container.layoutParams = (col2Container.layoutParams as LinearLayout.LayoutParams).apply { width = dp(272) }
                divider2.visibility = View.VISIBLE
                col3Container.visibility = View.VISIBLE
                col3Container.layoutParams = (col3Container.layoutParams as LinearLayout.LayoutParams).apply { width = dp(276) }
                dayTabRow.visibility = View.VISIBLE
                overseasColHeader.visibility = View.GONE
                refreshCol2DomesticChannels()
                findFocusedOrPlayingChannel()?.let { updateCol3DomesticEpg(it) }
            }
        }
    }

    private fun buildRegionBucketsForCurrentCategory() {
        val grouped = LinkedHashMap<String, MutableList<TvChannel>>()
        for (ch in displayedChannels) {
            val r = ch.region.ifEmpty { "其他国际" }
            grouped.getOrPut(r) { mutableListOf() }.add(ch)
        }
        val order = listOf("香港", "台湾", "韩国", "日本", "新加坡", "英国", "美国", "加拿大", "法国", "德国", "其他国际")
        val list = mutableListOf<RegionBucket>()
        list.add(RegionBucket("全部国家", displayedChannels))
        for (r in order) {
            val items = grouped[r]
            if (!items.isNullOrEmpty()) list.add(RegionBucket(r, items))
        }
        regionBuckets = list
    }

    private fun bindCol2Regions() {
        col2ListView.adapter = object : ArrayAdapter<RegionBucket>(this, 0, regionBuckets) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val rb = regionBuckets[position]
                val isSelected = position == selectedRegionIdx

                val row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(10), dp(8), dp(10))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        if (isSelected) {
                            setColor(0x442563EB)
                            setStroke(dp(1), 0xFF60A5FA.toInt())
                        } else {
                            setColor(0x12FFFFFF)
                        }
                    }
                }

                val nameTv = TextView(this@MainActivity).apply {
                    text = "${regionFlag(rb.name)} ${rb.name}"
                    textSize = 14f
                    typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (isSelected) Color.WHITE else 0xFFE2E8F0.toInt())
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }

                val countTv = TextView(this@MainActivity).apply {
                    text = rb.channels.size.toString()
                    textSize = 11f
                    setTextColor(0xFFFBBF24.toInt())
                    setPadding(dp(5), dp(1), dp(5), dp(1))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(6).toFloat()
                        setColor(0x2AFBBF24)
                    }
                }

                row.addView(nameTv)
                row.addView(countTv)
                return row
            }
        }
    }

    private fun regionFlag(region: String): String {
        return when (region) {
            "全部国家" -> "🌐"
            "香港" -> "🇭🇰"
            "台湾" -> "🇹🇼"
            "韩国" -> "🇰🇷"
            "日本" -> "🇯🇵"
            "新加坡" -> "🇸🇬"
            "英国" -> "🇬🇧"
            "美国" -> "🇺🇸"
            else -> "🏳️"
        }
    }

    private fun selectRegion(idx: Int) {
        if (idx !in regionBuckets.indices) return
        selectedRegionIdx = idx
        val rb = regionBuckets[idx]
        overseasFilteredChannels = rb.channels
        (col2ListView.adapter as? ArrayAdapter<*>)?.notifyDataSetChanged()
        overseasColHeader.text = "${regionFlag(rb.name)} ${rb.name} · ${rb.channels.size} 个频道"
        refreshCol3OverseasChannels()
    }

    private fun refreshCol3OverseasChannels() {
        col3ListView.adapter = buildChannelListAdapter(overseasFilteredChannels, showEpg = false)
    }

    private fun refreshCol2DomesticChannels() {
        col2ListView.adapter = buildChannelListAdapter(displayedChannels, showEpg = true)
    }

    private fun refreshDrawerListsOnly() {
        if (isOverseasCategory()) {
            refreshCol3OverseasChannels()
        } else {
            refreshCol2DomesticChannels()
        }
    }

    private fun buildChannelListAdapter(list: List<TvChannel>, showEpg: Boolean): ArrayAdapter<TvChannel> {
        val nowMs = System.currentTimeMillis()
        return object : ArrayAdapter<TvChannel>(this, 0, list) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val ch = list[position]
                val isPlaying = !isCastingMode && ch.key == playingChannelKey

                val itemBox = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(8).toFloat()
                        if (isPlaying) {
                            setColor(0x3D2563EB)
                            setStroke(dp(1), 0xFF60A5FA.toInt())
                        } else if (ch.actionType == "LAUNCH_TVBOX" || ch.actionType.startsWith("OPEN_VOD_")) {
                            setColor(0x2A7C3AED)
                            setStroke(dp(1), 0x66A78BFA)
                        } else {
                            setColor(0x14FFFFFF)
                        }
                    }
                }

                val topRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val numBadge = TextView(this@MainActivity).apply {
                    text = when {
                        ch.actionType == "OPEN_VOD_SEARCH" -> "搜片"
                        ch.actionType.startsWith("OPEN_VOD_SITE_") -> "仓库"
                        ch.actionType == "LAUNCH_TVBOX" -> "APP"
                        else -> String.format(Locale.US, "%03d", position + 1)
                    }
                    textSize = 11f
                    setTextColor(0xFFCBD5E1.toInt())
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(4).toFloat()
                        setColor(0x33FFFFFF)
                    }
                }
                val chName = TextView(this@MainActivity).apply {
                    text = ch.name
                    textSize = 15f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (isPlaying) 0xFF60A5FA.toInt() else Color.WHITE)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(8), 0, dp(6), 0)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                topRow.addView(numBadge)
                topRow.addView(chName)

                if (isPlaying) {
                    val playingPill = TextView(this@MainActivity).apply {
                        text = "播放中"
                        textSize = 10f
                        setTextColor(0xFF93C5FD.toInt())
                        setPadding(dp(5), dp(1), dp(5), dp(1))
                        background = GradientDrawable().apply {
                            cornerRadius = dp(5).toFloat()
                            setColor(0x443B82F6)
                        }
                    }
                    topRow.addView(playingPill)
                }

                val subRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, 0)
                }

                val programs = if (showEpg) epgScheduleMap[ch.key].orEmpty() else emptyList()
                val curProg = programs.firstOrNull { nowMs >= it.startMs && nowMs < it.stopMs }
                val nextProg = if (curProg == null) programs.firstOrNull { it.startMs > nowMs } else null
                val subText = when {
                    ch.actionType == "OPEN_VOD_SEARCH" -> "输入片名/韩综名全网搜片"
                    ch.actionType.startsWith("OPEN_VOD_SITE_") -> "点击直接加载该仓库影视海报列表"
                    ch.actionType == "LAUNCH_TVBOX" -> "点击跳转影视仓 App 搜片点播"
                    !showEpg -> if (ch.region.isNotEmpty()) "${ch.region} · 直播频道" else "海外直播"
                    curProg != null -> curProg.title
                    nextProg != null -> "即将 ${nextProg.startTime} ${nextProg.title}"
                    else -> "线路 ${if (isPlaying) playingLineIdx + 1 else 1}/${ch.lines.size}"
                }

                val epgTv = TextView(this@MainActivity).apply {
                    text = subText
                    textSize = 12f
                    setTextColor(if (isPlaying) 0xFF93C5FD.toInt() else 0xFF94A3B8.toInt())
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val activeLine = if (isPlaying && playingLineIdx in ch.lines.indices) ch.lines[playingLineIdx] else ch.lines.firstOrNull()
                val proto = activeLine?.proto ?: "IPv4"
                val protoTv = TextView(this@MainActivity).apply {
                    text = proto
                    textSize = 10f
                    setTextColor(when (proto) {
                        "APP" -> 0xFFC4B5FD.toInt()
                        "RTSP" -> 0xFFF59E0B.toInt()
                        "IPv6" -> 0xFF34D399.toInt()
                        else -> 0xFF94A3B8.toInt()
                    })
                }
                subRow.addView(epgTv)
                subRow.addView(protoTv)

                itemBox.addView(topRow)
                itemBox.addView(subRow)
                return itemBox
            }
        }
    }

    private fun playChannel(ch: TvChannel, lineIdx: Int) {
        if (ch.actionType == "OPEN_VOD_SEARCH") {
            openInternalVod(siteIdx = 0, openSearch = true)
            return
        }
        if (ch.actionType.startsWith("OPEN_VOD_SITE_")) {
            val siteIdx = ch.actionType.removePrefix("OPEN_VOD_SITE_").toIntOrNull() ?: 0
            openInternalVod(siteIdx = siteIdx, openSearch = false)
            return
        }
        if (ch.actionType == "LAUNCH_TVBOX") {
            launchTvBoxApp()
            return
        }
        if (ch.lines.isEmpty()) return

        playGeneration++
        val gen = playGeneration
        isCastingMode = false
        castBanner.visibility = View.GONE
        playingChannelKey = ch.key
        focusedChannelKey = ch.key
        playingLineIdx = lineIdx.coerceIn(0, ch.lines.lastIndex)

        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString("last_channel_key", playingChannelKey)
            .apply()

        val selectedLine = ch.lines[playingLineIdx]
        showCornerStatus("连接 ${ch.name} (${selectedLine.proto})...")
        showBottomOsd(ch)

        val hasPreferred = ChannelRepository.getPreferredUrl(ch.key) == selectedLine.url
        if (!hasPreferred && selectedLine.proto != "RTSP" && ch.lines.size > 1) {
            thread {
                val fastIdx = ChannelRepository.probeFastestHttpLineIndex(ch, playingLineIdx)
                runOnUiThread {
                    if (playGeneration != gen || isCastingMode) return@runOnUiThread
                    playingLineIdx = fastIdx
                    playUrl(ch.lines[playingLineIdx].url)
                    refreshDrawerListsOnly()
                }
            }
        } else {
            playUrl(selectedLine.url)
            refreshDrawerListsOnly()
        }
    }

    private fun playUrl(url: String) {
        uiHandler.removeCallbacks(bufferingStallRunnable)
        currentLineReachedReady = false
        rebufferTimestampsMs.clear()
        currentPlayingUrl = url
        val mediaItem = MediaItem.fromUri(url)
        val source = if (url.startsWith("rtsp://")) {
            rtspMediaSourceFactory.createMediaSource(mediaItem)
        } else {
            httpMediaSourceFactory.createMediaSource(mediaItem)
        }
        player.setMediaSource(source)
        player.prepare()
        player.play()
    }

    private fun openInternalVod(siteIdx: Int = 0, openSearch: Boolean = false) {
        pausedForVod = true
        runCatching { player.pause() }
        val intent = Intent(this, VodActivity::class.java).apply {
            putExtra("site_idx", siteIdx)
            putExtra("open_search", openSearch)
        }
        startActivity(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.getBooleanExtra("from_boot_or_wake", false) == true) {
            bootWakeTimestampMs = SystemClock.elapsedRealtime()
            bootReclaimCount = 0
        }
        resumeVideoSurface()
    }

    override fun onStop() {
        super.onStop()
        // 退后台或待机黑屏时立即停播并暂停 PlayerView，防止重新亮屏后原厂桌面遮挡造成有声无画面
        pausedByLifecycle = true
        uiHandler.removeCallbacks(preloadAdjacentRunnable)
        uiHandler.removeCallbacks(bufferingStallRunnable)
        runCatching { player.pause() }
        runCatching { playerView.onPause() }
    }

    override fun onResume() {
        super.onResume()
        if (sideMenuPanel.visibility == View.VISIBLE) {
            updateSideMenuTexts()
        }
        resumeVideoSurface()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus || !autoLaunchOnBoot || pausedForVod || isFinishing || isDestroyed) return
        // 开机/唤醒后 6 秒窗口内若被原厂桌面抢走焦点，延迟 1500ms 补拉 1 次回到前台
        val withinWakeWindow = bootWakeTimestampMs > 0L &&
            (SystemClock.elapsedRealtime() - bootWakeTimestampMs) in 0L..6_000L
        if (withinWakeWindow && bootReclaimCount < 1) {
            bootReclaimCount++
            uiHandler.removeCallbacks(reclaimFocusRunnable)
            uiHandler.postDelayed(reclaimFocusRunnable, 1_500L)
        }
    }

    private fun resumeVideoSurface() {
        val wasPaused = pausedForVod || pausedByLifecycle
        pausedForVod = false
        pausedByLifecycle = false

        // 重绑 PlayerView 并调用 onResume，重建底层 SurfaceView 视频渲染图层
        runCatching {
            playerView.onResume()
            playerView.player = null
            playerView.player = player
        }

        if (isCastingMode) {
            if (wasPaused) runCatching { player.play() }
            return
        }
        if (wasPaused && currentPlayingUrl.isNotEmpty()) {
            // 重建当前直播流媒体源，确保唤醒回前台后音画同步恢复
            playUrl(currentPlayingUrl)
        } else if (currentPlayingUrl.isNotEmpty() && player.playbackState == Player.STATE_READY && !player.isPlaying) {
            runCatching { player.play() }
        }
    }

    private fun bringSelfToFront(reason: String) {
        if (isFinishing || isDestroyed) return
        val wakeIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra("from_boot_or_wake", true)
            putExtra("wake_reason", reason)
        }
        runCatching { startActivity(wakeIntent) }
    }

    private fun launchTvBoxApp() {
        val candidates = listOf(
            "com.fongmi.android.tv",
            "com.mygithub0.tvbox0.osdX",
            "com.github.tvbox.osc",
            "com.tvbox.ysc"
        )
        for (pkg in candidates) {
            val intent = packageManager.getLeanbackLaunchIntentForPackage(pkg)
                ?: packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
        }
        Toast.makeText(this, "尚未安装影视仓 App，可先安装提供的 FongMi 影视 APK", Toast.LENGTH_LONG).show()
    }

    private fun findPlayingChannel(): TvChannel? {
        return categories.flatMap { it.channels }.firstOrNull { it.key == playingChannelKey }
    }

    private fun findFocusedOrPlayingChannel(): TvChannel? {
        return categories.flatMap { it.channels }.firstOrNull { it.key == focusedChannelKey } ?: findPlayingChannel()
    }

    private fun switchNextLine() {
        val ch = findPlayingChannel() ?: return
        if (ch.lines.size <= 1) {
            Toast.makeText(this, "${ch.name} 仅有一条可用线路", Toast.LENGTH_SHORT).show()
            return
        }
        playingLineIdx = (playingLineIdx + 1) % ch.lines.size
        playUrl(ch.lines[playingLineIdx].url)
        refreshDrawerListsOnly()
        updateSideMenuTexts()
        Toast.makeText(this, "已切换至线路 ${playingLineIdx + 1}/${ch.lines.size} (${ch.lines[playingLineIdx].proto})", Toast.LENGTH_SHORT).show()
    }

    private fun cycleNetMode() {
        currentNetMode = when (currentNetMode) {
            NetMode.AUTO -> NetMode.CHENGDU_TELECOM
            NetMode.CHENGDU_TELECOM -> NetMode.IPV6_ONLY
            NetMode.IPV6_ONLY -> NetMode.IPV4_ONLY
            NetMode.IPV4_ONLY -> NetMode.AUTO
        }
        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putString("net_mode", currentNetMode.name)
            .apply()
        updateSideMenuTexts()
        sideMenuPanel.visibility = View.GONE
        loadChannelsAndPlay(forceRefresh = true)
    }

    private fun toggleSubtitles() {
        subtitlesEnabled = !subtitlesEnabled
        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("subtitles_enabled", subtitlesEnabled)
            .apply()
        applySubtitlePreference(player)
        updateSideMenuTexts()
        Toast.makeText(this, if (subtitlesEnabled) "已开启流内嵌字幕（优先中文）" else "已关闭内嵌字幕", Toast.LENGTH_SHORT).show()
    }

    private fun toggleAutoBoot() {
        autoLaunchOnBoot = !autoLaunchOnBoot
        getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("auto_launch_on_boot", autoLaunchOnBoot)
            .apply()
        updateSideMenuTexts()
        Toast.makeText(this, if (autoLaunchOnBoot) "已开启开机/唤醒自动进入" else "已关闭开机/唤醒自动进入", Toast.LENGTH_SHORT).show()
    }

    private fun hasOverlayPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    private fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Toast.makeText(this, "当前系统版本无需单独开启唤醒置顶权限", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = Uri.parse("package:$packageName")
        val targetIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(targetIntent)
            Toast.makeText(this, "请打开「极简电视」的显示在其他应用上层开关", Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            openSystemSettings()
            Toast.makeText(this, "请前往系统设置-应用权限开启悬浮窗/置顶权限", Toast.LENGTH_LONG).show()
        }
    }

    private fun toggleSideMenu() {
        if (sideMenuPanel.visibility == View.VISIBLE) {
            sideMenuPanel.visibility = View.GONE
        } else {
            closeDrawer()
            bottomOsdPanel.visibility = View.GONE
            updateSideMenuTexts()
            sideMenuPanel.visibility = View.VISIBLE
            btnSwitchLine.requestFocus()
        }
    }

    private fun updateSideMenuTexts() {
        val (hasV6, v6Desc) = ChannelRepository.detectIpv6Summary(this, allowSocketProbe = false)
        sideNetInfo.text = if (hasV6) {
            "网络状态：已检测到公网 IPv6（$v6Desc）"
        } else {
            "网络状态：无公网 IPv6（当前走 IPv4 稳定源）"
        }
        // 异步执行内核 IPv6 路由复核，避免部分盒子隐藏网卡导致首屏误判
        if (!hasV6) {
            thread {
                val (probedOk, probedDesc) = ChannelRepository.detectIpv6Summary(this, allowSocketProbe = true)
                if (probedOk) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            sideNetInfo.text = "网络状态：已检测到公网 IPv6（$probedDesc）"
                        }
                    }
                }
            }
        }
        sideCastInfo.text = "手机投屏设备名：极简客厅电视 (${dlnaReceiver?.localIp ?: "0.0.0.0"}:${dlnaReceiver?.httpPort ?: 8200})"
        val ch = findPlayingChannel()
        btnSwitchLine.text = if (ch != null) "切换线路（当前 ${playingLineIdx + 1}/${ch.lines.size} · ${ch.lines[playingLineIdx].proto}）" else "切换当前频道线路"
        btnNetMode.text = when (currentNetMode) {
            NetMode.AUTO -> "网络模式：自动（IPv6优先 / IPv4稳定兜底）"
            NetMode.CHENGDU_TELECOM -> "网络模式：成都电信专网 (RTSP，需IPTV专网)"
            NetMode.IPV6_ONLY -> "网络模式：仅 IPv6 高清源"
            NetMode.IPV4_ONLY -> "网络模式：仅 IPv4 兼容源"
        }
        btnSubtitle.text = if (subtitlesEnabled) "流内嵌字幕：开（优先中文）" else "流内嵌字幕：关"
        btnAutoBoot.text = if (autoLaunchOnBoot) "开机/唤醒自动进入：开" else "开机/唤醒自动进入：关"
        btnOverlayPerm.text = if (hasOverlayPermission()) "唤醒置顶权限：已开启" else "授予唤醒置顶权限（去开启）"
    }

    private fun openDrawer() {
        sideMenuPanel.visibility = View.GONE
        bottomOsdPanel.visibility = View.GONE
        drawerRoot.visibility = View.VISIBLE
        if (isOverseasCategory()) {
            col3ListView.requestFocus()
        } else {
            findFocusedOrPlayingChannel()?.let { updateCol3DomesticEpg(it) }
            col2ListView.requestFocus()
        }
        scheduleDrawerAutoHide()
    }

    private fun closeDrawer() {
        drawerRoot.visibility = View.GONE
        uiHandler.removeCallbacks(autoHideDrawerRunnable)
    }

    private fun scheduleDrawerAutoHide(delayMs: Long = 8000L) {
        uiHandler.removeCallbacks(autoHideDrawerRunnable)
        uiHandler.postDelayed(autoHideDrawerRunnable, delayMs)
    }

    private fun showCornerStatus(msg: String) {
        statusPill.text = msg
        statusPill.visibility = View.VISIBLE
    }

    private fun showOtherAppsDialog() {
        val pm = packageManager
        val appMap = LinkedHashMap<String, Pair<String, Intent>>()
        val queries = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        )
        for (q in queries) {
            for (info in pm.queryIntentActivities(q, PackageManager.MATCH_ALL)) {
                val pkg = info.activityInfo.packageName
                if (pkg == packageName || pkg == "com.tcl.cyberui" || appMap.containsKey(pkg)) continue
                val launch = pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg) ?: continue
                appMap[pkg] = info.loadLabel(pm).toString().ifBlank { pkg } to launch
            }
        }
        val items = appMap.values.sortedBy { it.first }
        if (items.isEmpty()) {
            Toast.makeText(this, "未发现其他可打开应用", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("打开其他应用")
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                startActivity(Intent(items[which].second).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openSystemSettings() {
        try {
            startActivity(Intent().apply {
                component = ComponentName("com.tcl.settings", "com.tcl.settings.ui.MainActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun updateClock() {
        val now = Date()
        clockDateText.text = SimpleDateFormat("yyyy年MM月dd日", Locale.CHINA).format(now)
        clockTimeText.text = SimpleDateFormat("EEEE HH:mm", Locale.CHINA).format(now)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (drawerRoot.visibility == View.VISIBLE) {
            scheduleDrawerAutoHide()
        }

        if (sideMenuPanel.visibility == View.VISIBLE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
                sideMenuPanel.visibility = View.GONE
                return true
            }
            return super.onKeyDown(keyCode, event)
        }

        if (isCastingMode && keyCode == KeyEvent.KEYCODE_BACK) {
            onCastStop()
            return true
        }

        if (drawerRoot.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    closeDrawer()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    when {
                        col3ListView.hasFocus() || epgTabToday.hasFocus() || epgTabTomorrow.hasFocus() -> {
                            col2ListView.requestFocus()
                            return true
                        }
                        col2ListView.hasFocus() -> {
                            categoryListView.requestFocus()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    when {
                        categoryListView.hasFocus() -> {
                            col2ListView.requestFocus()
                            return true
                        }
                        col2ListView.hasFocus() -> {
                            if (isOverseasCategory()) {
                                col3ListView.requestFocus()
                                return true
                            } else if (!isMovieBoxCategory()) {
                                epgTabToday.requestFocus()
                                return true
                            }
                        }
                        epgTabToday.hasFocus() -> {
                            switchEpgDay(1)
                            epgTabTomorrow.requestFocus()
                            return true
                        }
                    }
                }
                KeyEvent.KEYCODE_MENU -> {
                    toggleSideMenu()
                    return true
                }
            }
            return super.onKeyDown(keyCode, event)
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> {
                switchChannelOffset(-1)
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                switchChannelOffset(1)
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT -> {
                openDrawer()
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MENU -> {
                toggleSideMenu()
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                val now = System.currentTimeMillis()
                if (now - lastBackPressedMs < 2000L) {
                    finish()
                } else {
                    lastBackPressedMs = now
                    Toast.makeText(this, "再按一次返回键退出极简电视", Toast.LENGTH_SHORT).show()
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun switchChannelOffset(delta: Int) {
        val streamChannels = activePlaybackChannelList()
        if (streamChannels.isEmpty()) return
        val curIdx = streamChannels.indexOfFirst { it.key == playingChannelKey }
        val nextIdx = if (curIdx < 0) 0 else (curIdx + delta + streamChannels.size) % streamChannels.size
        val target = streamChannels[nextIdx]
        playChannel(target, ChannelRepository.pickBestAvailableLineIndex(target))
    }

    // ================= 内置 DLNA 投屏回调 =================
    override fun onCastPlayUrl(url: String) {
        runOnUiThread {
            isCastingMode = true
            closeDrawer()
            bottomOsdPanel.visibility = View.GONE
            sideMenuPanel.visibility = View.GONE
            castBanner.text = "手机投屏播放中 · 按返回键回到电视直播"
            castBanner.visibility = View.VISIBLE
            showCornerStatus("正在加载手机投屏...")
            playUrl(url)
        }
    }

    override fun onCastResume() {
        runOnUiThread { player.play() }
    }

    override fun onCastPause() {
        runOnUiThread { player.pause() }
    }

    override fun onCastStop() {
        runOnUiThread {
            if (!isCastingMode) return@runOnUiThread
            isCastingMode = false
            castBanner.visibility = View.GONE
            val ch = findPlayingChannel()
            if (ch != null) playChannel(ch, playingLineIdx)
        }
    }

    override fun onCastSeek(positionMs: Long) {
        runOnUiThread { player.seekTo(positionMs) }
    }

    override fun getCastTransportState(): String {
        var state = "STOPPED"
        val lock = Object()
        runOnUiThread {
            state = when {
                player.isPlaying -> "PLAYING"
                player.playbackState == Player.STATE_READY -> "PAUSED_PLAYBACK"
                else -> "STOPPED"
            }
            synchronized(lock) { lock.notifyAll() }
        }
        synchronized(lock) { runCatching { lock.wait(300) } }
        return state
    }

    override fun getCastPositionMs(): Long {
        var pos = 0L
        val lock = Object()
        runOnUiThread {
            pos = player.currentPosition.coerceAtLeast(0L)
            synchronized(lock) { lock.notifyAll() }
        }
        synchronized(lock) { runCatching { lock.wait(300) } }
        return pos
    }

    override fun getCastDurationMs(): Long {
        var dur = 0L
        val lock = Object()
        runOnUiThread {
            dur = player.duration.coerceAtLeast(0L)
            synchronized(lock) { lock.notifyAll() }
        }
        synchronized(lock) { runCatching { lock.wait(300) } }
        return dur
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(screenOnReceiver) }
        uiHandler.removeCallbacksAndMessages(null)
        dlnaReceiver?.stop()
        runCatching { player.release() }
    }
}
