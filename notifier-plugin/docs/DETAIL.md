# DSH 会话状态推送

把 DSH 会话的真实状态变成配套 Android App 的通知与状态岛：状态全部从会话日志派生，推送只负责叫醒与同步。

## 做什么

- 监听 `session/event`，把每个会话折叠成一组正交事实（从最近一次日志扫描开始，增量折叠，插件重启后从日志全量重建）：
  - 轮次：`turn/start` / `turn/end`；`turn/end` 缺失但仍有目标、后台任务、排队消息或子任务在跑时算「继续运行」；
  - 活动：等模型（`request/header`）、重试（`llm/retry` / `llm/retry-started`）、执行工具（`tool/call`/`tool/result` 与 `job/registered`/`job/settled`）、整理上下文（`compaction/start`/`compaction/end`）、等子任务、有排队消息（`agent/inbox/spliced`）；
  - 交互：`approval/asked`/`approval/decided`、`ask_user_question` 的 `tool/call`/`tool/result`，含计划待确认；
  - 后台作业、目标（`goal/change`）、子会话计数（`header.parentSession`）；
  - 结束结果：`turn/end` 的 `completed / aborted(user|parent|hook|disposed) / blocked / error / max-tokens / interrupted / forked`。
- 子智能体会话不再整体静音：它们不单独出现，但「等待 / 运行 / 出错」计数并入父会话。
- 会话标题取 `session/title`，缺失时回退到第一条用户消息。
- 在 DSH 自己的 HTTP 服务上注册三个只读端点。

## 端点（协议 3）

- `GET /_dsh-notify/state`：权威快照 `{ bootId, protocol, serverTime, streamSeq, complete, sessions[] }`。每个会话带 `revision`（决定该状态的日志事件 seq，跨重启单调）、`turn`、`interaction`、`activity`、`jobs`、`children`、`goal`、`queued`、`outcome`、`sinceMs`、`ageMs`、`lastActivityMs`。`complete=false` 表示这次 `sessions.list()` 失败，App 只增改、不删除。
- `GET /_dsh-notify/stream?since=<seq>&v=3`：SSE，先发 `ready`（`bootId` / `latest` / `serverTime`），再补发积压，然后实时推送 `state` 帧。状态帧不节流；是否值得打扰单独用 `notify` 表达。心跳 20 秒（`: ping`）。
- `GET /_dsh-notify/poll?since=<seq>&v=3`：一次性补拉，返回 `oldestSeq` 与 `gap`，供 App 判断是否发生缺口并强制对账。

## 兼容

- 老 App（1.4.x，协议 2）继续收到原来的 `running / turn-end / approval / question / plan-review / answer / answered / done / session-end`；提醒类事件仍按 3 秒节流。
- 不带 `v` 的客户端只收 `approval / question / plan-review / done`，行为与 0.1.x 一致。
- 协议 3 多出来的字段对老客户端是透明的。

## 事件与缓冲

- 最近 1000 条事件留在内存环形缓冲；`since=latest` 从当前最新位置开始，避免首次安装刷出历史通知。
- 删掉的事件类型（消息正文、模型请求、插件自身事件等）不产生状态帧。
- 状态帧只在语义变化时发出；重复事件不会让 App 反复重绘。

## 配置

插件行可以设置可选的共享密钥 `key`；设置后所有端点都要求 `?key=<值>`，不设置则不加鉴权（仅适合可信局域网）。

```yaml
- id: dsh-android-notifier
  name: '@local/dsh-android-notifier'
  config:
    key: ''
```

## 不做什么

- 不改动页面 DOM，不向页面注入任何东西。
- 不主动向外部网络发请求。
- 不返回消息正文：快照里只有标题、摘要（24 字以内）与状态事实。
- 不猜：日志读不到、接口不可用、事件与快照冲突时，`turn` 记为 `UNKNOWN`，App 显示「无法确认」。

## 限制

- 只在配套 App（`app.dsh.notify`）里看到效果；单独安装插件没有任何界面。
- 依赖 DSH 内部的 `session/event`、`sessions`、`agents` 与 `webServer` 服务；DSH 大版本升级后可能失效，失效时插件不激活。
- 注册表在内存里：插件重启后靠会话日志重建，期间 App 显示的时间基准以服务端 `ageMs` 为准。

## 测试

```sh
node --test notifier-plugin/test/*.test.mjs
```

测试用假的 cordis context 驱动事件流，覆盖七个维度、结束原因、子会话聚合、继续态、缺口、世代切换、老客户端兼容，并把 `session-15739e80` 的真实会话日志作为回归夹具重放。
