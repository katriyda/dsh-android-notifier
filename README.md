# DSH Android 通知

把 DeepSeek Harness（DSH）网页上的会话状态变成 Android 原生通知：任务完成、需要你回答、等待审批、计划待确认。

两部分组成：

- `notifier-plugin/` —— DSH 服务端插件。在 DSH 进程里监听会话事件，通过 `/_dsh-notify/stream`（SSE）和 `/_dsh-notify/poll` 两个端点把事件推给 App，并缓存最近 1000 条供断线补发；另有 `/_dsh-notify/state` 返回当前会话快照，App 启动或重连时用它重建状态岛。
- `android/` —— Kotlin + Jetpack Compose 写的极简 WebView 壳。显示 DSH 页面，原生长连接接收推送并转成系统通知。

| 通知栏 | 会话 |
|---|---|
| ![通知栏](docs/screenshots/notification.png) | ![会话](docs/screenshots/session.png) |

## 状态岛（1.4.0 起）

原来每个会话各占一条「来即走」的通知；现在前台服务的常驻通知本身升级成**一条聚合的状态岛**，固定 id `1001`、固定渠道 `dsh_island`，原地更新：

- **状态栏（L1）**：API 36+ 且系统允许时，状态栏胶囊显示「待回复 / 2 项待办 / 运行 2 / 完成 / 已断开」，单个会话运行时不设文字，交给系统走计时器。
- **通知卡片（L2）**：标题给计数（`2 个会话等着你`／`正在处理 · 会话名`），正文点名最急的那个会话（等待最久 > 运行最久 > 刚完成），并按设置提供按钮（去回答 / 去审批 / 查看 / 重新连接）。
- **展开态（L3）**：最多 4 行逐会话明细（`●` 是点名的那个），第 5 个起折叠成「另有 N 个会话」。
- **空闲态**：没有待回复、没有在跑、也没有刚完成时不显示状态——没有胶囊文字，也没有会话内容，常驻通知只留一句「DSH 在后台运行」。

同时保留按会话的 HIGH 通知（这是唯一该打扰的场景），完成事件默认不再单独弹通知。所有设置都在齿轮面板里，按「提醒 / 实时状态 / 后台与权限」分组：每个任务单独提醒、任务完成时也提醒、夜间免打扰（23:00–08:00）、实时状态开关、完成后显示多久（0/15/60 秒）、锁屏时隐藏任务名；底部还有「本机显示效果」和「预览实时状态」，预览只是 12 秒的示例，不会混进真实任务。

状态岛需要插件 **0.2.1**：快照会剔除已关闭的会话，会话被删除或回答后岛会在 3 秒内收回；旧插件（0.1.x）下岛仍可用，但只能靠 `turn-end` 的完成事件清掉等待，没有「运行中」与计时，面板会提示插件版本较旧。

状态一律以 DSH 当前会话为准：回答、结束、删除会话、重连后的快照都会清掉旧的待办；断线超过 30 秒岛会如实显示「已断开」，不会停留在旧任务上。按会话的「需要处理」通知也会在对应问题解决后自动消失，不再需要手动划掉。

## 安装

### 1. 插件

在 DSH 的 **Plugins → Add plugin** 里选择本仓库的 `notifier-plugin/` 目录，装好后刷新页面。

可选：在插件行的 config 里设置 `key`，几个端点就会要求 `?key=<值>`；不设置则只适合可信局域网。注意 App 不会发送 `key`，设了它之后 App 会收到 401，这个开关是留给其他客户端的。

### 2. App

到 [Releases](../../releases) 下载 `dsh-notifier-*.apk` 侧载安装，或自行构建（见下）。

首次启动粘贴 `dsh web` 启动时打印的**带 `token` 的完整链接**，点「连接」。App 用它完成一次登录，之后只用站点地址重连；令牌不会保存。

Android 17（API 37）起系统默认禁止应用访问局域网，App 会在连接时申请 `ACCESS_LOCAL_NETWORK`。如果拒绝或之后在系统设置里收回，页面会报加载失败，此时在设置面板点「去系统设置授权」重新允许「本地网络」即可。

## 使用

- 右上角齿轮：重新连接、发送测试通知、锁屏保持连接、跳转电池优化与系统通知设置，以及上面那组状态岛设置。齿轮可拖动，位置会被记住。
- 面板顶部显示状态：绿点 = 页面在线且推送已连接；黄点 = 页面在线但推送未连接（通知可能延迟）；红点 = 未连接或加载失败。
- App 在前台时不发按会话的通知（页内状态已可见），后台或锁屏才提醒；状态岛始终更新。
- 点岛会进入它点名的那个会话（`OFFLINE` 打开设置面板、`IDLE` 打开 DSH）。
- 子智能体、空白会话不通知，同会话同类型事件 3 秒内最多一条；同一会话同时有审批与提问只算一项待办。
- 夜间模式跟随系统：壳的界面与 DSH 页面都会随系统深浅色切换，无需重启 App。
- 文件上传走系统文件选择器，支持一次选多个。
- 文件下载：文件菜单里的「下载」会把文件写进系统「下载」目录，完成后弹出保存提示；页面里的普通下载链接交给系统下载管理器，同样落在「下载」目录。Android 9 及以下没有系统下载集合，文件存到 App 自己的 `Download` 目录。
- 设置面板里可以「检查更新」：对比 GitHub Releases 的最新版本，有新版本时给出下载入口。

## 推送怎么工作

```
DSH 服务进程
 └─ notifier-plugin：监听 session/event → 内存注册表 + 事件环形缓冲
      ├─ /_dsh-notify/stream  SSE：running / turn-end / answer / answered + 旧的 approval/question/plan-review/done
      ├─ /_dsh-notify/poll    一次性补拉积压事件
      └─ /_dsh-notify/state   当前会话快照（阶段、等待时长、摘要）
Android App
  ├─ 前台服务：原生 SSE 长连接，断线按 since 重连（补发缓存事件）
  ├─ IslandRegistry：把事件折叠成「会话注册表 + 聚合视图」，写进 id 1001 的常驻通知
  └─ JobScheduler 每 15 分钟补拉一次：进程被杀后也能补上漏掉的按会话通知
```

- 通知不再依赖 WebView 里的页面逻辑，网页只负责显示。
- App 结束或手机离线期间的事件留在服务端缓冲里，重连带上 `since=<序号>` 就能补回；服务端重启后序号归零，App 会自动重置游标。
- 重连时先取 `/state` 快照整体替换注册表，再按 `since` 消费事件流，快照之前的事件会被丢弃，避免状态倒退；插件 0.1.x 没有这个端点时自动退化成事件驱动。
- 事件有两种协议：老客户端继续收到 `approval/question/plan-review/done`；带 `?v=2` 的新客户端才收到 `running/turn-end/answer/answered`，未知事件不会打到老 App 上。
- App 现有的「插件就绪」握手已移除，状态改看推送连接。

### 排障

```sh
adb shell dumpsys notification --noredact | grep -A 30 app.dsh.notify   # 看岛的 id、class、channel、extras
adb logcat -s DshNotify                                                 # ISLAND state=… / PUSH event … / SKIP reason=throttle|foreground|per-session-off|quiet
```

日志里 `ISLAND state=… awaiting=… running=… chip=…` 一眼能看出聚合结果；`SKIP reason=…` 说明是节流、前台抑制还是设置关掉了。`/state` 也可以直接看：

```sh
curl -s http://<dsh-host>:3080/_dsh-notify/state | jq
```

## 构建

需要 JDK 21、Android SDK（`platforms;android-37.1`、`build-tools;36.0.0`）、Kotlin 2.5.0。

```sh
cd android
./gradlew :app:assembleRelease   # 产出 app/build/outputs/apk/release/
```

本地已带 `mise.toml`（JDK 21 + Gradle 9.8.1），`mise exec -- ./gradlew :app:assembleDebug` 也可以。

依赖版本：AGP 9.4.1、Compose BOM 2026.12.00、activity-compose 1.13.0、kotlinx-coroutines 1.11.0。推送端点用 `HttpURLConnection` 自己读 SSE，没有 HTTP 客户端依赖。没有布局 XML（`strings.xml`、矢量图标、manifest 仍是 Android 资源）。

页面用原生 `FrameLayout` 托管 `WebView`，Compose 只负责画在它上面的齿轮、进度条和设置面板：把 `WebView` 放进 Compose 的 `AndroidView` 时，它的 CSS 视口会退化成 0，页面里 `100%`／`vh` 撑满高度的布局会整片空白。release 构建开了 R8 与资源压缩，并且只带 `arm64-v8a`（debug 保留全部 ABI 以便跑模拟器），APK 约 1.2 MB。

## 测试

插件状态机有 Node 自测（不需要 DSH 在跑）：

```sh
node --test notifier-plugin/test/*.test.mjs
```

App 侧有一个 mock 推送服务，可以脚本化造出多会话场景，不依赖真实 DSH：

```sh
PORT=3199 node scripts/e2e/mock-plugin.mjs
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n app.dsh.notify/.MainActivity --es dsh_url http://<host>:3199/
# 造「两个等待 + 三个运行 + 一个完成」
curl -XPOST localhost:3199/_mock/reset
curl -XPOST localhost:3199/_mock/event -d '{"type":"running","session":"r1","title":"修复登录白屏","ageMs":151000}'
curl -XPOST localhost:3199/_mock/event -d '{"type":"approval","session":"s1","title":"重构通知模块","summary":"允许执行 git push","ageMs":720000}'
adb shell dumpsys notification --noredact | grep -A 20 app.dsh.notify
```

`LEGACY=1` 启动 mock 可模拟 0.1.x 插件（没有 `/state`，只发旧事件），用来验证降级路径。`scripts/e2e/device.sh` 是模拟器上的旧版辅助脚本。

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

1.4.1 起，预览实时状态只做演示，不会污染真实任务；设置面板按用户目的分组。1.4.3 起，回答/结束/删除会话会同步撤销按会话提醒，断线始终如实显示，单个会话的展开文案不再重复标题。发布顺序仍是**先插件，再 App**；两者都向后兼容，顺序反了也不会崩，只是岛功能不完整。

## 限制

- 没有系统级推送（FCM / 厂商推送）：DSH 服务端无法把睡着的 App 叫醒。App 存活时靠前台服务的长连接实时到；进程被杀后靠 15 分钟级的定时补拉，可能延迟。深度 Doze 下同样可能延迟。
- 推送只在局域网可达：手机不在同一网络时既访问不了 DSH 页面，也收不到推送。
- 状态栏胶囊依赖系统「实时更新」：需要 API 36+、通知权限、渠道重要性高于 MIN，并且 `canPostPromotedNotifications()` 为真。不满足时只是退化成普通常驻通知，文案与计时照旧；部分 ROM（如 OriginOS 6）会剥离 promotion。齿轮面板的「本机显示效果」会如实说明当前这台机器的显示方式。
- 状态岛只按优先级点名一个会话；想看别的请手动切（从通知点进某个会话后 60 秒内它会优先）。
- 插件依赖 DSH 内部的 `session/event`、`sessions`、`agents` 与 `webServer` 服务；DSH 大版本升级后可能失效，失效时插件不激活、App 状态变黄。
- 服务端缓冲只在内存里：DSH 进程重启后，重启前未取走的事件会丢；插件重启后的会话快照只包含「本轮检测到」的会话与仍在跑的一轮。
- 「检查更新」走 GitHub Releases API 的匿名请求，受其频率限制；无网络或限流时只提示检查失败。
- 菜单「下载」的文件要先在页面里变成 blob，再按 1 MB 分块经 JS 桥交给原生写出；文件本身仍会占页面内存，几百 MB 的大文件可能失败。

## 许可

[MIT](LICENSE)
