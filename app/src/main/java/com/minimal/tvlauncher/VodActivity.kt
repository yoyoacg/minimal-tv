package com.minimal.tvlauncher

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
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
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.concurrent.thread

@OptIn(UnstableApi::class)
class VodActivity : Activity() {

    private lateinit var browseContainer: LinearLayout
    private lateinit var playerContainer: FrameLayout
    private lateinit var btnSitePicker: TextView
    private lateinit var btnSearch: TextView
    private lateinit var categoryBar: LinearLayout
    private lateinit var statusBanner: TextView
    private lateinit var gridContainer: LinearLayout
    private lateinit var gridScrollView: ScrollView

    private lateinit var vodPlayer: ExoPlayer
    private lateinit var vodPlayerView: PlayerView
    private lateinit var vodOsdPanel: LinearLayout
    private lateinit var vodOsdTitle: TextView
    private lateinit var vodOsdTime: TextView
    private lateinit var vodProgressBar: ProgressBar
    private lateinit var vodLoadingText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val posterCache = object : LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private var currentSiteIdx = 0
    private var categories: List<VodCategory> = emptyList()
    private var selectedTypeId = 0
    private var currentKeyword = ""
    private var currentPage = 1
    private val videos = mutableListOf<VodItem>()

    private var playingVod: VodItem? = null
    private var playingEpisodes: List<VodEpisode> = emptyList()
    private var playingEpisodeIdx = 0

    private val hideOsdRunnable = Runnable { vodOsdPanel.visibility = View.GONE }
    private val progressUpdateRunnable = object : Runnable {
        override fun run() {
            if (playerContainer.visibility == View.VISIBLE && vodOsdPanel.visibility == View.VISIBLE) {
                updateOsdProgress()
                uiHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        currentSiteIdx = intent.getIntExtra("site_idx", 0).coerceIn(0, VodRepository.sites.lastIndex)
        val openSearchOnStart = intent.getBooleanExtra("open_search", false)

        // 初始化点播播放器（600ms 低延迟起播 + 优先中文字幕）
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1500, 15000, 600, 1000)
            .build()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(4500)
            .setReadTimeoutMs(8000)
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("ExoPlayer/1.4.1")

        vodPlayer = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()
        vodPlayer.trackSelectionParameters = vodPlayer.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setPreferredTextLanguages("zh", "zh-CN", "zh-TW", "en")
            .build()

        vodPlayer.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> vodLoadingText.visibility = View.GONE
                    Player.STATE_BUFFERING -> {
                        vodLoadingText.text = "正在缓冲..."
                        vodLoadingText.visibility = View.VISIBLE
                    }
                    Player.STATE_ENDED -> {
                        // 当前集播完自动连播下一集
                        if (playingEpisodeIdx + 1 < playingEpisodes.size) {
                            playEpisode(playingEpisodeIdx + 1)
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                vodLoadingText.text = "该线路暂时不可用，请按菜单键切换或换源站"
                vodLoadingText.visibility = View.VISIBLE
            }
        })

        val root = FrameLayout(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#0B0F1A"), Color.parseColor("#111827"))
            )
        }

        // 1. 浏览态容器
        browseContainer = buildBrowseContainer()
        root.addView(browseContainer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        // 2. 全屏点播播放容器（默认隐藏）
        playerContainer = buildPlayerContainer()
        root.addView(playerContainer, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        setContentView(root)
        loadSiteData(resetVideos = true)
        if (openSearchOnStart) {
            uiHandler.post { showSearchDialog() }
        }
    }

    private fun buildBrowseContainer(): LinearLayout {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(40), dp(24), dp(40), dp(18))
        }

        // 顶部栏：标题 + 源站切换 + 搜片 + 返回直播
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val title = TextView(this).apply {
            text = "🎞 内置影视仓 · 免插件直连点播"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        btnSitePicker = createTopPill("源：${VodRepository.sites[currentSiteIdx].name} ▾") {
            showSitePickerDialog()
        }
        btnSearch = createTopPill("🔍 搜片 / 综艺") {
            showSearchDialog()
        }
        val btnBackLive = createTopPill("返回电视直播") {
            finish()
        }

        topBar.addView(title)
        topBar.addView(btnSitePicker)
        topBar.addView(btnSearch)
        topBar.addView(btnBackLive)
        container.addView(topBar)

        // 横向分类栏
        val catScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        categoryBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        catScroll.addView(categoryBar)
        container.addView(catScroll)

        // 状态提示条
        statusBanner = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFF93C5FD.toInt())
            setPadding(0, 0, 0, dp(8))
            visibility = View.GONE
        }
        container.addView(statusBanner)

        // 4 列海报网格
        gridScrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        gridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(6), dp(4), dp(18))
        }
        gridScrollView.addView(gridContainer)
        container.addView(gridScrollView)

        return container
    }

    private fun buildPlayerContainer(): FrameLayout {
        val frame = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }

        vodPlayerView = PlayerView(this).apply {
            useController = false
            player = vodPlayer
            setOnClickListener {
                if (vodOsdPanel.visibility == View.VISIBLE) {
                    vodOsdPanel.visibility = View.GONE
                } else {
                    showVodOsd()
                }
            }
        }
        frame.addView(vodPlayerView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))

        vodLoadingText = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            setPadding(dp(24), dp(12), dp(24), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0xB3000000.toInt())
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }
        frame.addView(vodLoadingText)

        // 底部点播进度条浮层
        vodOsdPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(14), dp(24), dp(14))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(0xD90E1B33.toInt())
            }
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(740), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(24)
            }
        }

        val infoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        vodOsdTitle = TextView(this).apply {
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        vodOsdTime = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFFE2E8F0.toInt())
        }
        infoRow.addView(vodOsdTitle)
        infoRow.addView(vodOsdTime)

        vodProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(6)
            ).apply { bottomMargin = dp(8) }
        }

        val hint = TextView(this).apply {
            text = "确定键 暂停/播放 · 左右键 快进/退15秒 · 上下/菜单键 选集 · 返回键 回列表"
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
        }

        vodOsdPanel.addView(infoRow)
        vodOsdPanel.addView(vodProgressBar)
        vodOsdPanel.addView(hint)
        frame.addView(vodOsdPanel)

        return frame
    }

    private fun createTopPill(label: String, onClick: () -> Unit): TextView {
        val normalBg = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(0xFF1E293B.toInt())
            setStroke(dp(1), 0xFF334155.toInt())
        }
        val focusBg = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(0xFF2563EB.toInt())
            setStroke(dp(2), Color.WHITE)
        }
        return TextView(this).apply {
            text = label
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            isFocusable = true
            isFocusableInTouchMode = true
            background = normalBg
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(10) }
            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) focusBg else normalBg
            }
            setOnClickListener { onClick() }
        }
    }

    private fun loadSiteData(resetVideos: Boolean) {
        val site = VodRepository.sites[currentSiteIdx]
        btnSitePicker.text = "源：${site.name} ▾"
        statusBanner.text = "正在加载 ${site.name} 片单..."
        statusBanner.visibility = View.VISIBLE

        if (resetVideos) {
            selectedTypeId = 0
            currentKeyword = ""
            currentPage = 1
            videos.clear()
            gridContainer.removeAllViews()
        }

        thread {
            val cats = VodRepository.fetchCategories(site)
            val list = VodRepository.fetchVideos(site, selectedTypeId, currentKeyword, currentPage)
            runOnUiThread {
                categories = cats
                renderCategoryBar()
                if (list.isNotEmpty()) {
                    videos.addAll(list)
                    statusBanner.visibility = if (currentKeyword.isNotBlank()) View.VISIBLE else View.GONE
                    if (currentKeyword.isNotBlank()) {
                        statusBanner.text = "搜索「$currentKeyword」共找到 ${videos.size} 条结果（可点击顶部切换其他源站）"
                    }
                    renderVideoGrid(focusFirst = currentPage == 1)
                } else {
                    statusBanner.text = "当前条件下未找到影片，可尝试切换顶部其他源站"
                    statusBanner.visibility = View.VISIBLE
                    renderVideoGrid(focusFirst = false)
                }
            }
        }
    }

    private fun loadMoreVideos() {
        val site = VodRepository.sites[currentSiteIdx]
        currentPage++
        statusBanner.text = "正在加载第 $currentPage 页..."
        statusBanner.visibility = View.VISIBLE
        thread {
            val list = VodRepository.fetchVideos(site, selectedTypeId, currentKeyword, currentPage)
            runOnUiThread {
                statusBanner.visibility = View.GONE
                if (list.isNotEmpty()) {
                    videos.addAll(list)
                    renderVideoGrid(focusFirst = false)
                } else {
                    Toast.makeText(this, "没有更多影片了", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderCategoryBar() {
        categoryBar.removeAllViews()
        for (cat in categories) {
            val isSelected = currentKeyword.isBlank() && cat.id == selectedTypeId
            val normalBg = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(if (isSelected) 0xFF2563EB.toInt() else 0x1EFFFFFF)
            }
            val focusBg = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xFF06B6D4.toInt())
                setStroke(dp(2), Color.WHITE)
            }
            val pill = TextView(this).apply {
                text = cat.name
                textSize = 14f
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(Color.WHITE)
                setPadding(dp(16), dp(7), dp(16), dp(7))
                isFocusable = true
                isFocusableInTouchMode = true
                background = normalBg
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
                onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                    v.background = if (hasFocus) focusBg else normalBg
                }
                setOnClickListener {
                    selectedTypeId = cat.id
                    currentKeyword = ""
                    currentPage = 1
                    videos.clear()
                    renderCategoryBar()
                    loadVideosOnly()
                }
            }
            categoryBar.addView(pill)
        }
    }

    private fun loadVideosOnly() {
        val site = VodRepository.sites[currentSiteIdx]
        statusBanner.text = "正在加载..."
        statusBanner.visibility = View.VISIBLE
        thread {
            val list = VodRepository.fetchVideos(site, selectedTypeId, currentKeyword, currentPage)
            runOnUiThread {
                videos.clear()
                videos.addAll(list)
                statusBanner.visibility = if (currentKeyword.isNotBlank()) View.VISIBLE else View.GONE
                if (currentKeyword.isNotBlank()) {
                    statusBanner.text = "搜索「$currentKeyword」共找到 ${videos.size} 条结果"
                }
                renderVideoGrid(focusFirst = true)
            }
        }
    }

    private fun renderVideoGrid(focusFirst: Boolean) {
        gridContainer.removeAllViews()
        if (videos.isEmpty()) return

        val cols = 4
        var firstCard: View? = null
        var i = 0
        while (i < videos.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(18) }
            }
            for (c in 0 until cols) {
                val idx = i + c
                val isLast = c == cols - 1
                if (idx < videos.size) {
                    val card = createVodCard(videos[idx], isLast)
                    if (firstCard == null) firstCard = card
                    row.addView(card)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f).apply {
                            if (!isLast) rightMargin = dp(16)
                        }
                    })
                }
            }
            gridContainer.addView(row)
            i += cols
        }

        // 末尾增加“加载下一页”按钮
        val nextBtnNormal = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xFF1E293B.toInt())
        }
        val nextBtnFocus = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(0xFF2563EB.toInt())
            setStroke(dp(2), Color.WHITE)
        }
        val nextBtn = TextView(this).apply {
            text = "加载下一页（当前第 $currentPage 页）"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
            isFocusable = true
            isFocusableInTouchMode = true
            background = nextBtnNormal
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                v.background = if (hasFocus) nextBtnFocus else nextBtnNormal
            }
            setOnClickListener { loadMoreVideos() }
        }
        gridContainer.addView(nextBtn)

        if (focusFirst) {
            firstCard?.post { firstCard?.requestFocus() }
        }
    }

    private fun createVodCard(item: VodItem, isLastCol: Boolean): LinearLayout {
        val normalBg = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xFF1E293B.toInt())
            setStroke(dp(1), 0xFF2D3748.toInt())
        }
        val focusBg = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(0xFF273449.toInt())
            setStroke(dp(3), Color.WHITE)
        }

        val posterFrame = FrameLayout(this).apply {
            background = normalBg
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(210)
            )
        }

        val posterImg = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF0F172A.toInt())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        posterFrame.addView(posterImg)
        loadPosterAsync(item.picUrl, posterImg)

        if (item.remarks.isNotBlank()) {
            val badge = TextView(this).apply {
                text = item.remarks
                textSize = 11f
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(8), dp(3), dp(8), dp(3))
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(0xCC0F172A.toInt())
                }
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply {
                    topMargin = dp(8)
                    rightMargin = dp(8)
                }
            }
            posterFrame.addView(badge)
        }

        val titleTv = TextView(this).apply {
            text = item.name
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), dp(8), dp(4), dp(2))
        }

        val subTv = TextView(this).apply {
            text = "${item.typeName} ${item.year}".trim().ifEmpty { "共 ${item.episodes.size} 集" }
            textSize = 12f
            setTextColor(0xFF94A3B8.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), 0, dp(4), 0)
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (!isLastCol) rightMargin = dp(16)
            }
            addView(posterFrame)
            addView(titleTv)
            addView(subTv)

            onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                posterFrame.background = if (hasFocus) focusBg else normalBg
                val scale = if (hasFocus) 1.05f else 1.0f
                v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            }
            setOnClickListener { openVodOrEpisodes(item) }
        }
    }

    private fun loadPosterAsync(url: String, target: ImageView) {
        if (url.isBlank()) return
        val cached = posterCache.get(url)
        if (cached != null) {
            target.setImageBitmap(cached)
            return
        }
        target.tag = url
        thread {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
                val bmp = conn.inputStream.use { BitmapFactory.decodeStream(it, null, opts) }
                if (bmp != null) {
                    posterCache.put(url, bmp)
                    runOnUiThread {
                        if (target.tag == url) target.setImageBitmap(bmp)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun openVodOrEpisodes(item: VodItem) {
        if (item.episodes.size == 1) {
            startVodPlayback(item, item.episodes, 0)
        } else {
            showEpisodesDialog(item, item.episodes)
        }
    }

    private fun showEpisodesDialog(item: VodItem, eps: List<VodEpisode>) {
        // 综艺或超 15 集的剧集默认倒序展示最新期数在最前
        val displayList = if (item.typeName.contains("综艺") || eps.size > 15) eps.reversed() else eps
        val titles = displayList.map { it.title }.toTypedArray()

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("${item.name}（共 ${eps.size} 集）")
            .setItems(titles) { _, which ->
                startVodPlayback(item, displayList, which)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startVodPlayback(item: VodItem, episodes: List<VodEpisode>, episodeIdx: Int) {
        playingVod = item
        playingEpisodes = episodes
        playerContainer.visibility = View.VISIBLE
        playEpisode(episodeIdx)
    }

    private fun playEpisode(idx: Int) {
        if (idx !in playingEpisodes.indices) return
        playingEpisodeIdx = idx
        val ep = playingEpisodes[idx]
        vodLoadingText.text = "正在加载 ${playingVod?.name} · ${ep.title}..."
        vodLoadingText.visibility = View.VISIBLE

        vodPlayer.setMediaItem(MediaItem.fromUri(ep.url))
        vodPlayer.prepare()
        vodPlayer.play()
        showVodOsd()
    }

    private fun showVodOsd() {
        val vod = playingVod ?: return
        val ep = playingEpisodes.getOrNull(playingEpisodeIdx) ?: return
        vodOsdTitle.text = "${vod.name} · ${ep.title}"
        updateOsdProgress()
        vodOsdPanel.visibility = View.VISIBLE
        uiHandler.removeCallbacks(hideOsdRunnable)
        uiHandler.removeCallbacks(progressUpdateRunnable)
        uiHandler.postDelayed(hideOsdRunnable, 4500L)
        uiHandler.postDelayed(progressUpdateRunnable, 1000L)
    }

    private fun updateOsdProgress() {
        val pos = vodPlayer.currentPosition.coerceAtLeast(0L)
        val dur = vodPlayer.duration.coerceAtLeast(0L)
        vodOsdTime.text = "${formatTime(pos)} / ${formatTime(dur)}"
        vodProgressBar.progress = if (dur > 0) ((pos * 1000L) / dur).toInt() else 0
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).toInt()
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun showSitePickerDialog() {
        val names = VodRepository.sites.map { it.name }.toTypedArray()
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("选择点播源站")
            .setSingleChoiceItems(names, currentSiteIdx) { dialog, which ->
                dialog.dismiss()
                currentSiteIdx = which
                loadSiteData(resetVideos = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSearchDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        val input = EditText(this).apply {
            hint = "输入片名或综艺名称（如 Running Man）"
            setText(currentKeyword)
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF94A3B8.toInt())
        }
        val quickLabel = TextView(this).apply {
            text = "热门搜索（点击直接搜）："
            textSize = 13f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, dp(12), 0, dp(6))
        }
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        box.addView(input)
        box.addView(quickLabel)
        box.addView(quickRow)

        val dialog = AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("全网搜片 / 海外熟肉综艺")
            .setView(box)
            .setPositiveButton("搜索") { _, _ ->
                val kw = input.text.toString().trim()
                if (kw.isNotEmpty()) {
                    currentKeyword = kw
                    currentPage = 1
                    renderCategoryBar()
                    loadVideosOnly()
                }
            }
            .setNegativeButton("取消", null)
            .create()

        for (hot in listOf("Running Man", "新西游记", "地狱厨房", "现在拨打")) {
            val tag = TextView(this).apply {
                text = hot
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(0xFF2563EB.toInt())
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
                setOnClickListener {
                    dialog.dismiss()
                    currentKeyword = hot
                    currentPage = 1
                    renderCategoryBar()
                    loadVideosOnly()
                }
            }
            quickRow.addView(tag)
        }
        dialog.show()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (playerContainer.visibility == View.VISIBLE) {
            when (keyCode) {
                KeyEvent.KEYCODE_BACK -> {
                    vodPlayer.stop()
                    playerContainer.visibility = View.GONE
                    uiHandler.removeCallbacks(hideOsdRunnable)
                    uiHandler.removeCallbacks(progressUpdateRunnable)
                    return true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if (vodPlayer.isPlaying) vodPlayer.pause() else vodPlayer.play()
                    showVodOsd()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    vodPlayer.seekTo((vodPlayer.currentPosition - 15_000L).coerceAtLeast(0L))
                    showVodOsd()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val dur = vodPlayer.duration.coerceAtLeast(0L)
                    val target = vodPlayer.currentPosition + 15_000L
                    vodPlayer.seekTo(if (dur > 0) target.coerceAtMost(dur) else target)
                    showVodOsd()
                    return true
                }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    val vod = playingVod
                    if (vod != null && playingEpisodes.size > 1) {
                        showEpisodesDialog(vod, playingEpisodes)
                    } else {
                        showVodOsd()
                    }
                    return true
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        uiHandler.removeCallbacksAndMessages(null)
        runCatching { vodPlayer.release() }
    }
}
