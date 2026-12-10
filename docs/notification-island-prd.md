# 通知岛 PRD：DSH 会话状态岛

| 项 | 内容 |
|---|---|
| 版本 | v0.4（自审修订：接口事实核对、FGS 冲突修正、文案总表、发布与自检，待评审） |
| 日期 | 2026-12-08 |
| 涉及模块 | `android/`（Kotlin）、`notifier-plugin/`（DSH 服务端插件） |
| 一句话 | 把「N 个会话在跑 / 谁在等你 / 等了多久」压成状态栏上一条常驻、低打扰、一眼可读的岛，而不是一堆来即走、划掉就忘的通知。 |
| 变更 | v0.1 初稿（单会话）；v0.2 多会话重做状态机与展示；v0.3 拍板「手动切换」，去掉轮播与焦点系统；v0.4 自审修订（见 12.3） |

---

## 1. 背景与问题

### 1.1 现状

App 目前是「事件驱动的一次性通知」：

- 三个渠道：`需要处理`（HIGH，question/approval/plan-review）、`任务完成`（DEFAULT）、`后台连接`（LOW，前台服务常驻）；
- 每个会话一条通知，用 `sessionId.hashCode()` 做 id，同会话同类事件 3 秒内最多一条；
- App 在前台时不发通知；事件来自服务端插件经 SSE 推送，断线按 `since` 补发；
- 前台服务通知只有一句「DSH 正在后台连接」。

### 1.2 问题

1. **状态不可持续**：通知划掉就没了，锁屏上看不到「AI 还在跑、跑了多久」。
2. **完成类事件太吵**：一个会话多次 `turn/end` 就是多条通知，信息价值却极低（只要知道「都结束了」）。
3. **最关键的事件不突出**：「等你审批」和「任务完成」在通知栏里长得一样重要，但你只关心前者。
4. **多会话时完全失效**：你会同时开几个会话。现在它们各自弹通知、互相覆盖，而且**没有任何地方告诉你「一共有几个在等我」**——这才是最贵的信息。
5. **后台连接通知是死信息**：它占着一条常驻位置，只说「正在后台连接」，浪费了最稳定的展示位。

### 1.3 目标

把会话状态做成**一条聚合的常驻状态展示**（本文称「岛」）：一眼看到「有几个在等 / 有几个在跑 / 跑了多久 / 连不上」，需要处理时仍然弹出提醒。

### 1.4 非目标

- 不在通知里完成「回答 / 审批 / 确认」——这些仍在 DSH 页面做（点岛只负责跳转）。
- 不自绘 RemoteViews 大图、不做进度时间轴动画（Android 16 推广型常驻通知明确不允许 RemoteViews）。
- 不为接入厂商岛而上架应用商店、不申请企业开发者、不做商务合作（见第 2 章结论）。
- 不做多设备 / 多 DSH 实例聚合。

---

## 2. 调研结论：各家安卓的「岛」到底能给第三方什么

> 调研目的：确认「该显示什么信息」的形状边界，以及「我们到底能调用什么」。

### 2.1 信息要素对比

| 品牌 / 系统 | 形态 | 显示的信息 | 调用方式 | 对侧载个人 App 的可行性 |
|---|---|---|---|---|
| **小米 HyperOS 2**（焦点通知） | 状态栏 ticker + 通知中心卡片 + 锁屏 + 息屏 + 小折叠外屏 | ticker 短文本 + 图标；卡片标题/正文/大图/按钮；息屏标题与图 | 标准 Notification 的 `extras` 塞 `miui.focus.param`（`baseInfo`、`param_island`、`aodTitle/aodPic` 等），按钮 `miui.focus.actions`，图 `miui.focus.pics`（HTTPS、≤100KB、宽高比 1:1–16:9） | **不可行**：需企业认证 → 上架小米商店 → 开通服务并配签名指纹 → 场景与 UI 方案审核 → 白名单真机联调，7–15 天灰度 |
| **小米 HyperOS 3 / 3.1**（超级岛） | 岛摘要态（小岛）+ 岛展开态（大岛/长按），并保留焦点通知其余位置 | 小岛：图标 + 极短文本（约 4–6 字）；大岛：图标/标题/副标题/进度/动作；展开：多行 + 按钮 | **两条路**：① HyperOS 3.1+ 会把**普通 promoted ongoing 通知直接画进岛**，不需要 `param_v2`、不需要审核；② `param_v2` 模板（状态栏还需 `ticker`），用 `Settings.System.notification_focus_protocol` 判断协议版本，再加 ContentProvider `content://miui.statusbar.notification.public` 的 `canShowFocus` 探测 | **①可行**（原生 promotion 即可进岛）；②国内需上架审核、海外按 App 开关，仅作加分项 |
| **华为 HarmonyOS 5+**（实况窗） | 胶囊 + 卡片 + 锁屏 | 标题/副标题/进度节点/按钮，统一模板 | Live View Kit（ArkTS） | **排除**：仅 HarmonyOS 原生应用，Android APK 用不上 |
| **vivo OriginOS 5/6**（原子通知/原子岛） | 胶囊 / 原子岛 + 卡片 | 图标 + 短文本；卡片标题/副标题/进度 | `notification.superx.*` Bundle 或云侧 VPush `/livemessage/send` | **不可行**：上架 → 邮件申请 → 双方评审 UI → 平台分配场景，白名单制。另有实测：OriginOS 6 的 QPR0 framework **把 promotion 编译掉了**，非白名单 App 的 extras 会被 SystemUI 剥离，所以连原生 promotion 也进不去 |
| **OPPO ColorOS 14–15**（流体云） | 气泡 / 胶囊 / 卡片 | 气泡仅图标；胶囊图标 + 短文字；卡片标题/副标题/进度/按钮 | 潘塔纳尔 UPK/Seedling，企业认证 + 定邀，4–8 周 | **不可行**（且场景白名单不含「开发工具 / AI 任务」类） |
| **OPPO ColorOS 16** | 流体云内部渲染 promoted 通知 | 直接复用 Android 原生 chip 与卡片 | 按 Google 规范发 promoted ongoing 通知即可 | **有旁证可行**：已有同生态 App 明确按其工作（见 §12），官方文档仍未写明，仍需真机确认 |
| **荣耀 MagicOS 10** | 灵动胶囊（渲染 promoted 通知）/ YOYO 建议 | 胶囊：图标 + 短文本；卡片：标题/正文/进度 | ① 发 promoted ongoing 通知即可进胶囊（有旁证，见 §12）；② Suggestions Kit 那条路要实名 + 权限申请 + 协议 | **①有旁证可行**；②**不可行**（没有「直接发胶囊」的 API，由 YOYO 引擎决定） |
| **AOSP Android 16+**（Live Updates） | 状态栏 chip + 通知卡片（锁屏默认展开、不可折叠、置顶） | chip：`shortCriticalText`（建议 ≤7 字，放得下的上限约 7 字符）优先，其次指标样式，最后计时器/`when`；最宽 96dp，放不下就只剩小图标。卡片：标题/正文/计时或进度/按钮 | `addExtras("android.requestPromotedOngoing", true)`（**公开的 Builder 方法要到 SDK 36.1**，API 36.0 只能用这个 extra）、`setShortCriticalText()`、`canPostPromotedNotifications()`（均 API 36 / `Build.VERSION_CODES.BAKLAVA`） | **唯一零审核路径**；硬条件：`ongoing` + 有图标 + 标准样式（禁 RemoteViews）+ 渠道重要性高于 MIN + Manifest 声明 `POST_PROMOTED_NOTIFICATIONS`。**与 targetSdk 无关**（有实现以 targetSdk 28 跑通），也不要求前台服务 |

### 2.2 由此确定的三条设计约束

1. **容量按最窄的形态设计**：所有关键信息必须能压进「图标 + ≤7 字」，因为 chip 就这么大，且放不下时只剩图标。长文案只放卡片/展开态。
2. **不依赖厂商私有参数做主路径**：反过来，新 ROM 已经开始**直接渲染原生 promotion**（HyperOS 3.1+、ColorOS 16、MagicOS 10 均有旁证），所以不写任何私有参数也能进岛；`miui.focus.param` 这类模板只在 `canShowFocus` 探测为真时才叠加，绝不作为唯一通路。
3. **状态必须能自己算出来**：岛的内容来自 App 侧聚合，而不是「厂商替我们渲染」。这反过来要求服务端补事件（见 8.4）。

### 2.4 「岛」先天只能显示一个活动

调研里所有岛（小米超级岛的小岛、ColorOS 流体云的胶囊、鸿蒙实况窗的胶囊、Android 的 chip）都遵循同一条物理约束：**一条通知 / 一个活动 = 一个岛**，系统不会把一个岛横向拆成多个格子，AOSP 也没有「轮播多个活动」的能力。dsh-go 因此只点名一个会话，多会话只在正文后追加「· 3 个对话在跑」。

这直接决定多会话的表达方式：

| 想表达 | 能不能塞进岛 | 正确做法 |
|---|---|---|
| 有几个在跑 / 几个在等 | ✅ | L1 chip 给计数 |
| 最急 / 你最关心的那个 | ✅（一次一个） | L2 点名 primary |
| 每个会话的明细 | ❌（岛里没有列表的位置） | L3 列表（展开态 / 锁屏） |
| 让岛轮流显示每个会话 | ⚠️ 技术上可行（周期性更新 chip 文案），但会造成文字跳动 | **已拍板：不做**。要看哪个会话，用户自己在 App 里手动切 |

所以下文的信息架构是「计数 + 点名 + 列表」三层，而不是「把 N 个会话拼进一行」。

### 2.3 真机验证清单（上线前必做）

在目标机上依次确认，结论写回本文附录：

1. `adb shell getprop ro.build.version.sdk` ≥ 36？
2. App 内调用 `canPostPromotedNotifications()` 是否为 `true`？（比依赖未核实的 `cmd notification` 子命令可靠）
3. 手动发一条 `ongoing + shortCriticalText("运行中")` 的通知，状态栏是否出现 chip？
4. 系统设置里能否找到该 App 的「实时更新 / 状态栏」开关（入口 action：`Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS`）？
5. 若机型是 HyperOS 3.1+ / ColorOS 16 / MagicOS 10：重复第 3 步，截图记录原生 chip 是否被 ROM 画成了胶囊/岛（这决定要不要写私有参数）。

---

## 3. 用户与场景

单人使用：手机与跑 DSH 的电脑在同一局域网。

| 场景 | 用户在哪 | 现在发生什么 | 期望 |
|---|---|---|---|
| S1 长任务跑着 | 手机在桌上，人走开 | 完成才知道；中间无任何「还在跑」的确认 | 瞄一眼锁屏：还在跑、跑了 4 分钟 |
| S2 工具调用等你审批 | 在厨房 / 开会 | 一条 HIGH 通知，被别的通知挤下去，回来时已超时 | 状态栏一直挂着「等你审批」，不划走不消失 |
| S3 六个会话并行 | 在电脑前但看别的窗口 | 通知互相覆盖，要靠点开分辨；数不清有几个在等 | chip 一句「2 项待办」，展开能看到这 6 个各自的进度 |
| S3b 刚切了会话就想离开 | 手机上点开过会话 A | 没有任何地方记住「我正要看的是 A」 | 岛上点名 A；A 结束后才换到别的 |
| S4 断线 | 电脑休眠 / 换 Wi-Fi | 无任何提示，以为在跑 | 岛变灰显示「已断开」，重连后自愈 |
| S5 回到电脑前 | 坐在电脑前 | 通知还堆在手机通知栏 | 岛随会话结束自然回落，不留垃圾 |

---

## 4. 产品定义

**岛 = 一条被系统「提升」为常驻状态的聚合通知**，复用现有前台服务通知的位置（id `1001`，不再新增第四条常驻），内容从「正在后台连接」升级为**多会话**状态摘要。

它要在一瞥之内回答三个问题，分别由三层承载（见 6.1）：

1. **有几个**在等你 / 在跑？（chip 上的数字）
2. **最急的是谁**、等了多久？（卡片点名的那个）
3. **都在干什么**？（展开态列表）

它不是一个新页面，也不是悬浮窗。理由是：

- 复用 FGS 通知可以满足 `ongoing` 这一硬性条件，且不额外增加常驻条目；
- 系统对 promoted ongoing 的展示是标准化的（chip + 卡片），不需要我们维护布局；
- 悬浮窗（`TYPE_APPLICATION_OVERLAY`）位于状态栏窗口**之下**，盖不住状态栏，且多一个权限与耗电风险，不作为方案（仅列为 P2 可选的自绘胶囊）。

---

## 5. 状态机

### 5.1 会话对象

岛不是「一条通知对应一个会话」，而是**一个会话注册表 + 一个聚合视图**。每个会话一个对象：

| 字段 | 含义 |
|---|---|
| `id` | 会话 id，稳定主键 |
| `label` | 展示名：DSH 标题截断到 12 字；标题为空时按首次出现分配稳定序号「会话 3」（会话结束才释放序号，不做哈希，避免撞号） |
| `phase` | `IDLE` / `RUNNING` / `AWAITING` / `DONE` / `ERROR` |
| `awaitingKind` | `QUESTION` / `APPROVAL` / `PLAN`（仅 `AWAITING` 时有效） |
| `summary` | 一句话诉求或当前动作（≤18 字，服务端生成） |
| `sinceMs` | 本阶段起点：`RUNNING` = `turn/start`，`AWAITING` = 提问/审批发生时刻 |
| `updatedAt` | 最后一次事件时间 |
| `focus` | 60 秒内从通知点进过该会话（只用于 L2 置顶，不参与排序与计数） |

### 5.2 并发规则

1. **一会话一状态**：后到的更高优先级事件覆盖前者（`AWAITING` > `RUNNING`），`turn-end` 一律清回 `IDLE`。
2. **一会话一计数**：同一会话同时有 approval 与 question 只算 1 个待处理，等待时长取最早的那次。
3. **服务端已过滤的会话不进来**：子智能体（`origin === 'subagent'` / 有 `parentSession`）与空白会话不下发（沿用现有 `muted()`）。
4. **容量**：注册表上限 32 个会话，超出按 `updatedAt` 淘汰最旧；会话 `IDLE` 超过 30 分钟自动移除（避免隔夜残留）。
5. **微会话瞬变不打扰**：`RUNNING` 持续 < 2 秒即 `turn-end` 的会话，不进入 `DONE` 态，直接消失（避免岛闪烁）。

### 5.3 primary：卡片上点名的那个会话

dsh-go 的做法是 `pet.target ?? runs.first`——维护一个「当前焦点」，多会话时只在正文后追加「· 3 个对话在跑」。我们**不建焦点系统**，直接按优先级点名，只用 60 秒窗口把你刚点进来的会话置顶，并加锁防抖：

**选择顺序（命中即停）**

0. 60 秒内从通知点进过、且 `phase != IDLE` 的那个（唯一特权，见 8.6）
1. `AWAITING` 中 `sinceMs` 最早的（等最久的）
2. `RUNNING` 中 `sinceMs` 最早的（跑最久的）
3. 最近一个 `DONE` / `ERROR`

**稳定锁**：选定 primary 后 **30 秒**内不因同级候选变化而切换。只有三种情况立刻切换：出现更高优先级（`RUNNING` → `AWAITING`）、当前 primary 消失（结束/被清理）、或你刚从通知点进了另一个会话（那是你主动选的，不锁）。这样卡片的标题不会在多个并行会话之间来回跳。

**为什么要锁**：三个会话同时跑时，`turn/start` 的时间戳可能只差几百毫秒，不锁的话标题会在它们之间来回跳，读起来像坏了。

**决定：不跟随「你正在看哪个会话」。** 岛只按上述优先级点名，想看别的自己切；唯一的例外是你刚从通知点进某个会话，60 秒内它优先（§8.6）——这是零成本的顺手行为，不是一套焦点系统。

### 5.4 整体状态（岛显示哪一态）

优先级从高到低，**只显示一态**：

1. `OFFLINE` 连接断开超过 30 秒（其他信息已经不可信，所以压过一切）
2. `AWAITING` 存在任一待处理会话（**L1 只给计数，不点名**）
3. `RUNNING` 存在任一运行中会话
4. `DONE` 最近 15 秒内有过完成（见 6.2 的驻留列）
5. `IDLE` 已连接但无事可做

### 5.5 状态迁移

```
会话级（每个会话各自跑）：
IDLE ──turn/start──▶ RUNNING ──question/approval──▶ AWAITING ──turn-end/resolve──▶ DONE ─15s─▶ IDLE
                        │                              │                          │
                        └────────── turn-end ──────────┘                          └─（也可直接回 RUNNING，若下一轮已开始）

聚合级（每次事件后重算，只出这一条通知）：
任何态 ──断流 30s──▶ OFFLINE ──重连──▶ 按 5.4 重算
计数：awaitingCount / runningCount / doneCount 各自按会话去重
```

---

## 6. 展示规范（核心）

### 6.1 三层承载（一个岛承载 N 个会话）

| 层 | 可见位置 | 容量 | 承载什么 | 多会话时 |
|---|---|---|---|---|
| L1 chip | 状态栏（API 36+ 且系统允许时，或被 ROM 画成胶囊） | 图标 + ≤7 字 | 只要「状态 + 计数」 | **计数**（`2 项待办` / `运行 2`）；单个运行会话时不设文字，让系统显示计时器 |
| L2 通知卡片 | 通知栏 / 锁屏 | 标题 1 行 + 正文 1 行 + 计时或时刻 + ≤2 个按钮 | 「有几个 / 最急的是哪个 / 等了多久」 | 标题给**计数**，正文给 **primary 会话**（见 5.3）+「另 N 个在跑」 |
| L3 展开态 | 通知栏下拉、锁屏（Android 16 默认展开） | `bigText` 多行，最多 **4 行** + 1 行折叠 | 逐会话明细 | 按 6.3 排序，第 5 个起折叠成「另有 N 个会话」 |

不变量：

1. **L1 永远不含会话名**（放不下，且会因切换而抖动）。
2. **L2 只点名一个会话**（primary），其余用计数表达——这是避免「岛变成滚动字幕」的关键。
3. **L3 才是列表**，且排序稳定：同一时刻多次重算，行序不变。

### 6.2 状态 × 字段表

**单会话基线**（`awaitingCount ≤ 1` 且 `runningCount ≤ 1` 时按此表；多会话以 6.3 为准）：

| 状态 | 小图标 | chip（≤7 字） | 标题（`contentTitle`） | 正文 | 时间位 | 按钮 | 驻留 | 点击 |
|---|---|---|---|---|---|---|---|---|
| AWAITING | 实心圆点（强调色） | `待回复` | `等你审批 · <名字>` | 诉求一句（≤18 字，如「允许执行 git push」） | 已等多久（相对时间） | 去审批 | **常驻**，直到该会话转出 `AWAITING` | 进该会话 |
| RUNNING | 环形（中性色） | **不设文本**，让系统显示计时器（`图标 + 02:31`） | `正在处理 · <名字>` | 当前动作一句（≤18 字，空则「正在生成回复」） | 已运行时长（正计时，`setWhen`） | 查看 | 常驻 | 进该会话 |
| DONE | 对勾 | `完成` | `完成 · <名字>` | `会话已结束` | 完成时刻 | 查看结果 | 内容驻留 15 秒后回落为后台运行提示（不显示状态） | 进该会话 |
| ERROR | 感叹号 | `出错` | `出错 · <名字>` | 失败原因一句 | 出错时刻 | 查看 | 60 秒 | 进该会话 |
| OFFLINE | 断线图标 | `已断开` | `与 DSH 断开` | `连不上 <主机名>，正在重试` | 断开时刻 | 重新连接 | 常驻直到重连 | 打开设置面板 |
| IDLE | 无（用应用图标） | —（不设文字，不请求 promotion） | `DSH 在后台运行` | `有任务时会提醒你` | — | 无 | 常驻（它就是 FGS 通知） | 打开 DSH |

### 6.3 多会话聚合规则（本节优先于 6.2）

#### 6.3.1 计数口径

- `awaitingCount`：`phase = AWAITING` 的**会话**数。同一会话同时有 approval 与 question 只算 1，等待时长取最早那次；同类事件重复到达不增加计数。
- `runningCount`：`phase = RUNNING` 的会话数（已被 `AWAITING` 覆盖的会话不再计入——它此刻是在等你，不是在跑）。
- `doneCount`：最近 15 秒内进入 `DONE/ERROR` 的会话数。

#### 6.3.2 聚合表

| 待处理 | 运行 | 完成 | chip（≤7 字） | L2 标题 | L2 正文（折叠态） |
|---|---|---|---|---|---|
| 0 | 0 | 0 | —（不设文字，不请求 promotion） | `DSH 在后台运行` | `有任务时会提醒你` |
| 0 | 1 | 0 | （不设文字，显示计时器） | `正在处理 · 重构通知模块` | 当前动作一句 |
| 0 | 2 | 0 | `运行 2` | `正在处理 2 个会话` | `最久的「修复登录白屏」跑了 02:31` |
| 0 | ≥3 | 0 | `运行 N` | `N 个会话在进行` | `最久的「修复登录白屏」跑了 02:31` |
| 1 | 0 | 0 | `待回复` | `等你审批 · 重构通知模块` | `允许执行 git push` |
| 1 | ≥1 | 0 | `待回复` | `等你审批 · 重构通知模块` | `允许执行 git push · 另 M 个在跑` |
| ≥2 | 0 | 0 | `N 项待办` | `N 个会话等着你` | `最早：等你回答 已等 12 分钟` |
| ≥2 | ≥1 | 0 | `N 项待办` | `N 个会话等着你` | `最早：等你回答 已等 12 分钟 · 另 M 个在跑` |
| 0 | 0 | ≥1 | `完成` / `N 个完成` | `全部完成` | `N 个会话已结束` |
| ≥1 或 ≥1 | 任意 | ≥1 | 不抢占 | 仍按上面「待处理/运行」行 | 完成信息只在 L3 出现（15 秒后自然消失） |

L2 正文长度上限 24 字，超长时优先保留前半句（primary 的信息），再决定是否舍掉「另 M 个」——**任何时候都不允许 L2 出现两个会话名**，否则等于把 L3 压扁进一行。

#### 6.3.3 L3 展开态

固定 4 行 + 1 行折叠，每行一条会话：

```
行式：<状态符> <类型词> · <名字>   <时长/相对时间>
状态符：● = primary   ○ = 其它
类型词：等你审批 / 等你回答 / 计划待确认 / 运行中 / 已完成 / 出错
```

```
● 等你审批 · 重构通知模块        12 分钟
○ 等你回答 · 部署到测试环境       3 分钟
○ 运行中 · 修复登录白屏          02:31
○ 运行中 · 补充接口测试          00:48
另有 3 个会话 · 打开 DSH 查看全部
```

排序（**决定行的顺序，必须稳定**）：

1. `AWAITING` 全部在前，按**已等时长降序**（等最久的在最上）；
2. 其次 `RUNNING`，按**已运行时长降序**；
3. 最后 `DONE` / `ERROR`，按完成时间降序，最多占 1 行（用「另有 N 个已完成」归并）。

同一时刻重算两次，行序必须完全一致（用 `(phaseRank, sinceMs, id)` 做全序，`id` 只做 tie-break），不允许出现两个会话交替上下的抖动。

#### 6.3.4 会话命名

- 取 DSH 的 `session/title`，去换行、截断到 **12 字**（11 字 + `…`）。
- 标题为空或只有默认值时：首次出现按顺序分配「会话 3」这样的**稳定序号**，会话结束才释放，编号不复用给新会话（避免"点开发现不是那个"）。
- 两会话标题相同时，后出现的追加 `·2`、`·3` 消歧，同样只跟 label 绑定一次。
- primary 的 label 在 L2 标题里出现，在 L3 里用 `●` 标记；其余只出现在 L3。

#### 6.3.5 边界

| 情况 | 处理 |
|---|---|
| 会话数 > 4 | L3 只列 4 行（优先保证所有 `AWAITING` 可见），其余「另有 N 个会话」 |
| `awaitingCount` > 4 | 4 行全给待处理里等最久的 4 个，运行态不占行 |
| 计数 ≥ 10 | chip 直接写数字（`10 项待办`），不缩写为 `9+` |
| 一个会话 30 秒内来回 `RUNNING ↔ AWAITING` 多次 | 每次算一次状态变化，但 L2 只在 primary/计数变化时更新（节流见 6.5） |
| 刚离开电脑时全部完成 | `全部完成` 驻留 15 秒后回落为后台运行提示，不在通知栏留痕 |
| 多 DSH 实例 / 多台电脑 | 本期不支持；若将来支持，`id` 需要变成 `host:sessionId` |

### 6.4 文案规范

- 中文；标点用全角；数字与英文之间不加空格。
- 标题 ≤ 20 字，正文 ≤ 24 字，chip ≤ 7 字（7 是上限不是目标，优先 3–4 字）。
- 不出现技术词（`sessionId`、`SSE`、`token`）、不出现完整提问原文（见 6.6）。
- 时间格式：< 1 小时用 `mm:ss`，≥ 1 小时用 `H 小时 mm 分`；相对时间 `刚刚 / 3 分钟前 / 1 小时前`。

#### 6.4.1 字符串总表（照此建 `strings.xml`）

| key | 中文 | 用在哪 |
|---|---|---|
| `island_chip_offline` | `已断开` | chip |
| `island_chip_awaiting_one` | `待回复` | chip（1 个待处理） |
| `island_chip_awaiting_n` | `%d 项待办` | chip（≥2） |
| `island_chip_running_n` | `运行 %d` | chip（≥2 个运行；1 个时不设文字） |
| `island_chip_done` | `完成` / `%d 个完成` | chip |
| `island_title_awaiting_one` | `等你审批 · %s`（另有 `等你回答` / `计划待确认`） | L2 标题 |
| `island_title_awaiting_n` | `%d 个会话等着你` | L2 标题 |
| `island_title_running_one` | `正在处理 · %s` | L2 标题 |
| `island_title_running_n` | `正在处理 %d 个会话` | L2 标题 |
| `island_title_done_one` | `完成 · %s` | L2 标题 |
| `island_title_done_n` | `全部完成` | L2 标题 |
| `island_title_error_one` | `出错 · %s` | L2 标题 |
| `island_title_offline` | `与 DSH 断开` | L2 标题 |
| `island_body_waiting` | `%s · 已等 %s`（诉求 + 时长） | L2 正文 |
| `island_body_more_running` | `另 %d 个在跑` | L2 正文尾 |
| `island_body_running_slowest` | `最久的「%s」跑了 %s` | L2 正文 |
| `island_body_offline` | `连不上 %s，正在重试` | L2 正文 |
| `island_l3_waiting_approval` / `_question` / `_plan` | `等你审批` / `等你回答` / `计划待确认` | L3 行首 |
| `island_l3_running` / `_done` / `_error` | `运行中` / `已完成` / `出错` | L3 行首 |
| `island_l3_more` | `另有 %d 个会话` | L3 折叠行 |
| `island_action_answer` / `_approve` / `_view` / `_reconnect` / `_open` | `去回答` / `去审批` / `查看` / `重新连接` / `打开 DSH` | 按钮 |
| `island_channel_name` / `_desc` | `会话状态` / `DSH 会话的实时状态（会随任务进展更新）` | 渠道 |
| `island_settings_hint` | `这台手机上，状态岛会显示为：%s` | 设置面板 |

所有带 `%s` 的会话名都先过 12 字截断（`label`），`%s` 时长由 `mmss` 函数格式化。

### 6.5 更新与节流

- 岛就是前台服务通知本身：固定 id `1001`、固定渠道 `dsh_island`，**原地更新**。刷新用 `startForeground(1001, n, TYPE)`（或 `notify(1001, n)`）都行，但**永远不要换 id**——换 id 会在通知栏留下两条。
- 聚合后统一节流：间隔 **≥600 毫秒**（系统会把 1 秒内的重复更新直接丢弃），并加 `setOnlyAlertOnce(true)`，否则每次更新都会重新提醒一次。
- 计时类字段用 `setWhen(startedAt)` + `setUsesChronometer(true)`，**由系统渲染秒级走字**，App 不做每秒 `notify`——这是省电的关键。
- **不要给岛设 `setTimeoutAfter`**。这点和 dsh-go 相反，原因明确：它的岛是一条普通常驻通知，进程死了通知还在，所以要自己超时收场；我们的岛**同时是前台服务通知**，超时会变成「服务还在跑、通知却消失了」。而进程被杀时系统本来就会把 FGS 通知一并收走，所以「残留」由系统保证，不需要我们兜底。
- **心跳每 4 分钟**重发一次同内容：只为了刷新「已等 N 分钟」这类相对时间，并防止个别 ROM 回收常驻通知；60 秒粒度的相对时间只在 `AWAITING` 态补发。
- 用户划掉：Android 13+ 允许用户划掉前台服务通知。收到 `deleteIntent` 后只记一条日志，并在**下一次状态变化或 30 秒内**重新 `startForeground` 把岛放回去；不弹任何"为什么又出现了"的提示。
- 结束态（完成/出错）**不能消失**（FGS 通知删不掉），所以是「15 秒后回落为后台运行提示」，见 6.3.5。

### 6.6 隐私与脱敏

- 岛（含锁屏）默认**不显示提问原文**，只显示「会话名 + 类型 + 一句诉求摘要」，摘要在服务端用 `oneLine(text, 24)` 生成。
- 设置项「锁屏隐藏内容」开启时：`visibility = VISIBILITY_PRIVATE` + `publicVersion`（锁屏显示 `DSH · 待处理`，不含会话名与诉求），chip 保留状态词（chip 不含内容，天然安全）。
- 会话名本身来自 DSH 的 `session/title`，可能包含代码或 URL——截断 + 去换行已在服务端做（`oneLine(…, 80)`），App 侧再截到 12 字。
- 开启隐藏内容后，**锁屏上 L3 明细一并不可见**（只显示 `DSH · N 项待办`），这是预期：锁屏不该出现会话名。解锁后展开态恢复正常。

### 6.7 视觉参考

三个真实并发的时刻，同一块岛依次长这样：

```
时刻 A：一个会话在跑
状态栏  ◉ 02:31                      ← 不设文字，系统显示计时器
卡片    │ 正在处理 · 重构通知模块      │
        │ 正在改 Notifier.kt           │
        │                  [查看]      │

时刻 B：三个在跑、两个等你
状态栏  ◉ 2 项待办
卡片    │ 2 个会话等着你              │
        │ 最早：等你回答 已等 12 分钟    │
        │ 另 1 个在跑      [去回答] [全部] │
展开    │ ● 等你审批 · 重构通知模块  12 分钟 │
        │ ● 等你回答 · 部署到测试环境 3 分钟 │
        │ ○ 运行中 · 修复登录白屏   02:31  │
        │ ○ 运行中 · 补充接口测试   00:48  │
        │ 另有 1 个会话 · 打开 DSH 查看全部  │

时刻 C：都结束了
状态栏  ◉ 完成                        ← 15 秒后消失
卡片    │ 全部完成                    │
        │ 3 个会话已结束               │
```

chip 宽度只有 96dp：`2 项待办` 与 `运行 2` 都在 7 字内；一旦超限系统会只留图标，所以计数永远用阿拉伯数字、不写「两」。


状态色（与现有齿轮面板的绿/黄/红语义对齐，避免两套色）：

- AWAITING：强调色（默认琥珀 `#FFB020`），低饱和底
- RUNNING：中性蓝 `#4C8DFF`
- DONE：绿 `#4CAF50`
- ERROR：红 `#E5484D`
- OFFLINE：灰 `#8A8F98`
- IDLE：不显示状态，用应用图标

---

## 7. 交互与设置项（新增于齿轮面板）

| 设置 | 默认 | 作用 |
|---|---|---|
| 状态岛 | 开 | 关掉后只保留「DSH 在后台运行」的后台连接通知，chip 不显示 |
| 每会话单独提醒 | 开（推荐） | `AWAITING` 事件仍逐会话弹 heads-up（告诉你「哪个」），岛只负责聚合；关掉后只有岛，不弹窗、不响 |
| 完成态驻留 | 15 秒 | 可 0 / 15 / 60 秒；0 = 完成不占岛 |
| 静默时段 | 无 | 如 23:00–08:00：岛照常显示状态，但不出 heads-up、不响不震（仅对 `AWAITING` 生效） |
| 锁屏隐藏内容 | 开 | 见 6.6 |
| 完成不再单发通知 | 开（推荐） | 完成事件只进岛，不再单独弹「任务完成」；关掉恢复现状 |

### 7.1 自检与首次引导（别让人以为「坏了」）

岛最容易出的问题不是写错，而是「这台手机上根本看不到」。所以设置面板里加一块**本机显示效果**，值直接从系统读：

| 显示 | 条件 | 文案 |
|---|---|---|
| 系统 chip | `canPostPromotedNotifications() == true` | `状态栏胶囊可用` |
| 厂商岛 | 上条为真且厂商 ∈ {XIAOMI, OPPO, HONOR} | `本机系统的胶囊/岛已接管` |
| 普通常驻 | 上条为假 | `本机不支持状态栏胶囊，状态显示在通知栏` |
| 关掉 | 用户关了「状态岛」或通知权限被拒 | `状态岛已关闭` + 一行「去系统设置」入口 |

配套两个动作：

- **「预览实时状态」**：构造 3 条标记为「示例」的会话（2 待处理 + 1 运行）临时放进聚合视图，12 秒后自动收起；预览不会触发按会话通知、不计入真实待办，任何真实推送或快照到达都会立即清掉它。按钮旁写明「显示 3 条示例，12 秒后自动收起，不会计入真实任务」。
- **一次性的说明**：第一次打开「状态岛」开关且上面判为「普通常驻」时，在面板里给一句「这台手机上它不会出现在状态栏，只在通知栏」——只说一次，不再弹。

点按行为：

- 卡片（L2）点击 → primary 会话（就是「最急的那个」），所以按钮文案可以直接对应它的类型：`去回答` / `去审批` / `查看`。
- `OFFLINE` 点击 → 打开设置面板；`IDLE` 点击 → 打开 DSH。
- 展开态无法逐行点击（Android 通知只支持整体点击 + ≤3 个 action），所以 L3 只负责「看得全」，跳转由 L2 和 App 内列表承担。
- **「还有第二个会话在等我」怎么点**：这正是「每会话单独提醒」保持开启的理由——每个待处理会话都有一条可点的通知，岛负责总数与最急的那个，通知负责逐个进入。关掉那个开关就等于接受「只能点最急的」。")

---

## 8. 技术方案

### 8.1 模块划分（不引入新依赖）

```
DshPushClient ──（事件流）──▶ IslandRegistry ──▶ IslandModel ──▶ Notifier.showIsland(model)
   │                              ▲                                    │
   └─ /_dsh-notify/state 快照 ────┘                    复用 id 1001 / 新渠道 dsh_island
```

- **`IslandRegistry`**（新增，约 120 行）：内存中的 `Map<sessionId, SessionState>`，收事件、按 5.2 算 `IslandModel`；进程重启后先拉 `/_dsh-notify/state` 快照重建，再接着吃事件流。
- **`Notifier.showIsland`**：把 `IslandModel` 映射成一条 `Notification`，所有字段在 6.2 表里。
- **`NotifyService`**：`startForeground` 用它（替代现在的 `service_title/service_text`），并把 `canPostPromotedNotifications()` 的结果作为「是否请求 promotion」的开关。
- **`Notifier.onNotify`**：question/approval/plan-review 仍然单发 HIGH 通知（这是唯一该打扰的场景）；`done` 按设置决定是否单发。

### 8.2 API 映射

| 需求 | API | 说明 |
|---|---|---|
| 状态栏 chip 文本 | `setShortCriticalText(str)` | API 36+；放得下约 7 字符，超出后系统可能只留图标；**运行态可以不设**（见 6.2） |
| 请求被提升为常驻 | `addExtras("android.requestPromotedOngoing", true)` | 公开的 `setRequestPromotedOngoing` 要到 API 36.1 才有，API 36.0 只能写这个 extra（常量 `Notification.EXTRA_REQUEST_PROMOTED_ONGOING`）；系统可能拒绝，拒绝即普通通知 |
| 是否允许 | `NotificationManager.canPostPromotedNotifications()` | 先查再决定，`false` 就静默退化；有无通知权限与渠道重要性也要一起查（`areNotificationsEnabled()` + 渠道 importance > MIN） |
| 走字计时 | `setWhen(t)` + `setUsesChronometer(true)` | 已运行时长；不设 `shortCriticalText` 时 chip 就直接显示这个计时 |
| 进度条 | **不用** `ProgressStyle` / `MetricStyle` | 它们会顶替 `BigTextStyle`，让 L3 列表消失；岛的信息价值在「列表 + 计数」，不在一条转圈的进度条。运行态是否在动，靠计时器表达即可 |
| 展开态明细 | `BigTextStyle` 多行 | 禁 RemoteViews（promotion 的硬条件） |
| 置顶 | `setCategory(CATEGORY_PROGRESS)` + `setOngoing(true)` | 与现有 `CATEGORY_STATUS` 区分 |
| 提醒抑制 | `setOnlyAlertOnce(true)` | 更新不重复响铃 |
| 防残留 | **不用** `setTimeoutAfter`；靠「进程死 → 系统收走 FGS 通知」+ 4 分钟心跳 | 见 6.5，与 dsh-go 相反的取舍 |
| 刷新同一行 | `startForeground(1001, n, type)` 或 `notify(1001, n)` | 永远同 id，不换 id |
| 渠道 | 新建 `dsh_island`（`IMPORTANCE_DEFAULT` + `setSound(null, null)` + `setShowBadge(false)`） | 必须 > MIN 才能被提升。**渠道重要性创建后不可改**，所以从现有的 `dsh_service` 换到新 id，而不是改旧渠道；旧渠道保留给老版本用 |
| 锁屏隐藏内容 | `setVisibility(VISIBILITY_PRIVATE)` + `setPublicVersion(...)` | 比 `VISIBILITY_SECRET` 好：锁屏仍能显示「DSH · 有新进展 待处理」，且 public 版本同样可以带 chip 文本 |
| Manifest | `<uses-permission android:name="android.permission.POST_PROMOTED_NOTIFICATIONS"/>` | normal 权限，与 `POST_NOTIFICATIONS` 并存 |
| 跳设置 | `Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, 包名)` | 先 `resolveActivity` 判断能否打开；仅在用户手动点「为什么没有状态栏」时用，不主动骚扰 |

### 8.3 版本与 ROM 降级矩阵

| 环境 | 岛的表现 |
|---|---|
| API ≥ 36 且 `canPostPromotedNotifications() == true` | chip + 卡片（本 PRD 主目标） |
| HyperOS 3.1+ / ColorOS 16 / MagicOS 10（API ≥ 36 且允许） | 原生 promotion 被 ROM 画进自家的岛/胶囊，外观由 ROM 决定，我们的 chip 文案与计时照常生效 |
| OriginOS 6 | 不可用：QPR0 framework 无 promotion 实现，且非白名单 App 的 extras 被剥离 → 走下面的退化行 |
| API ≥ 36 但用户关闭 / ROM 不支持 | 无 chip，退化为普通常驻通知（字段与文案不变，仍是可读的状态行） |
| API 26–35 | 无 chip；普通常驻通知 + 走字计时；`AWAITING` 仍走 HIGH heads-up |
| 无通知权限 | 岛不可用；App 内齿轮面板状态点仍提供连接状态（现状），设置里提示授权 |
| 渠道被用户静音 | 岛仍更新，只是不显示；`canPostPromotedNotifications()` 可能仍为 true，但不必处理 |

### 8.4 服务端插件增量（**可行性前提**）

现状 `notifier-plugin` 只发 4 类事件：`approval`、`question`、`plan-review`、`done`，字段仅 `seq/time/kind/sessionId/title`。这不足以维护岛——**没有「开始」就没有「运行中」，没有「结束/被处理」就清不掉「待处理」**（现在的 `done` 只在 `turn/end(completed)` 时发，审批被处理时无事件，岛会永远挂着一个已处理的待办）。

必须补：

| 新增 | 来源事件 | 载荷 |
|---|---|---|
| `kind: "running"` | `turn/start` | `sessionId, title, startedAt` |
| `kind: "turn-end"` | `turn/end`（**任何 reason**） | `sessionId, reason: completed/failed/aborted` |
| `kind: "answer"` | `approval/decided`（`data.id` + `data.outcome`） | `sessionId, id, outcome` |
| `kind: "answered"` | `ask_user_question` 的 `tool/result` | `sessionId` |
| `kind: "session-end"` | `session/disposed`（会话被删除/关闭） | `sessionId` |
| `GET /_dsh-notify/state` | 会话表快照，**返回全部会话**（多会话是常态，不能只回最新一条） | `{ seq, sessions:[{id, title, phase, awaitingKind, summary, sinceMs, updatedAt}] }` |

约束：

- 事件结构向后兼容（老 App 未知 `kind` 直接忽略即可，现有 `when(kind)` 已有 `else` 分支）；
- `done` 语义保留（供「完成通知」开关），但需与 `turn-end(completed)` 同源，避免重复；
- **快照要含所有在跑/在等的会话**（空闲会话也要返回，App 的注册表以它为准整体替换），并按 `updatedAt` 倒序返回；
- **快照必须剔除幽灵**：不在 `sessions.list()` 里的、或轮次已经结束却还停在等待/运行态的条目当场删掉；只有结束态按 30 分钟过期，运行/等待态不因超时消失；
- **快照必须带 `seq`**：App 只在「重连/启动」时接受快照整体替换，之后**丢弃 `seq` 小于快照 seq 的事件**，防止断线补发的旧事件把状态倒推回去；
- `state` 快照**必须脱敏**：只返回标题、阶段与一句摘要，不返回消息正文；
- **状态快照里不带「你在看哪个」**：服务端不知道，App 也不需要（见 8.6）。

#### 8.4.1 事实核对（已在 DSH 源码里确认）

| 需要的信号 | DSH 里是否已有 | 用法 |
|---|---|---|
| 开始/结束一轮 | ✅ `turn/start`（`data.turn`）、`turn/end`（`data.reason.kind`: `completed/failed/aborted`） | 直接订阅，插件现在只用了 `turn/end(completed)` |
| 审批被应答 | ✅ `approval/asked` / `approval/decided`（`data.id`、`data.outcome`） | `decided` 就是我一直猜的「resolve」，不用再拼 `tool/result` |
| 提问被回答 | ✅ `tool/call(name: ask_user_question)` + `tool/result` | 前者判「在等」，后者判「已答」 |
| 某会话此刻是否有轮在跑 | ✅ `ctx.agents.turnBoundaryOf(session).openTurnStartSeq !== null` | **比等事件更准**：插件重启后可以直接算出状态，不用回放日志 |
| 全会话枚举 | ✅ `ctx.sessions.list()` | `state` 端点用它，插件需额外 inject `agents` |

结论：插件增量不需要任何新 DSH API，只是多接三类事件 + 一个基于 `sessions.list()` / `turnBoundaryOf` 的快照端点，工作量比 v0.1 估的更小。

#### 8.4.2 插件侧状态机的边界

- 插件的 `phase` 表是**内存**的：进程重启后先用 `turnBoundaryOf` 把「有轮在跑」的会话标成 `RUNNING`，其余标 `IDLE`；
- 「未决审批」在插件重启后会丢，直到该会话再有事件。可接受：手机端也刚断线，且 `turn/end` 到达时会一起清掉；
- 每个会话的 `summary` 由最近一次 `tool/call` 的参数或 `turn/end` 的 reason 生成，进入 `AWAITING` 时用提问/审批的标题；一句话按 `oneLine(text, 24)` 截断。

- 顺序：先上插件（老 App 忽略新事件，零风险），再上 App。

### 8.5 异常与边界

| 情况 | 处理 |
|---|---|
| App 进程被杀后重启 | 先拉 `state` 快照重建，再按 `since` 补事件流 |
| 断线重连 | 30 秒内不切 `OFFLINE`（避免抖动）；重连后按快照重算 |
| 事件风暴（同会话连续 turn） | 服务端 3 秒同键抑制已有；App 侧 600ms 合并 |
| 服务端重启（序号归零） | 现有逻辑会重置游标；岛以 `state` 快照整体替换 |
| 子智能体会话 | 已屏蔽（`muted()`），不进注册表 |
| 用户手动删除/关闭某个会话 | `session/disposed` 立刻移除并广播 `session-end`；旧插件下最多 30 分钟兜底过期 |
| 10 个会话同时 `turn/start` | 注册表逐个插入，聚合只算一次，**只 post 一条**（不是 10 条） |
| 两个会话标题相同 | label 加 `·2` 消歧，只绑定一次，后续事件沿用 |
| 会话 A 在等你、你点开 A 又离开 | A 在 60 秒内仍被优先点名；之后回到按优先级点名 |
| `AWAITING` 会话被 DSH 侧超时取消 | 只收到 `turn-end`，一样清回 `IDLE`，计数自动归零 |
| 一个会话 `turn/end` 后 2 秒内又 `turn/start` | 不进入 `DONE`（见 5.2 第 5 条），直接回 `RUNNING`，避免岛闪一下「完成」 |

调试与排障（写进 README）：

```sh
adb shell dumpsys notification --noredact | grep -A 30 app.dsh.notify   # 看岛的 id、channel、extras
adb logcat -s DshNotify                                                 # 看 SHOW/SUPPRESS/post 节流日志
```

日志约定（沿用现有 `Log.i(TAG, …)` 风格）：`SHOW id=… kind=… session=…`、`ISLAND state=… awaiting=… running=… chip=…`、`SKIP reason=throttle|foreground|promotion`。排障时一眼能看出是「没事件」「被节流」还是「系统不给 promotion」。

### 8.6 点名只做一件事：记住你最后点进来的那个

不做「跟随时焦点的会话」系统：

- 唯一来源是**从通知点进会话**（`MainActivity` 收到 `dsh_session`）：把 id 和时间戳写进 `Settings`，60 秒内有效，作为 5.3 的第 0 顺位。
- **不做** App 内 JS 上报当前可见会话：你在 App 里手动切会话是常态，为它加一套 bridge 上报 + 状态同步，收益（卡片名字早 60 秒跟上）远小于复杂度。
- **不做** chip 轮播（见 2.4，已拍板）。

约束：这个 60 秒优先**只影响 L2 的点名**，不影响 L3 的排序与 L1 的计数——否则你点开一个已经在等的会话，整个岛的排序会跟着跳。

### 8.7 发布顺序与兼容

| 场景 | 行为 |
|---|---|
| 新插件 + 老 App | 老 App 的 `when(kind)` 有 `else` 分支，未知 kind 直接忽略，只会少更新岛；**不会崩** |
| 老插件 + 新 App | 收不到 `running` / `answer` / `state`：岛退化为「只有待处理与完成」的事件驱动形态，`RUNNING` 恒为 0，锁屏上看不到「跑了多久」——可接受，设置面板会显示「插件版本较旧」提示 |
| 发布顺序 | **先发插件，再发 App**；两者都向后兼容，顺序反了也不会崩，只是岛功能不完整 |
| 回滚 | App 侧：关掉「状态岛」开关即退回 v1.3 的纯通知行为，无需降级安装；插件侧：删掉新增事件发送即可 |
| 渠道变更 | 岛用新渠道 `dsh_island`，旧的 `dsh_service` 保留给老版本；不删除、不重命名（渠道重要性不可改） |

安装包与插件版本号同步升级到 `1.4.0`（App）与插件 `0.2.0`，README 里补一段「状态岛需要什么」。

### 8.8 不做的事

- 不新增 `SYSTEM_ALERT_WINDOW`，不做悬浮胶囊（P2 再议，需单独评估权限与误触）。
- 不尝试 `miui.focus.param` 作为主路径（无权限时会被系统忽略或降级，收益为零）；只在 `canShowFocus` 探测为真时叠加（P2）。
- 不用 VideoView / 大图（100KB + HTTPS 约束与本地局域网冲突）。

---

## 9. 验收标准

1. **API 36 真机**：发一条 running 事件，5 秒内状态栏出现 chip（图标 + 系统计时器，无文字）；再让一个会话进入 AWAITING，chip 变成 `待回复` 并能被完整显示（不退化成只剩图标）。
2. **AWAITING 常驻**：待处理事件后，岛在锁屏可见；划掉通知栏里的其它通知后，岛仍在；该会话 `turn-end` 后 5 秒内计数归零。
3. **计数正确**：同一会话连续 3 次 approval 只算 1 项待办；同一会话同时有 approval 与 question 仍只算 1。
4. **多会话聚合**：3 个会话并行运行、2 个会话在等你时，chip 为 `2 项待办`、标题为 `2 个会话等着你`、L3 恰好 5 行（2 个待处理在前且按等待时长倒序，3 个运行在后且按运行时长倒序）。
5. **只发一条**：3 个会话同时开始、随后各自多次事件，通知栏里**始终只有一条** id `1001` 的岛（用 `dumpsys notification` 核对通知条数与 id）。
6. **点名稳定**：primary 选定后 30 秒内，即使其它会话有同级事件更新，L2 标题里的会话名不变；只有当另一个会话进入 `AWAITING` 时才立刻切换。
7. **手动切换**：从通知点进会话 A 后返回桌面，60 秒内岛上点名的是 A；超过 60 秒或在 App 里改看会话 B，岛上仍按优先级点名，不会因你在 App 里切来切去而抖动。
8. **行序不抖**：无新事件的 60 秒内，连续两次采样 L3 文本，行序与内容完全一致。
9. **行数上限**：10 个会话时 L3 为 4 行 + `另有 6 个会话`，且这 4 行优先给待处理。
10. **chip 长度**：所有 chip 文案 ≤7 字；运行态只有 1 个会话时不设文字、显示计时器。
11. **计时**：运行时长由系统走字，App 的 `notify` 频次 ≤ 每分钟 2 次（用 `dumpsys notification --noredact` 核对）。
12. **降级**：API 35 与关闭 promotion 的机器上不崩溃、无 chip、通知内容与 API 36 一致。
13. **前台抑制**：App 在前台时 island 仍更新但 `AWAITING` 不发 heads-up（与现状一致）。
14. **锁屏隐藏内容**开启后，锁屏正文不含诉求摘要，chip 仍显示状态词。
15. **断线**：拔网 30 秒后 chip 变 `已断开`，恢复后 5 秒内回到正确状态。断线状态不受任何设置影响，永远如实显示。
16. **电量**：整夜待机（无事件）新增耗电 ≤ 1%（走字由系统渲染，不做每秒 notify）。
17. **补发不炸**：离线期间产生 20 条事件，重连后岛状态与 `state` 快照一致，且通知栏不多出 20 条。
18. **进程被杀**：`adb shell am force-stop` 后通知随服务一起消失（不存在幽灵「正在处理」）；重开 App 后 5 秒内岛恢复为正确内容。
19. **通知被划掉**：手动划掉岛（Android 13+ 允许划掉 FGS 通知），下一次状态变化或 30 秒内它会自己回到通知栏。
20. **老插件兼容**：把插件回退到 0.1.x，App 不崩、岛显示 `待回复`/`完成`/后台运行提示三种形态，设置面板提示「插件版本较旧」。
21. **自检准确**：在不支持 promotion 的机器上，设置面板显示「普通常驻」且文案与实际表现一致（不谎称有胶囊）。
22. **回答即撤销**：问题被回答后，岛在 3 秒内从「等你回答」变成「运行中」，按会话通知同时消失。
23. **删除即撤销**：会话被删除/关闭后，岛与按会话通知在 3 秒内消失，不出现已删除的会话。
24. **快照对账**：断开期间删除会话，重连后岛以快照为准清掉，不残留幽灵。
25. **长等待不被吞**：一个问题等 40 分钟以上仍在岛上显示，不因缓存过期而消失。
26. **旧插件清等待**：插件 0.1.x 下收到 `done` 后，岛与按会话通知立刻清掉（不再等 30 分钟）。
27. **单会话文案**：单个会话的展开态不重复标题，正文显示问题摘要与已等时长。

---

## 10. 里程碑

| 阶段 | 内容 | 预估 | 判定 |
|---|---|---|---|
| **P0** | 0.5 天 spike（FGS 通知能否被 promote）→ 插件补 `running/turn-end/answer/state`（含全会话快照）→ App 加 `IslandRegistry`（会话对象 + primary + 聚合）+ 复用 1001 的常驻状态通知（无 chip）+ 自检面板；设置项 | 2.5 周 | 6 个会话并行时，任何机型上都能一眼看到「几个在等、正在等谁」 |
| **P1** | promotion extra + `setShortCriticalText` + `POST_PROMOTED_NOTIFICATIONS` + 超时兜底；降级与设置跳转 | 3 天 | 第 9 章 1–11 条通过 |
| **P2（可选）** | 三厂商真机回归（HyperOS 3.1+ / ColorOS 16 / MagicOS 10）；`miui.focus.param` 探测式叠加；悬浮条兜底评估 | 按需 | 只在验证有收益时做 |

P0 与 P1 拆开的原因：P0 不依赖任何系统特性与审核，先把「该显示什么」跑通；P1 只是换一层渲染，失败面可控（最差退回 P0）。

---

## 11. 风险与开放问题

| 风险 | 影响 | 应对 |
|---|---|---|
| 目标机不是 Android 16 / ROM 不支持 promotion | 拿不到 chip，只剩「像岛的常驻通知」 | 已把信息架构设计成与 chip 无关（L2/L3 承载全部内容） |
| ColorOS 16 的「兼容」只是媒体口径 | 预期落空 | 上线前真机验证（2.3），不做承诺 |
| 各厂商文档声称「支持第三方」但实际要企业上架 | 误判工作量 | 私有参数路径（小米 focus、vivo、OPPO 潘塔纳尔、荣耀建议）一律不排期，只保留「探测到就用」；原生 promotion 路径已按 §12 的旁证排期 |
| 系统对 `ongoing + 标准样式` 的检查比文档更严（如拒绝 BigTextStyle） | chip 不出现 | 先发最小实现（标题+正文+计时），再逐项加回 |
| **promotion 是否适用于 FGS 通知，未在真机验证过** | 整条主路径不成立 | P0 第一个任务就是 0.5 天的 spike：用一条 FGS 通知直接试 chip；不行则退化为「FGS 通知 + 独立岛通知」两条（多一条常驻，但保住岛） |
| 岛被用户划掉后又自动回来 | 像流氓行为 | 只在状态变化或 30 秒内重发一次；连续被划两次就停止重发直到下次事件 |
| 相对时间不准（手机休眠时定时器被延迟） | 「已等 12 分钟」变旧 | 时间和计数都从 `sinceMs` 现算，心跳只是触发重算，不累加 |
| 用户关掉「实时更新」后无感知 | 以为坏了 | 只在设置面板给一次性说明与入口，不反复提示 |
| 岛长期挂着造成视觉疲劳 | 用户关掉功能 | `IDLE` 态不显示状态：无 chip、无会话内容，只留后台运行提示 |
| 审批被处理却没有 `resolve` 事件 | 待办计数残留 | 靠 `turn-end` 兜底 + `state` 快照每次重连校正 |

开放问题（需拍板）：

1. `DONE` 是否需要同时保留旧的「任务完成」通知？本 PRD 默认关闭（更安静），可开关恢复。
2. ~~`IDLE` 态是否需要显示「待命」chip？~~ 已拍板：`IDLE` 不显示任何状态文案，同时不请求 promotion（1.4.2）。
3. 静默时段的默认区间是否就定 23:00–08:00。
4. 会话名是否允许显示用户给的原始标题（可能含 URL/代码），还是统一显示「会话 1/2/3」。
5. 同时开 6 个以上会话时，L3 只列 4 行够不够，还是应该按 8 行（部分 ROM 的展开态更高）。

---

## 12. 参考实现对照：dsh-go（已跑通，可直接抄）

另一个 DSH 手机端项目 [`ccch1mneyyy/dsh-go`](https://github.com/ccch1mneyyy/dsh-go)（Flutter + 原生 Kotlin，40k+ star）已经把这套东西上线了，实现方式与本 PRD 的主路径一致，且有若干细节比本文初稿更准。关键代码：`app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/notify/LiveActivity.kt`、`LiveContent.kt`、`XiaomiFocus.kt`，Dart 侧的降维在 `app/lib/notify/live_activity.dart`。

### 12.1 它的做法

- **一条常驻通知**（id `3083`，渠道 `dsh-live`，`IMPORTANCE_DEFAULT` 但 `setSound(null, null)`），请求被 Android 16 提升为 Live Update；**只有 promotion 可用（或 HyperOS 接受 focus 模板）时才发这条通知**，在什么都提升不了的环境里干脆不发。
- 结构：`kind`（`running / waiting / done / failed / phone`）+ `title` + `text` + `chip`（chip 词，可为空）+ `publicText`（锁屏用）+ `sinceMs`（计时起点）+ 宠物表情图 + 要跳转的会话。
- **运行态不设 `shortCriticalText`**，于是 chip 自动回落成计时器（`图标 + 02:31`）——这正是本文 6.2 想要的「运行了多久」，而且不用自己拼字符串。
- 文案：`等待 → 待确认 / 待回答`、`完成`、`出错`、`运行 → 思考中 / 工作中 / 执行中`；多会话只在正文追加「· 3 个对话在跑」，**不展开成列表**。
- 锁屏隐私：`VISIBILITY_PRIVATE` + `publicVersion`（public 版本也带 chip 词）。
- 节流与兜底：单线程 post、**间隔 ≥600ms**、`setOnlyAlertOnce(true)`、运行态 **每 4 分钟续一次**、`setTimeoutAfter` 10 分钟（结束态 15 秒）→ 进程被杀后不会永久挂着「正在处理」。
- 厂商适配靠探测：HyperOS 读 `Settings.System.notification_focus_protocol` + ContentProvider `canShowFocus`（结果缓存 60 秒），为真才往 notification 里塞 `miui.focus.param`（`param_v2` 里 `ticker / aodTitle / param_island{bigIslandArea,smallIslandArea} / baseInfo`，参数总长 ≤3072 字节）；同时承认 **HyperOS 3.1+ 会把普通 promoted 通知直接画进岛，根本不需要这套模板**。
- 它还把「原生 chip 是否真的出现」当成一个可查询状态（`islandShows`），当系统岛显示时，让自己那条**悬浮条**（`SYSTEM_ALERT_WINDOW` 画的，位于状态栏之下）自动让位。

### 12.2 采纳与不采纳

| 它的做法 | 我们是否采纳 | 原因 |
|---|---|---|
| 用 raw extra `android.requestPromotedOngoing` 而不是 Builder 方法 | ✅ 采纳 | 公开方法到 SDK 36.1 才有，API 36.0 只能用 extra |
| 运行态不设 chip 文本、让位给计时 | ✅ 采纳 | 省一次字符串拼接，且系统渲染更准 |
| `IMPORTANCE_DEFAULT` + 静音，而非 `IMPORTANCE_LOW` | ✅ 采纳 | 部分 ROM 会降级处理 LOW 渠道 |
| 600ms 节流 + `setOnlyAlertOnce` + `setTimeoutAfter` + 定期续 post | ✅ 采纳 | 防残留、防重复提醒 |
| `VISIBILITY_PRIVATE` + `publicVersion` | ✅ 采纳 | 锁屏仍有可用信息 |
| `miui.focus.param` 探测式叠加 | ⏸ 缓做（P2） | 国内要上架审核，收益只在 `canShowFocus` 为真的机器上；接口细节可照抄 |
| 悬浮条（`SYSTEM_ALERT_WINDOW`）作为兜底 | ⏸ 缓做（P2） | 它盖不住状态栏，只是屏幕上层悬浮条；我们的 App 打开时本来就能看到状态，先不做 |
| 只点名一个会话（`target`）、多会话只在正文追加「· N 个对话在跑」 | ✅ 部分采纳 | 采纳「L2 只点名一个」这个不变量（见 6.1）；但它的 `target` 是「当前聊天」，我们直接按优先级点名、不维护焦点，并额外补一个 L3 列表（见 6.3） |
| 不可提升时干脆不发这条通知 | ❌ 不采纳 | 我们的前台服务本来就必须有一条通知，所以选择「把 FGS 通知升级成岛」，退化路径仍然有意义 |

### 12.3 对本文初稿的修正

1. **小米不是完全不可达**：HyperOS 3.1+ 会渲染原生 promotion，走主路径即可；`param_v2` 才是需要审核的那条。
2. **`setRequestPromotedOngoing` 的可用版本写错了**（初稿写成 API 36），实际公开方法要到 36.1，API 36.0 用 extra。
3. **ColorOS 16 / MagicOS 10 从「可能」升为「有旁证可行」**；vivo 从「申请不了」细化为「framework 里就没有 promotion，且 extras 被剥离」。
4. **渠道重要性从 LOW 改 DEFAULT + 静音**；补充「系统会把 1 秒内多次更新丢弃」这一点。
5. **补了应有的兜底手段**：`setTimeoutAfter` + 定期续 post，否则进程被杀会留下一条假的「正在处理」。
6. **v0.2 把多会话从「表格里的几行」提升为主线**：新增会话对象（5.1）、primary 选择与 30 秒锁（5.3）、聚合表与 L3 排版（6.3）、点名规则（8.6），并把验收改成按并发场景逐条过。
7. **v0.3 按「我自己手动切换」拍板**：不做 chip 轮播、不做 App 内焦点上报、不维护焦点系统；岛只按优先级点名，唯一例外是 60 秒内优先你刚从通知点进的会话。
8. **v0.4 自审修的四处硬伤**：①岛兼做 FGS 通知时**不能**用 `setTimeoutAfter`（与 dsh-go 相反，它的岛不是 FGS 通知）；②插件增量按 DSH 源码核对，改用现成的 `approval/decided` 与 `turnBoundaryOf`，比原估更省；③补「字符串总表」让设计可直接实现；④补发布顺序、回滚、自检面板，避免「本机看不到」被当成 bug。

---

## 13. 附录：调研来源

- 小米超级岛 / 焦点通知开发文档：<https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2131>、接入流程 <https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2132>、版本形态差异 <https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2141>、FAQ <https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2146>
- 华为实况窗：<https://developer.huawei.com/consumer/cn/doc/harmonyos-guides/liveview-introduction>、正式权限 <https://developer.huawei.com/consumer/cn/doc/harmonyos-guides/liveview-formal-authority>
- vivo 原子通知：<https://dev.vivo.com.cn/documentCenter/doc/894>、<https://dev.vivo.com.cn/documentCenter/doc/896>
- OPPO 流体云：<https://open.oppomobile.com/documentation/page/info?id=13270>
- 荣耀：<https://developer.honor.com/cn/doc/guides/101594>
- Android Live Updates：<https://developer.android.com/develop/ui/views/notifications/live-update>、`setShortCriticalText` <https://developer.android.com/reference/android/app/Notification.Builder#setShortCriticalText(java.lang.String)>、`canPostPromotedNotifications` <https://developer.android.com/reference/android/app/NotificationManager#canPostPromotedNotifications()>、权限 <https://developer.android.com/reference/android/Manifest.permission#POST_PROMOTED_NOTIFICATIONS>、设置入口 <https://developer.android.com/reference/android/provider/Settings#ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS>、进度类通知 <https://developer.android.com/about/versions/16/features/progress-centric-notifications>
- 悬浮窗层级（不可盖状态栏）：<https://developer.android.com/reference/android/view/WindowManager.LayoutParams#TYPE_APPLICATION_OVERLAY>
- 参考实现（同生态已上线）：<https://github.com/ccch1mneyyy/dsh-go>；关键文件 `notify/LiveActivity.kt`、`notify/LiveContent.kt`、`notify/XiaomiFocus.kt`、`lib/notify/live_activity.dart`
- 现状代码：`android/app/src/main/java/app/dsh/notify/Notifier.kt`、`NotifyService.kt`、`notifier-plugin/index.js`
