# Runnel 规格（权威）

Android 原生 RSS 阅读器，追求 iOS 手感，支持多账号（FreshRSS / Miniflux / Google Reader API / 本机抓取 / 演示数据）。
最高要求：**滑动和动画的手感接近 iOS，不卡顿**。

## 1. 页面与交互

| 页面 | 内容 | 手势与交互 |
|---|---|---|
| 账号列表（根页） | 账号清单与未读数；左上设置、右上“+” | 下拉同步所有账号；启动直进上次账号首页（底层垫账号列表） |
| 添加 / 登录账号 | 服务列表（本机 / FreshRSS / Miniflux / GReader / 演示数据）；公网 HTTP 提示不拦截 | token 用 Android Keystore 加密存 `account.xml`（不进备份）；登录后首同步 |
| 账号首页 | 全部未读/星标/文章、文件夹、订阅源；右上排序/搜索/“+” | 下拉刷新；底栏三段筛选（星标/未读/全部）；长按订阅源编辑 |
| 添加 / 编辑订阅 | 地址、名称、文件夹（无/已有/新建）、取消订阅 | 服务器走 quickadd / subscription/edit；本机自动嗅探订阅地址并直接改库 |
| 文章列表 | 来源图标、标题（3 行）、摘要（2 行）、缩略图 | 左右滑动作可配；长按行原位浮起菜单；底部上拉可配（无 / 下一个订阅源〔先标已读〕 / 全部标为已读）；下拉刷新 + “N 篇新文章”条；底栏内联 Filter；右上角可单源覆盖排序/分组 |
| 阅读页 | 预热 WebView 渲染；右上角“…”阅读样式面板（即时生效） | 顶/底拉动切换上/下一篇；任意位置右滑跟手返回；长按图片保存/分享；支持嵌入视频与全屏；底栏已读/星标/全文/分享/浏览器/切篇 |
| 设置（底部 Sheet） | 账号（同步：手动/打开时/后台 1–6h、保留已读、Reader View、离线图片、排序、标记已读、OPML 导入导出、移除）、通用、外观（含涟漪/页中溪双图标）、阅读、动画、手势、手感与性能（含帧统计/点击日志）、版本与开源许可 | 下拉标题或顶端关闭；二级页右滑返回 |
| 全局导航 | 自写 iOS 式页面栈（推入右进、下层左移 30% 变暗） | 跟手预测性返回，带速度完成或弹回 |

## 2. 架构

```
MainActivity.kt   入口、RunnelApp、AccountSession、AppGraph、NavHost + SheetHost
data/             Room（db/RunnelDatabase.kt）、ArticleRepository.kt（Prefs/Settings/AccountSettings/SecretBox/FlagStore/FeedOrdering）
sync/             SyncEngine.kt（通用同步/SyncWorker/OPML/IconFinder/DemoData）、greader/GReaderBackend.kt、local/LocalBackend.kt
content/          ArticleProcessor.kt（清洗/摘要/srcset/PageVideo/FullTextFetcher/ReaderImageCache/OfflineImages）
perf/             PerfMonitor.kt（JankStats/StrictMode/点击诊断/RefreshRate）
ui/               Compose 界面：nav/、components/Bars.kt、home/、list/、reader/、settings/、login/、theme/Theme.kt、Format.kt
```

- **多账号隔离**：每个账号独立 `AccountSession`（独立 Room 库、`acct_<id>.xml`、`FlagStore`、`SyncEngine`、`ArticleRepository`、`OfflineImages`），通过 `LocalAccount` 提供，不做跨账号合并。共用项仅全局 `Settings`、图片缓存与 OkHttp。
- **同步机制**：
  - 同步模式：`MANUAL`（手动）、`ON_START`（打开时：冷启动同步 + 后台切回前台满 1 小时冷却同步，绝不调度后台任务）、`BACKGROUND`（1–6 小时 WorkManager 后台同步 + 打开/切回前台 1 小时冷却补刷）。
  - 服务器账号（`GReaderBackend`）：先提交 3 秒防抖的 `pending_actions`，再增量拉取订阅、ID 与缺失正文（3 路并发），对齐状态并清理旧已读。
  - 本机账号（`LocalBackend`）：6 路并发 + ETag/Last-Modified（304 跳过），支持 RSS/Atom/JSON Feed，文章 ID 用 SHA-256 前 8 字节并记录 `local_seen` 防清理回流。
- **列表快照与离线优先**：打开列表时一次加载轻量字段，同步有新文章仅出“N 篇新文章”提示条不重排；已读/星标以内存 `FlagStore` 为准先写库后异步提交；HTML 清洗与摘要全在同步阶段完成。
- **页面栈与表单**：`NavHost` 组合栈顶三层（减少返回时现组合开销），状态挂 `NavEntry.retain()`；表单盖在 `SheetHost` 上，转场仅操作 `graphicsLayer` / `drawBehind`。

## 3. 动效参数（`ui/theme/Theme.kt` `Motion`）

iOS 弹簧 `(response, dampingFraction)` → Compose：`stiffness = (2π / response)²`，`dampingRatio = dampingFraction`。

| 用途 | response | damping |
|---|---|---|
| 页面推入/返回 | 0.42 s | 1.0 |
| 侧滑返回松手 / 拉动切篇回位 | 0.35 s | 1.0 |
| 行侧滑回弹、小动作 | 0.30 s | 0.86 |
| 文章切换（竖向） | 0.45 s | 1.0 |
| 表单弹出/收起 | 0.50 s | 1.0（下层缩到 0.92） |
| 下拉表单松手 | 0.40 s | 1.0 |

- **惯性**：iOS UIScrollView 减速率 0.998/ms ⇒ `exponentialDecay(frictionMultiplier ≈ 0.477)`（设置可关）。
- **回弹**：全局 `LocalOverscrollFactory = MiuixOverscrollFactory`。

## 4. 性能指标（仅用 release / benchmark 包评测，`scripts/perf.sh bench`）

| 场景 | 指标 | 目标 |
|---|---|---|
| 滚动“全部文章” | `frameOverrunMs` P99 / 卡顿帧 | ≤ 0 / < 1% |
| 冷启动 | `timeToInitialDisplayMs` | < 500 ms |
| 点开文章 | 首屏内容（WebView 预热 + 邻页预渲染） | < 150 ms |
| 连续翻 10 篇 | 掉帧 | 0 |

## 5. 编码规则（违反就会卡）

1. 滚动/动画状态只在 `graphicsLayer {}`、`offset {}`、`drawBehind {}` 等绘制/布局阶段读，不在组合阶段读。
2. 列表项用 `@Immutable`，`LazyColumn` 必须提供 `key` 与 `contentType`。
3. 主线程不做 IO / HTML 解析；重计算一律放在同步阶段。
4. 图片按显示尺寸解码（Coil `size()`），列表缩略图不做淡入。
5. 新增动画参数统一收入 `Motion`，不散落魔法数。
6. 阅读页 CSS 禁止横向滚动（代码块换行、表格压缩），避免与右滑返回冲突。
7. 接管手势放在 `PointerEventPass.Initial`（先于 WebView），跟手位移挂在不随转场移动的容器上。
8. 组合函数回调**禁止捕获组合期局部变量**（如 `val built = state.built`），一律在回调内读状态对象实时值。
