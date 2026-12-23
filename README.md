# 极简电视 (Minimal TV v3.12)

一款专为 Android TV 打造的纯净、无广告、打开即看的极简电视播放器。

## 核心功能

- **打开即全屏直播与开机自启**：支持国内 IPv6 优先 / IPv4 兜底双栈源（内置 `ConnectivityManager` + 网卡容错 + 内核路由表三级 IPv6 检测，播放与预热按协议分层赛马并放行 302 跳转，确保 IPv6 线路稳定优先、全部失效时才自动降级 IPv4），8 秒安全缓冲水位 + 600ms 首帧起播；支持冷开机与 STR 唤醒自动置顶拉起、退后台自动停播与回前台自动重建视频图层。
- **三列直显选台与实时节目单**：国内分类直显「分类 → 频道 → 今天/明天节目单」，支持底部经典换台信息条显示当前与下一节目。
- **海外综艺与海外频道**：支持按国家/地区三列筛选（香港、台湾、韩国、日本、新加坡、英国、美国等），支持流内嵌中文字幕优先匹配。
- **内置免插件影视仓**：直连 5 大 `type: 1` 片库（暴风 / 豪华 / 无尽 / 量子 / 非凡），支持全网搜片、海报网格与选集播放。
- **内置无广告 DLNA 投屏接收端**：局域网广播设备名 `极简客厅电视`，手机视频 App 点击投屏即可全屏接管播放。

## 目录结构

- `app/src/main/java/com/minimal/tvlauncher/MainActivity.kt`：直播主界面、生命周期视频恢复、三列选台抽屉与换台信息条
- `app/src/main/java/com/minimal/tvlauncher/BootReceiver.kt`：开机与快速开机延迟自启接收器
- `app/src/main/java/com/minimal/tvlauncher/ChannelRepository.kt`：双栈直播源、海外地区分类与 Gzip EPG 解析
- `app/src/main/java/com/minimal/tvlauncher/DlnaReceiver.kt`：UPnP/DLNA 投屏接收端
- `app/src/main/java/com/minimal/tvlauncher/VodActivity.kt`：内置影视仓搜片与点播播放器
- `app/src/main/java/com/minimal/tvlauncher/VodRepository.kt`：标准 `type: 1` 点播片库接口拉取与解析

## 构建说明

使用 Android Studio 打开本项目或配置 `local.properties` 中的 `sdk.dir` 后执行：

```bash
gradle assembleDebug
```
