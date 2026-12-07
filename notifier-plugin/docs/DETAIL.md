# Android notifier bridge

上报会话状态给配套的 DSH Android App，由它发出原生系统通知。

## 做什么

- 监听 DSH 自己的会话状态（运行中、待交互、已完成）。
- 会话开始等待回答、审批或计划确认，或运行中的会话结束时，调用 `window.DshNotify.notify({v, kind, sessionId, title})`。
- 页面加载时调用一次 `window.DshNotify.hello()`，供 App 显示插件是否就绪。

## 不做什么

- 普通浏览器里完全静默：没有 App 的桥接对象就跳过所有调用，不发通知、不发网络请求、不改页面。
- 不改动页面 DOM；状态全部来自 DSH 的会话服务。

## 限制

- 只在 DSH Android App（`app.dsh.notify`）的 WebView 里起作用，单独安装本插件看不到任何效果。
- 依赖 DSH 内部的 `uiSession.sessionStatus` 服务；缺失时打一行调试日志并保持不活动。
- 页面加载前就存在的会话只作为基线，不补发通知。
- 子智能体、空白会话、子会话会被忽略；同会话 3 秒内最多一条通知。
