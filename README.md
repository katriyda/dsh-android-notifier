# DSH Android 通知

把 DeepSeek Harness（DSH）网页上的会话状态变成 Android 原生通知：任务完成、需要你回答、等待审批、计划待确认。

两部分组成：

- `notifier-plugin/` —— DSH 服务端插件。在 DSH 进程里监听会话事件，通过 `/_dsh-notify/stream`（SSE）和 `/_dsh-notify/poll` 两个只读端点把事件推给 App，并缓存最近 1000 条供断线补发。
- `android/` —— Kotlin + Jetpack Compose 写的极简 WebView 壳。显示 DSH 页面，原生长连接接收推送并转成系统通知。

| 通知栏 | 会话 |
|---|---|
| ![通知栏](docs/screenshots/notification.png) | ![会话](docs/screenshots/session.png) |

## 安装

### 1. 插件

在 DSH 的 **Plugins → Add plugin** 里选择本仓库的 `notifier-plugin/` 目录，装好后刷新页面。

可选：在插件行的 config 里设置 `key`，两个端点就会要求 `?key=<值>`；不设置则只适合可信局域网。注意 App 不会发送 `key`，设了它之后 App 会收到 401，这个开关是留给其他客户端的。

### 2. App

到 [Releases](../../releases) 下载 `dsh-notifier-*.apk` 侧载安装，或自行构建（见下）。

首次启动粘贴 `dsh web` 启动时打印的**带 `token` 的完整链接**，点「连接」。App 用它完成一次登录，之后只用站点地址重连；令牌不会保存。

Android 17（API 37）起系统默认禁止应用访问局域网，App 会在连接时申请 `ACCESS_LOCAL_NETWORK`。如果拒绝或之后在系统设置里收回，页面会报加载失败，此时在设置面板点「去系统设置授权」重新允许「本地网络」即可。

## 使用

- 右上角齿轮：重新连接、发送测试通知、锁屏保持连接、跳转电池优化与系统通知设置。齿轮可拖动，位置会被记住。
- 齿轮面板顶部显示状态：绿点 = 页面在线且推送已连接；黄点 = 页面在线但推送未连接（通知可能延迟）；红点 = 未连接或加载失败。
- App 在前台时不发系统通知（页内状态已可见），后台或锁屏才提醒。
- 点通知会回到对应会话；子智能体、空白会话不通知，同会话同类型事件 3 秒内最多一条。
- 夜间模式跟随系统：壳的界面与 DSH 页面都会随系统深浅色切换，无需重启 App。
- 文件上传走系统文件选择器，支持一次选多个。
- 文件下载：文件菜单里的「下载」会把文件写进系统「下载」目录，完成后弹出保存提示；页面里的普通下载链接交给系统下载管理器，同样落在「下载」目录。Android 9 及以下没有系统下载集合，文件存到 App 自己的 `Download` 目录。
- 设置面板里可以「检查更新」：对比 GitHub Releases 的最新版本，有新版本时给出下载入口。

## 推送怎么工作

```
DSH 服务进程
 └─ notifier-plugin：监听 session/event → 内存环形缓冲 → /_dsh-notify/stream | /poll
Android App
 ├─ 前台服务：原生 SSE 长连接，断线按 since 重连（补发缓存事件）
 └─ JobScheduler 每 15 分钟补拉一次：进程被杀后也能补上漏掉的通知
```

- 通知不再依赖 WebView 里的页面逻辑，网页只负责显示。
- App 结束或手机离线期间的事件留在服务端缓冲里，重连带上 `since=<序号>` 就能补回；服务端重启后序号归零，App 会自动重置游标。
- App 现有的「插件就绪」握手已移除，状态改看推送连接。

## 构建

需要 JDK 21、Android SDK（`platforms;android-37.1`、`build-tools;36.0.0`）、Kotlin 2.5.0。

```sh
cd android
./gradlew :app:assembleRelease   # 产出 app/build/outputs/apk/release/
```

本地已带 `mise.toml`（JDK 21 + Gradle 9.8.1），`mise exec -- ./gradlew :app:assembleDebug` 也可以。

依赖版本：AGP 9.4.1、Compose BOM 2026.12.00、activity-compose 1.13.0、kotlinx-coroutines 1.11.0。推送端点用 `HttpURLConnection` 自己读 SSE，没有 HTTP 客户端依赖。没有布局 XML（`strings.xml`、矢量图标、manifest 仍是 Android 资源）。

页面用原生 `FrameLayout` 托管 `WebView`，Compose 只负责画在它上面的齿轮、进度条和设置面板：把 `WebView` 放进 Compose 的 `AndroidView` 时，它的 CSS 视口会退化成 0，页面里 `100%`／`vh` 撑满高度的布局会整片空白。release 构建开了 R8 与资源压缩，并且只带 `arm64-v8a`（debug 保留全部 ABI 以便跑模拟器），APK 约 1.2 MB。

## 签名

release 包用固定密钥签名，密钥不进仓库，全部通过环境变量传入：

| 变量 | 用途 |
|---|---|
| `DSH_KEYSTORE_BASE64` | keystore 的 base64（CI 用） |
| `DSH_KEYSTORE_FILE` | keystore 路径（本机用，与上面二选一） |
| `DSH_KEYSTORE_PASSWORD` | keystore 密码 |
| `DSH_KEY_ALIAS` | 密钥别名（`dsh-notifier`） |
| `DSH_KEY_PASSWORD` | 密钥密码 |

本机构建：

```sh
set -a; . ~/.dsh-signing/env.sh; set +a
cd android && ./gradlew :app:assembleRelease
```

CI 从仓库 Secrets 读同名变量（`DSH_REQUIRE_SIGNING=true` 时缺密钥会直接失败），打标签后还会用 `apksigner` 校验签名。证书 SHA-256：

```
1E:93:3E:63:D6:F2:38:B4:C4:13:42:8C:23:A9:38:93:1E:CF:3A:C3:F2:61:B0:9A:C1:27:47:DC:10:FF:18:15
```

后续版本沿用同一密钥，否则老用户无法覆盖升级。

## 发布

推送 `v*` 标签即触发 Actions：构建 release APK 并创建 GitHub Release。日常 push/PR 只跑构建并上传 artifact。

## 限制

- 没有系统级推送（FCM / 厂商推送）：DSH 服务端无法把睡着的 App 叫醒。App 存活时靠前台服务的长连接实时到；进程被杀后靠 15 分钟级的定时补拉，可能延迟。深度 Doze 下同样可能延迟。
- 推送只在局域网可达：手机不在同一网络时既访问不了 DSH 页面，也收不到推送。
- 插件依赖 DSH 内部的 `session/event` 与 `webServer` 服务；DSH 大版本升级后可能失效，失效时插件不激活、App 状态变黄。
- 服务端缓冲只在内存里：DSH 进程重启后，重启前未取走的事件会丢（App 游标会随服务端序号重置，不会卡死）。
- 「检查更新」走 GitHub Releases API 的匿名请求，受其频率限制；无网络或限流时只提示检查失败。
- 菜单「下载」的文件要先在页面里变成 blob，再按 1 MB 分块经 JS 桥交给原生写出；文件本身仍会占页面内存，几百 MB 的大文件可能失败。

## 许可

[MIT](LICENSE)
