# DSH push endpoint

把 DSH 会话状态变成配套 Android App 的原生通知与状态岛。检测、缓冲和推送都在 DSH 服务端完成，因此 App 不需要保持网页前台或让 WebView 常驻。

## 做什么

- 监听 DSH 会话日志，维护一份内存里的会话注册表：
  - `turn/start` → 会话进入「运行中」；
  - `turn/end`（任何 reason）→ 进入「完成」（`error` 记为「出错」并带一句失败原因）；
  - `approval/asked` → 进入「待审批」，`approval/decided` → 回到「运行中」；
  - `ask_user_question` 的 `tool/call` → 进入「待回答」或「计划待确认」，对应的 `tool/result` → 回到「运行中」；
  - `session/title` 与用户消息前缀作为会话标题；
  - `session/disposed` → 从注册表移除，并给新版 App 发 `session-end`，让已打开的岛立刻收回。
- 过滤子智能体会话与空会话；同一会话同种提醒事件 3 秒内只发一条（状态事件不节流）。
- 在 DSH 自己的 HTTP 服务上注册三个只读端点：
  - `GET /_dsh-notify/stream?since=<序号>&v=2`：SSE 长连接，先补发历史事件再实时推送。
  - `GET /_dsh-notify/poll?since=<序号>&v=2`：一次性返回积压事件，供 App 的定时补拉使用。
  - `GET /_dsh-notify/state`：当前会话快照 `{ seq, protocol, sessions:[{id,title,phase,awaitingKind,summary,sinceMs,updatedAt}] }`，按 `updatedAt` 倒序。快照来自内存注册表，并会把「仍有未结束一轮」的会话补成 `running`（用 `agents.turnBoundaryOf` 判断）；同时剔除已经不在 `sessions.list()` 里、或轮次已经结束却还停在等待/运行态的条目，避免会话关闭后留下幽灵。所以插件重启后也能给出当下正确状态。
- 事件保留最近 1000 条；`since=latest` 从当前最新位置开始，避免首次安装刷出历史通知。

## 两种事件协议

带 `?v=2` 的客户端额外收到 `running`、`turn-end`、`answer`、`answered`、`session-end`；不带的老客户端仍然只收 `approval`、`question`、`plan-review`、`done`，行为与 0.1.x 完全一致。事件对象在原字段（`seq/time/kind/sessionId/title`）之外增加了可选的 `summary`、`awaitingKind`、`reason`、`startedAt`、`id`、`outcome`。

`done` 保留原语义（正常结束），`turn-end` 覆盖所有结束原因；App 用 `turn-end` 维护岛，`done` 只用于「完成通知」开关。`session-end` 只在会话真正从内存里销毁时发出（删除、关闭、进程内销毁）。

运行中和等待中的会话不会因为时间久了被清掉；只有已经结束的条目按 30 分钟过期，最多保留 32 个。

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
- 不自己维护持久化队列：DSH 进程重启后序号从 1 重新开始，App 会按服务端最新的 `latest` 重置游标。
- 不返回消息正文：快照里只有标题、阶段与一句 24 字以内的摘要。

## 限制

- 只在配套 App（`app.dsh.notify`）里看到效果；单独安装插件没有任何界面。
- 依赖 DSH 内部的 `session/event`、`sessions`、`agents` 与 `webServer` 服务；DSH 大版本升级后可能失效，失效时插件不激活。
- 注册表在内存里：插件进程重启后，重启前未取走的「待处理」需要等该会话再有事件才会重新出现；仍在跑的会话由快照兜底。

## 测试

```sh
node --test notifier-plugin/test/*.test.mjs
```

测试用假的 cordis context 驱动事件流，覆盖状态迁移、计数、快照、协议过滤与老客户端兼容。
