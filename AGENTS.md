# Runnel 开发与协作规范

Android 原生 RSS 阅读器，追求 iOS 手感，支持多账号（FreshRSS / Miniflux / Google Reader API / 本机抓取 / 演示数据）。真机连接与性能测试见 `docs/DEVICE.md`。
最高要求：**滑动和动画的手感接近 iOS，不卡顿**。

## 1. 红线与发版

- **开源与合规**：公开仓库 GPL-3.0；“Runnel”名称与 App 图标不随 GPL-3.0 授权。严禁入库第三方 App 截图/图标/素材/品牌名，以及本机路径、账号、设备信息；演示数据只用虚构订阅源。新增依赖须在 `SettingsSheet.kt` 的 `dependencies` 与开源许可补录。
- **包名与签名**：包名 `io.github.xccxcxxc.runnel` 与证书 `CN=Runnel` 不可更换（CI 用 `RUNNEL_KEYSTORE_B64` / `RUNNEL_KEYSTORE_PASSWORD`，本机用 `~/.android/runnel-release.properties`）；禁止向用户提供 debug 签名包。
- **凭据与网络**：密码不落盘；token 经 Android Keystore AES-GCM 加密存 `account.xml`（排除出系统备份/换机迁移，首次同步时才解密）；不拦截公网 `http://`（仅登录页给明文提示）。
- **测试与 CI**：
  - 单元测试：`./gradlew :app:testDebugUnitTest`（Robolectric + MockWebServer）；改交互 bug 先写失败测试复现再修；不做服务端联调，涉及服务端改动需附真机验证步骤。
  - 仪器测试：CI 不跑模拟器，仅本地执行 `pwsh scripts/connected-test.ps1`；建账号一律用 `TestAccounts.fresh()`；连着真机时设 `ANDROID_SERIAL` 避免误装 debug 包。
  - 发版：推 `main` 由 `.github/workflows/build.yml` 自动跑单测、编 release APK、更新 `dev-latest` prerelease 并推送 Telegram；**仅在用户明确给出版本号时发正式版**（改 `app/build.gradle.kts` `versionName` 与 `RELEASE_NOTES.md`，打 `v<版本>` 标签）。`versionCode = 300 + git rev-list --count HEAD`。

## 2. 页面与交互规格

| 页面 | 内容 | 手势与交互 |
|---|---|---|
| 账号列表（根页） | 账号清单与未读数；左上设置、右上“+” | 下拉同步所有账号；启动直进上次账号首页（底层垫账号列表） |
| 添加 / 登录账号 | 本机 / FreshRSS / Miniflux / GReader / 演示数据 | 登录后首同步；演示数据无“+” |
| 账号首页 | 全部未读/星标/文章、文件夹、订阅源；右上排序/搜索/“+” | 下拉刷新；底栏三段筛选（星标/未读/全部）；长按订阅源编辑 |
| 添加 / 编辑订阅 | 地址、名称、文件夹（无/已有/新建）、取消订阅 | 服务器走 quickadd / subscription/edit；本机自动嗅探地址直接改库 |
| 文章列表 | 来源图标、标题（3 行）、摘要（2 行）、缩略图 | 左右滑可配；长按行原位浮起菜单；底部上拉可配（无 / 下一个订阅源〔先标已读〕 / 全部标为已读）；下拉刷新 + “N 篇新文章”条；底栏 Filter；右上角可单源覆盖排序/分组 |
| 阅读页 | 预热 WebView 渲染；右上“…”样式面板即时生效 | 顶/底拉动切上/下一篇；任意位置右滑跟手返回；长按图片保存/分享；嵌入视频与全屏；底栏已读/星标/全文/分享/浏览器/切篇 |
| 设置（底部 Sheet） | 账号（同步、保留已读、Reader View、离线图片、排序、标已读、OPML、移除）、通用、外观（含涟漪/页中溪双图标）、阅读、动画、手势、手感与性能（帧统计/点击日志）、版本与开源许可 | 下拉标题或顶端关闭；二级页右滑返回 |
| 全局导航 | 自写 iOS 式页面栈（右推入、下层左移 30% 变暗） | 跟手预测性返回，带速度完成或弹回 |

## 3. 架构与代码地图（17 个源文件）

| 路径 | 职责 |
|---|---|
| `MainActivity.kt` | `RunnelApp`、`AccountSession`、`AppGraph`、`MainActivity`（入口、前后台同步调度、`NavHost` + `SheetHost`） |
| `data/ArticleRepository.kt` | 全局 `Settings`、账号 `AccountSettings`、`Prefs`、`AccountPrefs`、`SecretBox`、`FlagStore`、`FeedOrdering`、`ArticleRepository` |
| `data/db/RunnelDatabase.kt` | Room 库与 DAO（事务统一走 `db.inTransaction {}`） |
| `sync/SyncEngine.kt` | `SyncEngine`、`SyncWorker`、`Opml`、`IconFinder`、`isPublicCleartext`、`DemoData`/`DemoBackend` |
| `sync/greader/GReaderBackend.kt` | Google Reader API 客户端与 FreshRSS/Miniflux 增量同步（3 秒防抖提交 `pending_actions`、3 路并发拉正文） |
| `sync/local/LocalBackend.kt` | 本机 6 路并发抓取（ETag/Last-Modified 304 跳过）、RSS/Atom/JSON Feed 解析、`local_seen` 防清理回流 |
| `content/ArticleProcessor.kt` | HTML 清洗/摘要/srcset 挑图、`PageVideo`、`FullTextFetcher`、`ReaderImageCache`、`OfflineImages` |
| `perf/PerfMonitor.kt` | `RefreshRate`、`PerfMonitor`（JankStats、StrictMode、点击诊断日志） |
| `ui/nav/Navigator.kt` | 自写页面栈（保留栈顶三层）、`Route`、`ReaderSession`、`SwipeBackGuard` |
| `ui/components/Bars.kt` | 顶/底栏、`LargeTitleList`、`SheetHost`/`SheetPages`、长按菜单、上拉组件、设置表单行、图标 |
| `ui/home/HomeScreen.kt` | `AccountsScreen`、`HomeScreen`、添加/编辑订阅表单 |
| `ui/list/ArticleListScreen.kt` | 文章列表（快照 + “N 篇新文章”条不重排）、全局搜索 `SearchScreen` |
| `ui/reader/ReaderScreen.kt` | 阅读页、`WebViewPool`、`ReaderHtml`、样式面板、长按存/分享图片 |
| `ui/settings/SettingsSheet.kt` | 设置表单、`AppIcon`（activity-alias 换图标）、开源许可页 |
| `ui/login/LoginScreen.kt` | 添加账号服务列表与服务器登录表单 |
| `ui/theme/Theme.kt` / `ui/Format.kt` | 主题色板、`Motion` 弹簧参数 / 时间格式化与文章分享/打开动作 |

- **多账号隔离**：每账号独立 `AccountSession`（独立 Room 库、`acct_<id>.xml`、`FlagStore`、`SyncEngine`、`ArticleRepository`、`OfflineImages`），通过 `LocalAccount` 提供，不做跨账号合并。共用项仅全局 `Settings`、图片缓存与 OkHttp。
- **同步策略**：`MANUAL`（手动）；`ON_START`（文案“打开时”：冷启动立即同步，后台切回前台满 `FOREGROUND_SYNC_COOLDOWN_MS`〔1 小时〕同步，**严禁注册后台 WorkManager 任务**）；`BACKGROUND`（1–6 小时后台周期同步 + 打开/切回前台 1 小时冷却补刷）。
- **新增设置**：全局改 `ArticleRepository.kt` `Settings`（JSON 自动序列化）与 `SettingsSheet.kt`；账号级改 `AccountSettings` 与 `AccountPage`。

## 4. 动效与性能基线

- **弹簧**（`ui/theme/Theme.kt` `Motion`，`stiffness = (2π / response)²`）：页面推入/返回 `0.42s / 1.0`；侧滑返回松手与拉动切篇回位 `0.35s / 1.0`；行侧滑回弹 `0.30s / 0.86`；文章竖向切换 `0.45s / 1.0`；表单弹出 `0.50s / 1.0`（下层缩至 `0.92`）；下拉表单松手 `0.40s / 1.0`。
- **惯性与回弹**：iOS 减速率 `0.998/ms` ⇒ `exponentialDecay(frictionMultiplier ≈ 0.477)`（可关）；回弹用 `MiuixOverscrollFactory`。
- **性能目标**（仅用 release / benchmark 包评测，`scripts/perf.sh bench`）：列表滚动 `frameOverrunMs` P99 ≤ 0 且卡顿帧 < 1%；冷启动 `timeToInitialDisplayMs` < 500 ms；点开文章首屏 < 150 ms；连续翻 10 篇掉帧 = 0。

## 5. 编码规则与关键坑

1. 滚动/动画状态只在 `graphicsLayer {}`、`offset {}`、`drawBehind {}` 中读取，不在组合阶段读。
2. 列表项用 `@Immutable`，`LazyColumn` 必须提供 `key` 与 `contentType`；图片按 Coil `size()` 解码，缩略图不淡入。
3. 主线程不做 IO / HTML 解析；清洗与摘要全在同步阶段完成。
4. 组合函数回调**禁止捕获组合期局部变量**（如 `val built = state.built`），一律读状态对象实时值。
5. 新增动画参数统一收入 `Motion`；阅读页 CSS 禁止横向滚动（防与右滑返回冲突）；接管手势放在 `PointerEventPass.Initial` 且跟手位移挂在不随转场移动的容器上。
6. **短列表回弹**：Compose 列表可滚动才触发回弹，`LargeTitleList` 末尾垫高 1px 不可删。
7. **阅读页防跳篇**：`VerticalPager` 必须保留 `LocalBringIntoViewSpec = NoBringIntoView`，防 WebView 获焦后 `requestChildRectangleOnScreen` 意外翻页。
8. **视频全屏不重载**：`ReaderHtml` 上下留白用脚本改 CSS 变量，禁止放进 HTML `remember` key。
9. **数据库事务与导航**：`db.inTransaction {}` 块内只调 Room suspend DAO、不可跨线程挂起；`Navigator` 转场期间 `transitioning = true` 会忽略新导航操作。
10. **测试与杂项**：模拟器优先用 API 36（API 36.1 易崩 SurfaceFlinger）；查阅读页 WebView 用 `isAttachedToWindow` 而非 `isShown`，点底部面板前先 `waitForIdle()`；Miniflux 默认拒绝内网订阅（HTTP 500）；“保留已读 = 不保留”会在下次同步删掉所有已读且未星标文章；不做 Bionic Reading。

## 6. 待办

1. 首页全局搜索 UI（`SearchScreen`）按新风格翻新。
2. 阅读页顶栏/底栏随滚动自动隐藏。
3. 图片点击全屏查看；文件夹直接改名/删除。
4. 接入 Feedly 等更多服务（实现 `AccountBackend`）。
