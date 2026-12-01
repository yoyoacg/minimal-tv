package com.minimal.tvlauncher

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

// 标准苹果 CMS type:1 免插件点播站点
data class VodSite(
    val name: String,
    val apiUrl: String
)

data class VodCategory(
    val id: Int,
    val name: String
)

data class VodEpisode(
    val title: String,
    val url: String
)

data class VodItem(
    val id: Int,
    val name: String,
    val typeName: String,
    val remarks: String,
    val year: String,
    val picUrl: String,
    val blurb: String,
    val episodes: List<VodEpisode>
)

object VodRepository {

    // 5 个经实测直连秒响应且返回标准 .m3u8 播放流的 type:1 源站
    val sites = listOf(
        VodSite("暴风影视", "https://bfzyapi.com/api.php/provide/vod/"),
        VodSite("豪华影视", "https://hhzyapi.com/api.php/provide/vod/"),
        VodSite("无尽影视", "https://api.wujinapi.me/api.php/provide/vod/"),
        VodSite("量子影视", "https://cj.lziapi.com/api.php/provide/vod/"),
        VodSite("非凡影视", "https://api.ffzyapi.com/api.php/provide/vod/")
    )

    // 拉取站点分类（首项固定“最新热播”，并将综艺/电影/剧集靠前排序）
    fun fetchCategories(site: VodSite): List<VodCategory> {
        val result = mutableListOf(VodCategory(0, "最新热播"))
        return try {
            val raw = fetchJson("${site.apiUrl}?ac=list")
            val arr = JSONObject(raw).optJSONArray("class") ?: return result
            val parsed = mutableListOf<VodCategory>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optInt("type_id", 0)
                val name = obj.optString("type_name", "").trim()
                if (id > 0 && name.isNotEmpty() && !name.contains("理论") && !name.contains("伦理") && !name.contains("福利")) {
                    parsed.add(VodCategory(id, name))
                }
            }
            val sorted = parsed.sortedBy { cat ->
                when {
                    cat.name.contains("综艺") -> 0
                    cat.name.contains("电影") -> 1
                    cat.name.contains("连续剧") || cat.name.contains("韩剧") || cat.name.contains("日剧") || cat.name.contains("美剧") -> 2
                    cat.name.contains("动漫") -> 3
                    cat.name.contains("纪录") -> 4
                    else -> 5
                }
            }
            result.addAll(sorted)
            result
        } catch (_: Exception) {
            result
        }
    }

    // 拉取片单或按关键词搜片
    fun fetchVideos(site: VodSite, typeId: Int, keyword: String, page: Int): List<VodItem> {
        return try {
            val url = buildString {
                append("${site.apiUrl}?ac=detail&pg=$page")
                if (keyword.isNotBlank()) {
                    append("&wd=${URLEncoder.encode(keyword.trim(), "UTF-8")}")
                } else if (typeId > 0) {
                    append("&t=$typeId")
                }
            }
            val raw = fetchJson(url)
            val arr = JSONObject(raw).optJSONArray("list") ?: return emptyList()
            val list = mutableListOf<VodItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val typeName = obj.optString("type_name", "")
                if (typeName.contains("理论") || typeName.contains("伦理") || typeName.contains("福利")) continue

                val episodes = parseM3u8Episodes(obj.optString("vod_play_url", ""))
                if (episodes.isEmpty()) continue

                list.add(
                    VodItem(
                        id = obj.optInt("vod_id", 0),
                        name = obj.optString("vod_name", "未命名"),
                        typeName = typeName,
                        remarks = obj.optString("vod_remarks", ""),
                        year = obj.optString("vod_year", ""),
                        picUrl = obj.optString("vod_pic", ""),
                        blurb = obj.optString("vod_blurb", "").trim(),
                        episodes = episodes
                    )
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        }
    }

    // 解析 vod_play_url：优先挑选含 .m3u8 的播放源组，并安全编码 URL 中的中文字符
    fun parseM3u8Episodes(playUrlRaw: String): List<VodEpisode> {
        if (playUrlRaw.isBlank()) return emptyList()
        val groups = playUrlRaw.split("$$$")
        val m3u8Group = groups.firstOrNull { it.contains(".m3u8", ignoreCase = true) } ?: groups.firstOrNull() ?: return emptyList()

        val episodes = mutableListOf<VodEpisode>()
        for (item in m3u8Group.split("#")) {
            val idx = item.indexOf('$')
            val title: String
            val rawUrl: String
            if (idx > 0) {
                title = item.substring(0, idx).trim().ifEmpty { "正片" }
                rawUrl = item.substring(idx + 1).trim()
            } else {
                title = "第 ${episodes.size + 1} 集"
                rawUrl = item.trim()
            }
            if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
                episodes.add(VodEpisode(title, encodeNonAsciiUrl(rawUrl)))
            }
        }
        return episodes
    }

    // 对 URL 路径里的非 ASCII 字符（如中文“期”）逐字符做 UTF-8 %XX 编码，防止 ExoPlayer 请求失败
    private fun encodeNonAsciiUrl(url: String): String {
        val sb = StringBuilder(url.length + 16)
        for (ch in url) {
            when {
                ch == ' ' -> sb.append("%20")
                ch.code < 128 -> sb.append(ch)
                else -> {
                    val bytes = ch.toString().toByteArray(Charsets.UTF_8)
                    for (b in bytes) {
                        sb.append(String.format("%%%02X", b.toInt() and 0xFF))
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun fetchJson(urlStr: String): String {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000
            readTimeout = 8000
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
