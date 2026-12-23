package com.minimal.tvlauncher

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

// 单条播放线路（proto 取值："RTSP" / "IPv6" / "IPv4"）
data class StreamLine(
    val url: String,
    val proto: String
)

// 单条 EPG 节目单条目
data class EpgProgram(
    val startMs: Long,
    val stopMs: Long,
    val startTime: String,
    val stopTime: String,
    val title: String
)

// 归并后的电视频道模型
data class TvChannel(
    val key: String,
    val name: String,
    val category: String,
    val lines: MutableList<StreamLine> = mutableListOf(),
    val actionType: String = "STREAM",
    val region: String = ""
)

// 左侧分类项模型
data class CategoryBucket(
    val name: String,
    val icon: String,
    val channels: List<TvChannel>
)

// 网络协议偏好（4 档）
enum class NetMode {
    AUTO,
    CHENGDU_TELECOM,
    IPV6_ONLY,
    IPV4_ONLY
}

object ChannelRepository {

    // 成都电信官方单播源（RTSP 直连）
    private const val CHENGDU_TELECOM_SOURCE = "https://iptv.zsdc.eu.org/home/iptv.m3u8"

    // 国内高速 IPv6 直播源
    private val ipv6Sources = listOf(
        "https://raw.githubusercontent.com/fanmingming/live/main/tv/m3u/ipv6.m3u",
        "https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv6/result.m3u",
        "https://raw.githubusercontent.com/suxuang/myIPTV/main/ipv6.m3u"
    )

    // 双栈混合优质源（含大量运营商直连字面 IPv6 与多路 CDN 线路，按真实协议自动归类）
    private val mixedQualitySources = listOf(
        "https://raw.githubusercontent.com/BigBigGrandG/IPTV-URL/release/Gather.m3u"
    )

    // 国内正规 CDN IPv4 兜底源
    private val ipv4Sources = listOf(
        "https://live.zbds.top/tv/iptv4.m3u",
        "https://freetv.us.ci/live.m3u",
        "https://raw.githubusercontent.com/BurningC4/Chinese-IPTV/master/TV-IPV4.m3u",
        "https://raw.githubusercontent.com/Guovin/iptv-api/gd/output/ipv4/result.m3u",
        "https://raw.githubusercontent.com/YanG-1989/m3u/main/Gather.m3u"
    )

    // EPG 优先使用成都电信配套 Gzip 节目单，失败再降级至通用源
    private const val EPG_GZ_URL = "https://epg.zsdc.eu.org/t.xml.gz"
    private const val EPG_FALLBACK_URL = "https://epg.112114.xyz/pp.xml"
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1000L

    // 运行期坏源黑名单与好源记忆表
    private val failedUrls = ConcurrentHashMap.newKeySet<String>()
    private val preferredUrlByChannel = ConcurrentHashMap<String, String>()

    fun markLineFailed(url: String) {
        if (url.isNotEmpty()) failedUrls.add(url)
    }

    // 播放中确认某线路持续卡顿：拉黑并清除其好源记忆，防止再次切回
    fun markLineStalled(channelKey: String, url: String) {
        if (url.isNotEmpty()) {
            failedUrls.add(url)
            if (channelKey.isNotEmpty() && preferredUrlByChannel[channelKey] == url) {
                preferredUrlByChannel.remove(channelKey)
            }
        }
    }

    fun markLineSuccess(channelKey: String, url: String) {
        if (channelKey.isNotEmpty() && url.isNotEmpty()) {
            failedUrls.remove(url)
            preferredUrlByChannel[channelKey] = url
        }
    }

    fun isLineFailed(url: String): Boolean = failedUrls.contains(url)

    fun getPreferredUrl(channelKey: String): String? = preferredUrlByChannel[channelKey]

    // 挑选最佳可用线路索引：优先已记住的成功线路，其次跳过黑名单线路
    fun pickBestAvailableLineIndex(ch: TvChannel): Int {
        if (ch.lines.isEmpty()) return 0
        val pref = preferredUrlByChannel[ch.key]
        if (pref != null) {
            val prefIdx = ch.lines.indexOfFirst { it.url == pref && !failedUrls.contains(it.url) }
            if (prefIdx >= 0) return prefIdx
        }
        val firstHealthy = ch.lines.indexOfFirst { !failedUrls.contains(it.url) }
        return if (firstHealthy >= 0) firstHealthy else 0
    }

    // 探测单条 HTTP 线路是否可达：放行 2xx 与带 Location 的 3xx 跨协议跳转，并过滤返回 HTML 报错页的假活源
    private fun probeHttpLineReachable(url: String, timeoutMs: Int = 3500): Boolean {
        val conn = runCatching {
            (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "ExoPlayer/1.4.1")
            }
        }.getOrNull() ?: return false
        return try {
            val code = conn.responseCode
            val isRedirect = code in listOf(301, 302, 303, 307, 308) && !conn.getHeaderField("Location").isNullOrBlank()
            if (isRedirect) return true
            if (code !in 200..299) return false
            val ct = conn.contentType.orEmpty().lowercase(Locale.US)
            if (ct.contains("text/html")) return false
            // 仅对 m3u8/文本索引快速读首段字节，排除空包或 HTML 错误页；TS 字节流直接放行避免额外耗时
            val lowerUrl = url.lowercase(Locale.US)
            if (lowerUrl.contains(".m3u8") || ct.contains("mpegurl") || ct.contains("text/")) {
                val buf = ByteArray(256)
                val n = conn.inputStream.read(buf)
                if (n <= 0) return false
                val head = String(buf, 0, n, Charsets.UTF_8).trimStart().lowercase(Locale.US)
                if (head.startsWith("<!doctype") || head.startsWith("<html")) return false
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    // 对一组候选线路并发赛马探测，返回最先可达的线路索引；全部失败返回 -1
    private fun raceHttpCandidates(ch: TvChannel, candidates: List<Pair<Int, String>>): Int {
        if (candidates.isEmpty()) return -1
        if (candidates.size == 1) {
            val (idx, url) = candidates[0]
            return if (probeHttpLineReachable(url, 3500)) {
                markLineSuccess(ch.key, url)
                idx
            } else {
                markLineFailed(url)
                -1
            }
        }

        val pool = Executors.newFixedThreadPool(candidates.size)
        val completion = ExecutorCompletionService<Int>(pool)
        try {
            for ((idx, url) in candidates) {
                completion.submit {
                    if (probeHttpLineReachable(url, 3500)) {
                        markLineSuccess(ch.key, url)
                        idx
                    } else {
                        markLineFailed(url)
                        -1
                    }
                }
            }
            val deadline = System.currentTimeMillis() + 3800L
            repeat(candidates.size) {
                val remain = (deadline - System.currentTimeMillis()).coerceAtLeast(50L)
                val future = completion.poll(remain, TimeUnit.MILLISECONDS) ?: return@repeat
                val res = runCatching { future.get() }.getOrDefault(-1)
                if (res >= 0) return res
            }
        } catch (_: Exception) {
        } finally {
            pool.shutdownNow()
        }
        return -1
    }

    // 按协议分层赛马探测：只要还有未失败的 IPv6 线路，先仅在 IPv6 中竞速，全部不可达才降级 IPv4
    fun probeFastestHttpLineIndex(ch: TvChannel, startIdx: Int): Int {
        val remaining = mutableListOf<Pair<Int, StreamLine>>()
        for (i in startIdx until ch.lines.size) {
            val line = ch.lines[i]
            if (!line.url.startsWith("rtsp://") && !failedUrls.contains(line.url)) {
                remaining.add(i to line)
            }
        }
        if (remaining.isEmpty()) return startIdx.coerceIn(0, (ch.lines.size - 1).coerceAtLeast(0))

        val ipv6Candidates = remaining.filter { it.second.proto == "IPv6" }.take(4).map { it.first to it.second.url }
        if (ipv6Candidates.isNotEmpty()) {
            val v6Winner = raceHttpCandidates(ch, ipv6Candidates)
            if (v6Winner >= 0) return v6Winner
            // 若该频道还有未测过的 IPv6 线路，先交给 ExoPlayer 真实尝试，不急于切到 IPv4
            val nextUntriedV6 = remaining.firstOrNull { it.second.proto == "IPv6" && !failedUrls.contains(it.second.url) }
            if (nextUntriedV6 != null) return nextUntriedV6.first
        }

        val fallbackCandidates = remaining.filter { it.second.proto != "IPv6" }.take(4).map { it.first to it.second.url }
        if (fallbackCandidates.isNotEmpty()) {
            val v4Winner = raceHttpCandidates(ch, fallbackCandidates)
            if (v4Winner >= 0) return v4Winner
            return fallbackCandidates.first().first
        }
        return remaining.first().first
    }

    // 后台静默预热前 N 个热门频道的线路，优先探测 IPv6 并放行 302 跳转，避免误拉黑 IPv6 源
    fun warmUpTopChannels(channels: List<TvChannel>, limit: Int = 20) {
        val targets = channels.take(limit)
        val pool = Executors.newFixedThreadPool(4)
        try {
            for (ch in targets) {
                if (preferredUrlByChannel.containsKey(ch.key)) continue
                pool.submit {
                    val v6Lines = ch.lines.filter { it.proto == "IPv6" && !failedUrls.contains(it.url) }.take(3)
                    val httpLines = if (v6Lines.isNotEmpty()) {
                        v6Lines
                    } else {
                        ch.lines.filter { !it.url.startsWith("rtsp://") && !failedUrls.contains(it.url) }.take(3)
                    }
                    for (line in httpLines) {
                        if (probeHttpLineReachable(line.url, 3200)) {
                            markLineSuccess(ch.key, line.url)
                            break
                        } else {
                            markLineFailed(line.url)
                        }
                    }
                }
            }
            pool.shutdown()
            pool.awaitTermination(15, TimeUnit.SECONDS)
        } catch (_: Exception) {
            pool.shutdownNow()
        }
    }

    // 后台最近一次路由探测命中的 IPv6 出口地址缓存（供 UI 线程零阻塞展示）
    @Volatile
    private var lastProbedIpv6Desc: String? = null

    // 判断是否为全球单播 IPv6 地址（2000::/3，例如电信 240e::、联通 2408::、移动 2409::）
    private fun isGlobalUnicastIpv6(addr: Inet6Address): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress || addr.isMulticastAddress || addr.isAnyLocalAddress) {
            return false
        }
        val firstByte = addr.address[0].toInt() and 0xFF
        return (firstByte and 0xE0) == 0x20
    }

    // 判断是否为 ULA 内网 IPv6 地址（fc00::/7，如路由器开启 NAT66 下发的 fd00::/8）
    private fun isUlaIpv6(addr: Inet6Address): Boolean {
        val firstByte = addr.address[0].toInt() and 0xFE
        return firstByte == 0xFC
    }

    // 格式化 IPv6 简短展示（去掉 %eth0 作用域后缀）
    private fun shortIpv6(addr: Inet6Address): String {
        val raw = (addr.hostAddress ?: "").substringBefore('%')
        return if (raw.length > 22) raw.take(19) + "..." else raw
    }

    // 三级公网 IPv6 检测：优先 ConnectivityManager.LinkProperties，其次逐网卡容错扫描，最后内核路由表探测
    fun detectIpv6Summary(context: Context? = null, allowSocketProbe: Boolean = false): Pair<Boolean, String> {
        // 1. Android 官方 ConnectivityManager 检测（不受 Android 11+ NetworkInterface SELinux 限制）
        if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                if (cm != null) {
                    val networks = buildList {
                        cm.activeNetwork?.let { add(it) }
                        @Suppress("DEPRECATION")
                        cm.allNetworks.forEach { if (!contains(it)) add(it) }
                    }
                    var ulaWithDefaultRoute: String? = null
                    for (net in networks) {
                        val lp = cm.getLinkProperties(net) ?: continue
                        val hasDefaultV6Route = lp.routes.any { route ->
                            route.isDefaultRoute && route.destination.address is Inet6Address
                        }
                        for (la in lp.linkAddresses) {
                            val addr = la.address
                            if (addr is Inet6Address) {
                                if (isGlobalUnicastIpv6(addr)) {
                                    val desc = shortIpv6(addr)
                                    lastProbedIpv6Desc = desc
                                    return true to desc
                                }
                                if (ulaWithDefaultRoute == null && isUlaIpv6(addr) && hasDefaultV6Route) {
                                    ulaWithDefaultRoute = "NAT66 ${shortIpv6(addr)}"
                                }
                            }
                        }
                    }
                    if (ulaWithDefaultRoute != null) {
                        lastProbedIpv6Desc = ulaWithDefaultRoute
                        return true to ulaWithDefaultRoute
                    }
                }
            }
        }

        // 2. NetworkInterface 逐网卡容错扫描（单网卡异常不中断遍历）
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val ni = interfaces.nextElement()
                val usable = runCatching { ni.isUp && !ni.isLoopback }.getOrDefault(true)
                if (!usable) continue
                val addrs = runCatching { ni.inetAddresses }.getOrNull() ?: continue
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address && isGlobalUnicastIpv6(addr)) {
                        val desc = shortIpv6(addr)
                        lastProbedIpv6Desc = desc
                        return true to desc
                    }
                }
            }
        }

        // 3. 后台内核路由表探测（UDP connect 仅查路由表、不发包，兼容 NAT66 及隐藏网卡的电视盒子）
        if (allowSocketProbe) {
            val probed = probeKernelIpv6Route()
            lastProbedIpv6Desc = probed
            if (probed != null) return true to probed
        } else {
            lastProbedIpv6Desc?.let { return true to it }
        }

        return false to ""
    }

    // 通过 UDP connect 查询内核是否具备到达公网 IPv6（阿里公共 DNS 2400:3200::1）的默认出口路由
    private fun probeKernelIpv6Route(): String? {
        return runCatching {
            DatagramSocket().use { sock ->
                sock.connect(InetAddress.getByName("2400:3200::1"), 53)
                val local = sock.localAddress
                if (local is Inet6Address &&
                    !local.isLoopbackAddress &&
                    !local.isLinkLocalAddress &&
                    !local.isAnyLocalAddress
                ) {
                    if (isGlobalUnicastIpv6(local)) shortIpv6(local) else "路由可达 ${shortIpv6(local)}"
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    // 检测当前设备是否拥有可用的公网 IPv6 连接能力
    fun hasGlobalIpv6(context: Context? = null, allowSocketProbe: Boolean = false): Boolean {
        return detectIpv6Summary(context, allowSocketProbe).first
    }

    // 加载并分类频道列表（优先使用 6 小时内缓存）
    fun loadCategories(context: Context, netMode: NetMode, forceRefresh: Boolean): List<CategoryBucket> {
        if (forceRefresh) failedUrls.clear()
        val globalV6 = hasGlobalIpv6(context, allowSocketProbe = true)
        val cacheFile = File(context.cacheDir, "m3u_cache_v314_${netMode.name}_$globalV6.txt")
        val rawTexts = mutableListOf<String>()

        val cacheValid = !forceRefresh &&
            cacheFile.exists() &&
            (System.currentTimeMillis() - cacheFile.lastModified() < CACHE_TTL_MS) &&
            cacheFile.length() > 512

        if (cacheValid) {
            rawTexts.add(cacheFile.readText(Charsets.UTF_8))
        } else {
            // 为每个来源标注来源类型，确保纯 IPv6 清单域名源准确归类、混合源按真实协议拆分
            val sourcePairs: List<Pair<String, String>> = when (netMode) {
                NetMode.CHENGDU_TELECOM -> listOf(CHENGDU_TELECOM_SOURCE to "#MINIMAL_SRC_RTSP")
                NetMode.IPV6_ONLY -> ipv6Sources.map { it to "#MINIMAL_SRC_IPV6" } +
                    mixedQualitySources.map { it to "#MINIMAL_SRC_MIXED" }
                NetMode.IPV4_ONLY -> ipv4Sources.map { it to "#MINIMAL_SRC_IPV4" } +
                    mixedQualitySources.map { it to "#MINIMAL_SRC_MIXED" }
                NetMode.AUTO -> if (globalV6) {
                    ipv6Sources.map { it to "#MINIMAL_SRC_IPV6" } +
                        mixedQualitySources.map { it to "#MINIMAL_SRC_MIXED" } +
                        ipv4Sources.take(2).map { it to "#MINIMAL_SRC_IPV4" }
                } else {
                    ipv4Sources.map { it to "#MINIMAL_SRC_IPV4" } +
                        mixedQualitySources.map { it to "#MINIMAL_SRC_MIXED" }
                }
            }
            val merged = StringBuilder()
            for ((url, tag) in sourcePairs) {
                try {
                    val text = fetchText(url, 6000)
                    if (text.contains("#EXTINF")) {
                        val tagged = "$tag\n$text"
                        rawTexts.add(tagged)
                        merged.append(tagged).append("\n")
                    }
                } catch (_: Exception) {
                }
            }
            if (merged.isNotEmpty()) {
                cacheFile.writeText(merged.toString(), Charsets.UTF_8)
            } else if (cacheFile.exists()) {
                rawTexts.add(cacheFile.readText(Charsets.UTF_8))
            }
        }

        val channels = parseAndMergeChannels(rawTexts, netMode, globalV6)
        return buildCategoryBuckets(channels)
    }

    // 优先拉取 Gzip 压缩今日完整节目单，失败自动降级至通用 XMLTV 源
    fun loadTodayEpgSchedule(): Map<String, List<EpgProgram>> {
        val gzResult = tryParseEpgSchedule(EPG_GZ_URL, isGzip = true)
        if (gzResult.isNotEmpty()) return gzResult
        return tryParseEpgSchedule(EPG_FALLBACK_URL, isGzip = false)
    }

    private fun tryParseEpgSchedule(epgUrl: String, isGzip: Boolean): Map<String, List<EpgProgram>> {
        val result = HashMap<String, MutableList<EpgProgram>>()
        return try {
            val conn = (URL(epgUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 10000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val rawStream: InputStream = if (isGzip) GZIPInputStream(conn.inputStream) else conn.inputStream

            // 当天 00:00:00 至次日 02:00:00，兼顾晚间跨零点的“下一节目”预报
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val dayStartMs = cal.timeInMillis
            val dayEndMs = dayStartMs + 48 * 3600 * 1000L

            val fmtWithTz = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
            val fmtNoTz = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            val displayFmt = SimpleDateFormat("HH:mm", Locale.CHINA)

            fun parseEpgTime(raw: String): Long {
                if (raw.isBlank()) return 0L
                return runCatching { fmtWithTz.parse(raw)?.time }.getOrNull()
                    ?: runCatching { fmtNoTz.parse(raw.take(14))?.time }.getOrNull()
                    ?: 0L
            }

            val idToKey = HashMap<String, String>()
            val parser = Xml.newPullParser()
            rawStream.use { stream ->
                parser.setInput(stream, "UTF-8")
                var eventType = parser.eventType
                var curChannelId = ""
                var curProgChannel = ""
                var curStartMs = 0L
                var curStopMs = 0L
                var inChannel = false
                var inProgramme = false

                while (eventType != XmlPullParser.END_DOCUMENT) {
                    when (eventType) {
                        XmlPullParser.START_TAG -> {
                            when (parser.name) {
                                "channel" -> {
                                    inChannel = true
                                    curChannelId = parser.getAttributeValue(null, "id").orEmpty()
                                }
                                "display-name" -> if (inChannel && curChannelId.isNotEmpty()) {
                                    val name = parser.nextText().trim()
                                    if (name.isNotEmpty() && !idToKey.containsKey(curChannelId)) {
                                        idToKey[curChannelId] = normalizeChannelKey(name)
                                    }
                                }
                                "programme" -> {
                                    inProgramme = true
                                    curProgChannel = parser.getAttributeValue(null, "channel").orEmpty()
                                    curStartMs = parseEpgTime(parser.getAttributeValue(null, "start").orEmpty())
                                    curStopMs = parseEpgTime(parser.getAttributeValue(null, "stop").orEmpty())
                                }
                                "title" -> if (inProgramme && curStartMs > 0L && curStopMs > dayStartMs && curStartMs < dayEndMs) {
                                    val title = parser.nextText().trim()
                                    val key = idToKey[curProgChannel] ?: normalizeChannelKey(curProgChannel)
                                    if (key.isNotEmpty() && title.isNotEmpty()) {
                                        val list = result.getOrPut(key) { mutableListOf() }
                                        list.add(
                                            EpgProgram(
                                                startMs = curStartMs,
                                                stopMs = curStopMs,
                                                startTime = displayFmt.format(curStartMs),
                                                stopTime = displayFmt.format(curStopMs),
                                                title = title
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (parser.name == "channel") inChannel = false
                            if (parser.name == "programme") inProgramme = false
                        }
                    }
                    eventType = parser.next()
                }
            }
            for (list in result.values) {
                list.sortBy { it.startMs }
            }
            result
        } catch (_: Exception) {
            result
        }
    }

    private fun parseAndMergeChannels(
        rawTexts: List<String>,
        netMode: NetMode,
        globalV6: Boolean
    ): List<TvChannel> {
        val channelMap = LinkedHashMap<String, TvChannel>()
        val groupPattern = Regex("""group-title="([^"]*)"""")
        val datePattern = Regex("""^\d{4}[-/]\d{2}[-/]\d{2}.*""")
        val literalIpv4Pattern = Regex("""^https?://\d{1,3}(?:\.\d{1,3}){3}(?:[:/]|$)""")

        for (content in rawTexts) {
            var currentName = ""
            var currentGroup = ""
            var fromIpv6List = false

            for (rawLine in content.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line == "#MINIMAL_SRC_IPV6") {
                    fromIpv6List = true
                    continue
                }
                if (line == "#MINIMAL_SRC_IPV4" || line == "#MINIMAL_SRC_RTSP" || line == "#MINIMAL_SRC_MIXED") {
                    fromIpv6List = false
                    continue
                }

                if (line.startsWith("#EXTINF:")) {
                    currentName = line.substringAfterLast(",", "").trim()
                    currentGroup = groupPattern.find(line)?.groupValues?.get(1)?.trim().orEmpty()
                } else if ((line.startsWith("rtsp://") || line.startsWith("http://") || line.startsWith("https://")) && currentName.isNotEmpty()) {
                    val isPlaceholder = currentGroup.contains("更新时间") || datePattern.matches(currentName)
                    val isPrivateLan = isPrivateLanUrl(line)
                    // 彻底剔除教育网 (.edu.cn) 源，避免家庭宽带跨网晚高峰高丢包卡顿
                    val isEduNet = line.lowercase(Locale.US).contains(".edu.cn")
                    val isRtsp = line.startsWith("rtsp://")
                    val isLiteralIpv6 = line.startsWith("http://[") || line.startsWith("https://[")
                    val isLiteralIpv4 = literalIpv4Pattern.containsMatchIn(line)
                    // 字面 IPv6 或来自纯 IPv6 清单的非纯 IPv4 域名源均归为 IPv6 优先线路
                    val isIpv6Url = isLiteralIpv6 || (fromIpv6List && !isRtsp && !isLiteralIpv4)
                    val proto = when {
                        isRtsp -> "RTSP"
                        isIpv6Url -> "IPv6"
                        else -> "IPv4"
                    }

                    val allowed = when (netMode) {
                        NetMode.CHENGDU_TELECOM -> isRtsp
                        NetMode.IPV6_ONLY -> isIpv6Url
                        NetMode.IPV4_ONLY -> !isRtsp && !isLiteralIpv6
                        NetMode.AUTO -> !isRtsp && (if (globalV6) true else !isLiteralIpv6)
                    }

                    if (!isPlaceholder && !isPrivateLan && !isEduNet && allowed) {
                        val key = normalizeChannelKey(currentName)
                        if (key.isNotEmpty()) {
                            val cat = classifyChannel(currentName, currentGroup)
                            val existing = channelMap[key]
                            if (existing == null) {
                                channelMap[key] = TvChannel(
                                    key = key,
                                    name = currentName,
                                    category = cat,
                                    lines = mutableListOf(StreamLine(line, proto))
                                )
                            } else {
                                if (existing.lines.none { it.url == line }) {
                                    existing.lines.add(StreamLine(line, proto))
                                }
                            }
                        }
                    }
                    currentName = ""
                }
            }
        }

        // 线路优先级排序：RTSP -> 运营商直连字面 IPv6 -> 其他 IPv6 域名源 -> 正规 CDN IPv4 源
        fun lineQualityRank(line: StreamLine): Int {
            if (line.proto == "RTSP") return 0
            val lower = line.url.lowercase(Locale.US)
            val isLiteralV6 = lower.startsWith("http://[") || lower.startsWith("https://[")
            return when {
                line.proto == "IPv6" && isLiteralV6 -> 1
                line.proto == "IPv6" -> 2
                else -> 3
            }
        }
        val list = channelMap.values.toList()
        for (ch in list) {
            ch.lines.sortBy { lineQualityRank(it) }
        }

        val catRank = mapOf(
            "央视" to 0, "卫视" to 1, "四川" to 2, "4K" to 3, "影视" to 4,
            "体育" to 5, "儿童" to 6, "纪录" to 7, "地方" to 8, "其他" to 9
        )
        return list.sortedWith(compareBy<TvChannel> { catRank[it.category] ?: 9 }.thenBy { cctvOrder(it.key) })
    }

    // 过滤维护者私有内网地址（如 http://192.168.100.1:4022/...）
    private fun isPrivateLanUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains("://192.168.") ||
            lower.contains("://10.") ||
            lower.contains("://127.") ||
            lower.contains("://localhost")
    }

    private fun buildCategoryBuckets(channels: List<TvChannel>): List<CategoryBucket> {
        val defs = listOf(
            "全部" to "≡",
            "央视" to "📺",
            "卫视" to "📡",
            "影视仓" to "🎞",
            "海外综艺" to "🌍",
            "海外频道" to "🌐",
            "四川" to "🐼",
            "4K" to "✨",
            "影视" to "🎬",
            "体育" to "⚽",
            "儿童" to "🎈",
            "纪录" to "📖",
            "地方" to "🗺",
            "其他" to "📁"
        )
        val buckets = mutableListOf<CategoryBucket>()
        for ((name, icon) in defs) {
            val items = if (name == "全部") channels else channels.filter { it.category == name }
            if (items.isNotEmpty() || name == "全部") {
                buckets.add(CategoryBucket(name, icon, items))
            }
        }
        return buckets
    }

    // 加载“影视仓”分类：仅保留全网搜片与 5 大免插件直连点播仓库入口，不混入直播频道
    fun loadMovieBoxChannels(context: Context, forceRefresh: Boolean): List<TvChannel> {
        val result = mutableListOf<TvChannel>()
        result.add(
            TvChannel(
                key = "__VOD_SEARCH__",
                name = "🔍 全网搜片（韩综 · 综艺 · 电影）",
                category = "影视仓",
                lines = mutableListOf(StreamLine("app://vod/search", "搜片")),
                actionType = "OPEN_VOD_SEARCH"
            )
        )
        VodRepository.sites.forEachIndexed { idx, site ->
            result.add(
                TvChannel(
                    key = "__VOD_SITE_$idx",
                    name = "${site.name}（免插件直连仓库）",
                    category = "影视仓",
                    lines = mutableListOf(StreamLine("app://vod/$idx", "仓库")),
                    actionType = "OPEN_VOD_SITE_$idx"
                )
            )
        }
        return result
    }

    // 异步加载“海外综艺”与“海外频道”两个独立分类（带准确国家/地区字段，不阻塞国内首屏开播）
    fun loadOverseasBuckets(context: Context, forceRefresh: Boolean): Pair<List<TvChannel>, List<TvChannel>> {
        val ttl = 12 * 3600 * 1000L
        val regionSources = listOf(
            "香港" to "https://iptv-org.github.io/iptv/countries/hk.m3u",
            "台湾" to "https://iptv-org.github.io/iptv/countries/tw.m3u",
            "韩国" to "https://iptv-org.github.io/iptv/countries/kr.m3u",
            "日本" to "https://iptv-org.github.io/iptv/countries/jp.m3u",
            "新加坡" to "https://iptv-org.github.io/iptv/countries/sg.m3u",
            "英国" to "https://iptv-org.github.io/iptv/countries/uk.m3u",
            "美国" to "https://iptv-org.github.io/iptv/countries/us.m3u"
        )

        val overseasList = mutableListOf<TvChannel>()
        val varietyList = mutableListOf<TvChannel>()
        val varietySeen = HashSet<String>()

        for ((region, url) in regionSources) {
            val cf = File(context.cacheDir, "m3u_cache_v36_region_${region.hashCode()}.txt")
            val txt = loadCachedOrFetch(cf, url, forceRefresh, ttl)
            if (txt.isNotEmpty()) {
                val cap = if (region == "美国" || region == "英国") 60 else 50
                val parsed = parseSimpleM3u(txt, category = "海外频道", prefix = "", limit = cap, fixedRegion = region)
                overseasList.addAll(parsed)

                // 同时从地区源中挑选综艺/娱乐相关频道补充到“海外综艺”
                val entItems = parseEntertainmentFromRegionM3u(txt, region, limit = 30)
                for (item in entItems) {
                    if (varietySeen.add(item.key)) varietyList.add(item)
                }
            }
        }

        val varietyCache = File(context.cacheDir, "m3u_cache_v36_overseas_variety.txt")
        val varietyText = loadCachedOrFetch(varietyCache, "https://iptv-org.github.io/iptv/categories/entertainment.m3u", forceRefresh, ttl)
        if (varietyText.isNotEmpty()) {
            val parsedEnt = parseSimpleM3u(varietyText, category = "海外综艺", prefix = "", limit = 160, fixedRegion = "")
            for (item in parsedEnt) {
                if (varietySeen.add(item.key)) varietyList.add(item)
            }
        }

        val regionRank = mapOf(
            "香港" to 0, "台湾" to 1, "韩国" to 2, "日本" to 3,
            "新加坡" to 4, "英国" to 5, "美国" to 6, "其他国际" to 9
        )
        val sortedVariety = varietyList.sortedBy { regionRank[it.region] ?: 7 }
        return sortedVariety to overseasList
    }

    // 把异步加载到的“影视仓 / 海外综艺 / 海外频道”合入分类列表，保持标准显示顺序
    fun mergeExtraBuckets(
        base: List<CategoryBucket>,
        movieBox: List<TvChannel>,
        overseasVariety: List<TvChannel>,
        overseasChannels: List<TvChannel>
    ): List<CategoryBucket> {
        val map = LinkedHashMap<String, CategoryBucket>()
        for (b in base) map[b.name] = b
        if (movieBox.isNotEmpty()) map["影视仓"] = CategoryBucket("影视仓", "🎞", movieBox)
        if (overseasVariety.isNotEmpty()) map["海外综艺"] = CategoryBucket("海外综艺", "🌍", overseasVariety)
        if (overseasChannels.isNotEmpty()) map["海外频道"] = CategoryBucket("海外频道", "🌐", overseasChannels)

        val order = listOf("全部", "央视", "卫视", "影视仓", "海外综艺", "海外频道", "四川", "4K", "影视", "体育", "儿童", "纪录", "地方", "其他")
        val merged = mutableListOf<CategoryBucket>()
        for (name in order) {
            map[name]?.let { merged.add(it) }
        }
        return merged
    }

    // 轻量无干扰预热：为主播放稳定 4 秒后的相邻频道锁定最快可用线路（优先 IPv6 并兼容 302 跳转）
    fun warmUpSingleChannelLine(ch: TvChannel) {
        if (ch.actionType != "STREAM" || ch.lines.isEmpty()) return
        if (preferredUrlByChannel.containsKey(ch.key)) return
        val v6Lines = ch.lines.filter { it.proto == "IPv6" && !failedUrls.contains(it.url) }.take(3)
        val httpLines = if (v6Lines.isNotEmpty()) {
            v6Lines
        } else {
            ch.lines.filter { !it.url.startsWith("rtsp://") && !failedUrls.contains(it.url) }.take(3)
        }
        for (line in httpLines) {
            if (probeHttpLineReachable(line.url, 3000)) {
                markLineSuccess(ch.key, line.url)
                break
            } else {
                markLineFailed(line.url)
            }
        }
    }

    private fun loadCachedOrFetch(cacheFile: File, url: String, forceRefresh: Boolean, ttlMs: Long): String {
        val valid = !forceRefresh && cacheFile.exists() && (System.currentTimeMillis() - cacheFile.lastModified() < ttlMs) && cacheFile.length() > 128
        if (valid) return cacheFile.readText(Charsets.UTF_8)
        return try {
            val txt = fetchText(url, 7000)
            if (txt.contains("#EXTINF")) {
                cacheFile.writeText(txt, Charsets.UTF_8)
                txt
            } else if (cacheFile.exists()) cacheFile.readText(Charsets.UTF_8) else ""
        } catch (_: Exception) {
            if (cacheFile.exists()) cacheFile.readText(Charsets.UTF_8) else ""
        }
    }

    private fun parseSimpleM3u(
        content: String,
        category: String,
        prefix: String,
        limit: Int,
        fixedRegion: String = ""
    ): List<TvChannel> {
        val list = mutableListOf<TvChannel>()
        val seen = HashSet<String>()
        val idPattern = Regex("""tvg-id="[^"]*\.([a-zA-Z]{2})(?:@|")""")
        var currentName = ""
        var currentRegion = fixedRegion

        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:")) {
                currentName = line.substringAfterLast(",", "").trim()
                if (fixedRegion.isEmpty()) {
                    val code = idPattern.find(line)?.groupValues?.get(1)?.lowercase(Locale.US).orEmpty()
                    currentRegion = mapCountryCodeToZh(code)
                }
            } else if ((line.startsWith("http://") || line.startsWith("https://")) && currentName.isNotEmpty()) {
                val isV6 = line.startsWith("http://[") || line.startsWith("https://[")
                if (!isV6 && !isPrivateLanUrl(line)) {
                    val displayName = "$prefix$currentName"
                    val key = "${category}_${currentRegion}_${normalizeChannelKey(displayName)}"
                    if (seen.add(key)) {
                        list.add(
                            TvChannel(
                                key = key,
                                name = displayName,
                                category = category,
                                lines = mutableListOf(StreamLine(line, "IPv4")),
                                region = currentRegion
                            )
                        )
                        if (list.size >= limit) break
                    }
                }
                currentName = ""
            }
        }
        return list
    }

    private fun parseEntertainmentFromRegionM3u(content: String, region: String, limit: Int): List<TvChannel> {
        val list = mutableListOf<TvChannel>()
        val seen = HashSet<String>()
        val entKeywords = listOf("entertainment", "comedy", "music", "variety", "kbs", "mbc", "sbs", "tvn", "jtbc", "tvb", "中天", "三立", "东森", "卫视", "综艺")
        var currentName = ""
        var isEnt = false

        for (rawLine in content.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:")) {
                currentName = line.substringAfterLast(",", "").trim()
                val lower = line.lowercase(Locale.ROOT)
                isEnt = entKeywords.any { lower.contains(it) }
            } else if ((line.startsWith("http://") || line.startsWith("https://")) && currentName.isNotEmpty()) {
                val isV6 = line.startsWith("http://[") || line.startsWith("https://[")
                if (isEnt && !isV6 && !isPrivateLanUrl(line)) {
                    val key = "海外综艺_${region}_${normalizeChannelKey(currentName)}"
                    if (seen.add(key)) {
                        list.add(TvChannel(key, currentName, "海外综艺", mutableListOf(StreamLine(line, "IPv4")), region = region))
                        if (list.size >= limit) break
                    }
                }
                currentName = ""
                isEnt = false
            }
        }
        return list
    }

    private fun mapCountryCodeToZh(code: String): String {
        return when (code) {
            "hk" -> "香港"
            "tw" -> "台湾"
            "kr" -> "韩国"
            "jp" -> "日本"
            "sg" -> "新加坡"
            "uk", "gb" -> "英国"
            "us" -> "美国"
            "ca" -> "加拿大"
            "fr" -> "法国"
            "de" -> "德国"
            else -> "其他国际"
        }
    }

    fun normalizeChannelKey(raw: String): String {
        var s = raw.uppercase(Locale.ROOT)
            .replace(" ", "")
            .replace("-", "")
            .replace("_", "")
        if (s.startsWith("CCTV5+") || s.startsWith("CCTV5PLUS")) return "CCTV5+"
        val cctvMatch = Regex("""^(CCTV\d{1,2})""").find(s)
        if (cctvMatch != null) return cctvMatch.groupValues[1]
        s = s.replace("高清", "").replace("HD", "").replace("超清", "")
        return s
    }

    private fun cctvOrder(key: String): Int {
        if (key == "CCTV5+") return 5
        val m = Regex("""^CCTV(\d{1,2})$""").find(key) ?: return 999
        return m.groupValues[1].toIntOrNull() ?: 999
    }

    private fun classifyChannel(name: String, group: String): String {
        val all = "$name $group"
        return when {
            name.contains("CCTV", ignoreCase = true) || group.contains("央视") -> "央视"
            group.contains("四川") || name.contains("四川") || name.contains("成都") -> "四川"
            all.contains("4K", ignoreCase = true) || all.contains("8K", ignoreCase = true) -> "4K"
            name.contains("卫视") || group.contains("卫视") -> "卫视"
            all.contains("体育") || all.contains("足球") || all.contains("NBA", ignoreCase = true) -> "体育"
            all.contains("少儿") || all.contains("儿童") || all.contains("卡通") || all.contains("动画") -> "儿童"
            all.contains("纪录") || all.contains("纪实") || all.contains("探索") -> "纪录"
            all.contains("影视") || all.contains("电影") || all.contains("剧场") || all.contains("影院") -> "影视"
            group.contains("地方") || group.contains("省内") || all.contains("都市") || all.contains("新闻综合") -> "地方"
            else -> "其他"
        }
    }

    private fun fetchText(urlStr: String, timeoutMs: Int): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs + 2000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
