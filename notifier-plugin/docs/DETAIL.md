# DSH push endpoint

把 DSH 会话状态变成配套 Android App 的原生通知。检测、缓冲和推送都在 DSH 服务端完成，因此 App 不需要保持网页前台或让 WebView 常驻。

## 做什么

- 监听 DSH 会话日志：任务完成（`turn/end` 且正常结束）、`ask_user_question` 提问（含计划确认与审批意图）、`approval/asked` 审批请求。
- 过滤子智能体会话与空会话，同一会话同种事件 3 秒内只发一条。
- 在 DSH 自己的 HTTP 服务上注册两个只读端点：
  - `GET /_dsh-notify/stream?since=<序号>`：SSE 长连接，先补发历史事件再实时推送。
  - `GET /_dsh-notify/poll?since=<序号>`：一次性返回积压事件，供 App 的定时补拉使用。
- 事件保留最近 1000 条；`since=latest` 从当前最新位置开始，避免首次安装刷出历史通知。

## 配置

插件行可以设置可选的共享密钥 `key`；设置后两个端点都要求 `?key=<值>`，不设置则不加鉴权（仅适合可信局域网）。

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

## 限制

- 只在配套 App（`app.dsh.notify`）里看到效果；单独安装插件没有任何界面。
- 依赖 DSH 内部的 `session/event` 与 `webServer` 服务；DSH 大版本升级后可能失效，失效时插件不激活。
- 端点只发会话标题与事件类型，不含消息正文。
