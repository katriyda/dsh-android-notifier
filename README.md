# DSH Android 通知

把 DeepSeek Harness（DSH）网页上的会话状态变成 Android 原生通知与状态岛：谁在等你审批、谁在等模型、谁在跑长命令、谁真正结束了。

两部分组成：

- `notifier-plugin/` —— DSH 服务端插件。状态**全部从会话日志派生**，通过 `/_dsh-notify/state`（权威快照）、`/_dsh-notify/stream`（SSE 叫醒）、`/_dsh-notify/poll`（补拉）三个只读端点提供给 App。
- `android/` —— Kotlin + Jetpack Compose 写的极简 WebView 壳。显示 DSH 页面，原生长连接同步状态并转成系统通知。

| 通知栏 | 会话 |
|---|---|
| ![通知栏](docs/screenshots/notification.png) | ![会话](docs/screenshots/session.png) |

## 状态岛（1.5.0 起）

前台服务的常驻通知是一条聚合的状态岛，固定 id `1001`、固定渠道 `dsh_island`。每个会话的状态来自六个正交维度——轮次、活动、交互、后台作业、目标、子会话——而不是一个笼统的「运行中」：

| 你看到的 | 实际发生了什么 |
|---|---|
| 待审批 / 待确认 / 待回答 / 子任务等你 | 会话（或它的子任务）停在一个必须由你处理的交互上；显示摘要与已等时长 |
| 执行中 · 运行 `git push` | 一条参数可识别的长工具调用正在跑，正文给命令与时长 |
| 重试中 · 第 2/5 次 · 8 秒后重试 | 模型请求失败后正在自动重试 |
| 整理中 | 正在压缩上下文 |
| 分工中 · 2 个子任务 | 正在等子智能体 |
| 后台运行 · 2 个任务在跑 | 这一轮结束了，但后台作业还在跑 |
| 目标第 3/10 轮 | 目标（goal）在两轮之间自动继续 |
| 另有 1 条消息排队 | 运行中又收到一条消息 |
| 完成 / 已停止 / 被阻塞 / 到上限 / 已中断 / 已分支 | 按 `turn/end` 的真实原因分类，不再一律显示「完成」 |
| 待确认 / 已断开 | 状态无法确认或连接断开，附「最后更新 HH:MM」 |

状态岛的行为：

- **状态栏（L1）**：胶囊只给「你现在必须做点什么」和整体异常——待审批、待确认、待回答、子任务等你、执行中、重试中、整理中、分工中、后台运行、完成、出错、已断开。单个会话在跑时不占字，交给系统计时器。
- **通知卡片（L2）**：标题点名最急的会话或给计数，正文是具体事实（命令、重试次数、目标轮次、已等时长）。
- **展开态（L3）**：最多 4 行逐会话明细，第 5 个起折叠成「另有 N 个会话」。
- **继续态优先**：只要还有后台作业、子任务、排队消息或活跃目标，就不会显示「完成」。
- **不假确定**：状态来自哪个事件、新鲜到几点，都随快照一起传到手机；推送断了但页面还在时显示「状态可能已变化 · 推送中断，页面仍可用」，两边都断了才显示「已断开」。

按会话的提醒（HIGH 通知）仍然只在「新的等待」和「新的失败」时出现：

- 等待提醒有 **25 秒宽限**：这段时间里你要是已经回答，或者正开 App 看这个会话，就不打扰；岛照常立即更新。
- 提醒指纹 `会话 + 轮次 + 交互` 落盘 24 小时，重连、插件重载、进程重启都不会重复打扰，也不会漏掉「重启后才知道的等待」。
- 完成 / 停止 / 上限 / 中断 / 分支默认不出声，只在岛里显示；「任务完成时也提醒」开关打开时完成提醒一次。
- 出错立即提醒一次并保留到打开该会话（或 1 小时），不像完成那样十几秒就收。
- 一条会话一条通知：状态变化原地替换，解决后显式清除，重连不会叠出第二条。

## 安装

### 1. 插件

在 DSH 的 **Plugins → Add plugin** 里选择本仓库的 `notifier-plugin/` 目录，装好后刷新页面。插件版本 **0.3.0**（协议 3）。

可选：在插件行的 config 里设置 `key`，几个端点就会要求 `?key=<值>`；不设置则只适合可信局域网。注意 App 不会发送 `key`，设了它之后 App 会收到 401，这个开关是留给其他客户端的。

### 2. App

到 [Releases](../../releases) 下载 `dsh-notifier-*.apk` 侧载安装，或自行构建（见下）。

首次启动粘贴 `dsh web` 启动时打印的**带 `token` 的完整链接**，点「连接」。App 用它完成一次登录，之后只用站点地址重连；令牌不会保存。

Android 17（API 37）起系统默认禁止应用访问局域网，App 会在连接时申请 `ACCESS_LOCAL_NETWORK`。如果拒绝或之后在系统设置里收回，页面会报加载失败，此时在设置面板点「去系统设置授权」重新允许「本地网络」即可。

## 使用

- 右上角齿轮：重新连接、发送测试通知、锁屏保持连接、跳转电池优化与系统通知设置，以及状态岛设置。齿轮可拖动，位置会被记住。
- 面板顶部显示链路：绿点 = 页面在线且推送已连接；黄点 = 页面在线但提醒连接中断（或数据超过 90 秒未更新）；红点 = 未连接或加载失败。
- App 在前台时不发按会话的通知（页内状态已可见），后台或锁屏才提醒；状态岛始终更新。
- 点岛会进入它点名的那个会话（断线时打开设置面板、空闲时打开 DSH）。
- 子智能体不单独出现，但它的等待 / 运行 / 出错会并入父会话显示。
- 夜间模式跟随系统：壳的界面与 DSH 页面都会随系统深浅色切换，无需重启 App。
- 文件上传走系统文件选择器，支持一次选多个。
- 文件下载：文件菜单里的「下载」会把文件写进系统「下载」目录，完成后弹出保存提示；页面里的普通下载链接交给系统下载管理器，同样落在「下载」目录。Android 9 及以下没有系统下载集合，文件存到 App 自己的 `Download` 目录。
- 设置面板里可以「检查更新」：对比 GitHub Releases 的最新版本，有新版本时给出下载入口。

## 推送怎么工作

```
DSH 服务进程
 └─ notifier-plugin：监听 session/event，按会话折叠日志事实
      ├─ /_dsh-notify/state   权威快照（bootId、streamSeq、complete、七维状态、revision、ageMs）
      ├─ /_dsh-notify/stream  SSE：ready + state 帧（永不节流），notify 单独表达是否值得打扰
      └─ /_dsh-notify/poll    补拉，返回 oldestSeq 与 gap
Android App
  ├─ 前台服务：先取快照，再按 (bootId, cursor) 接 SSE
  ├─ 一个写入口：SSE / 补拉 / 对账都走 ingest → 版本校验 → IslandRegistry → 通知对账
  ├─ 提醒：25 秒宽限 + 落盘指纹，一条会话一条通知
  └─ JobScheduler 每 15 分钟补拉一次：进程被杀后也能补上漏掉的提醒
```

一致性规则：

- **单一事实源**：状态只从会话日志派生；推送、快照、App 注册表是同一份派生的不同投影。
- **版本先于内容**：每个会话带 `revision`（决定该状态的那条事件 seq），跨重启单调；`bootId` 变了就丢掉旧游标，先取快照再收事件。
- **快照有完整性标记**：`complete:false` 时 App 只增改、不删除本地会话。
- **缺口可见**：补拉返回 `oldestSeq` 与 `gap`，一旦落后就直接对账，不猜中间发生了什么。
- **长连接看门狗**：服务端 20 秒心跳，客户端 45 秒读超时 + 60 秒无字节主动重连；网络消失立即断开，恢复立即重连。
- **时间不信手机时钟**：等待时长用服务端算好的 `ageMs` 加上本机收到后的单调时间。
- 老插件（0.2.x 及更早）下 App 自动退化为事件驱动 + 明确未知，面板会提示插件版本较旧。

### 排障

```sh
adb shell dumpsys notification --noredact | grep -A 30 app.dsh.notify   # 看岛的 id、class、channel、extras
adb logcat -s DshNotify                                                 # ISLAND state=… / ALERT wait … / CLEAR resolve … / RECONCILE applied=…
curl -s http://<dsh-host>:3080/_dsh-notify/state | jq                 # 服务端权威快照
```

排障时三方对照：网页里的侧栏状态 / `/_dsh-notify/state` / 手机上的岛。三者不一致时以服务端快照为准，并检查 `complete`、`bootId`、`revision` 与 `gap`。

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

插件状态机与真实日志回归（不需要 DSH 在跑）：

```sh
node --test notifier-plugin/test/*.test.mjs
```

其中一个用例把本仓库开发时的真实会话日志（`session-15739e80`，329 条相关事件）作为夹具重放，断言派生结果与当时页面显示一致。

App 侧有一个协议 3 的 mock 服务，可以脚本化造出多会话场景，不依赖真实 DSH：

```sh
node scripts/e2e/mock-smoke.mjs          # 自检 mock：等待/继续态/缺口/重启/不完整快照
PORT=3199 node scripts/e2e/mock-plugin.mjs
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n app.dsh.notify/.MainActivity --es dsh_url http://10.0.2.2:3199/
curl -XPOST localhost:3199/_mock/reset
curl -XPOST localhost:3199/_mock/event -d '{"type":"run","session":"r1","title":"修复登录白屏","ageMs":151000}'
curl -XPOST localhost:3199/_mock/event -d '{"type":"wait","session":"s1","title":"重构通知模块","interaction":"APPROVAL","summary":"允许执行 git push","ageMs":720000}'
curl -XPOST localhost:3199/_mock/event -d '{"type":"job","session":"j1","title":"构建","count":2}'
adb shell dumpsys notification --noredact | grep -A 20 app.dsh.notify
```

`LEGACY=1` 启动 mock 可模拟旧插件（没有 `/state`，只发旧事件），用来验证降级路径。`scripts/e2e/device.sh` 是模拟器上的辅助脚本（boot/install/launch/log/notif/shot）。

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

推送 `v*` 标签即触发 Actions：构建 release APK 并创建 GitHub Release。日常 push/PR 只跑构建并上传 artifact。发布顺序**先插件，再 App**；v3 插件对 1.4.x 老 App 兼容，新 App 在旧插件下退化为事件驱动 + 明确未知。

## 限制

- 没有系统级推送（FCM / 厂商推送）：DSH 服务端无法把睡着的 App 叫醒。App 存活时靠前台服务的长连接实时到；进程被杀后靠 15 分钟级的定时补拉，可能延迟。深度 Doze 下同样可能延迟。
- 推送只在局域网可达：手机不在同一网络时既访问不了 DSH 页面，也收不到推送。
- 状态栏胶囊依赖系统「实时更新」：需要 API 36+、通知权限、渠道重要性高于 MIN，并且 `canPostPromotedNotifications()` 为真。不满足时只是退化成普通常驻通知，文案与计时照旧；部分 ROM（如 OriginOS 6）会剥离 promotion。齿轮面板的「本机显示效果」会如实说明当前这台机器的显示方式。
- 状态岛只按优先级点名一个会话；想看别的请手动切（从通知点进某个会话后 60 秒内它会优先）。
- 插件依赖 DSH 内部的 `session/event`、`sessions`、`agents` 与 `webServer` 服务，并读取会话日志（`snapshotEvents`）；DSH 大版本升级后可能失效，失效时插件不激活、App 显示「待确认」。
- 服务端缓冲只在内存里：DSH 进程重启后，重启前未取走的事件会丢；插件重启后靠会话日志重建状态，事件流从新的 `bootId` 重新开始。
- 「待卡片决策」「待应用授权」暂不承诺：它们不是会话日志事件，未核实宿主投影接口前按运行中展示，不假装知道。
- 「检查更新」走 GitHub Releases API 的匿名请求，受其频率限制；无网络或限流时只提示检查失败。
- 菜单「下载」的文件要先在页面里变成 blob，再按 1 MB 分块经 JS 桥交给原生写出；文件本身仍会占页面内存，几百 MB 的大文件可能失败。

## 许可

[MIT](LICENSE)
