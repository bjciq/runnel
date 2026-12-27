# 交接

阅读顺序：`docs/SPEC.md`（规格、架构、编码规则）→ 本文件（红线、发版、代码地图、待办与坑）。

## 1. 红线与开源规范

- **许可证与商标**：公开仓库 GPL-3.0；“Runnel”名称与 App 图标不随 GPL-3.0 授权。
- **禁止入库**：第三方 App 的截图/图标/提取素材/品牌名，以及本机路径、账号、设备信息。演示数据只用虚构订阅源。
- **包名与签名不可更换**：包名 `io.github.xccxcxxc.runnel`，证书 `CN=Runnel`（CI 用 `RUNNEL_KEYSTORE_B64` / `RUNNEL_KEYSTORE_PASSWORD`，本机用 `~/.android/runnel-release.properties`）；禁止把 debug 签名的包发给用户。
- **凭据与明文 HTTP**：密码不落盘，token 用 Android Keystore AES-GCM 加密存 `account.xml`（排除出系统备份/换机迁移，只在首次同步时解密）；不拦截公网 `http://`（避免订阅源图片打不开，仅登录页提示）。
- **新增依赖**：必须在 `ui/settings/SettingsSheet.kt` 的 `dependencies` 与开源许可列表同步补录。

## 2. 协作、测试与发版

- **工作方式**：中文沟通，结论明确；交互 bug 先写失败测试复现再修；不做服务端联调，涉及服务端改动需给真机验证步骤。
- **单元测试**：`./gradlew :app:testDebugUnitTest`（Robolectric + MockWebServer）。
- **仪器测试**：仅本地跑（CI 不跑模拟器），用 `pwsh scripts/connected-test.ps1`；建账号一律用 `TestAccounts.fresh()`；注意不要往连着 USB 的真机装 debug 包（需指定 `ANDROID_SERIAL`）。
- **日常构建（CI）**：推 `main` 触发 `.github/workflows/build.yml`，自动跑单测、编 release APK、覆盖更新 `dev-latest` prerelease 并推送到 Telegram。
- **正式发布**：**仅在用户明确给出版本号时发布**；更新 `app/build.gradle.kts` 的 `versionName` 与 `RELEASE_NOTES.md` 后打 `v<版本>` 标签推送触发正式 Release。`versionCode = 300 + git rev-list --count HEAD`。

## 3. 代码地图（17 个源文件）

| 路径 | 职责 |
|---|---|
| `MainActivity.kt` | `RunnelApp`、`AccountSession`、`AppGraph`、`MainActivity`（入口、前后台同步调度、导航与 SheetHost） |
| `data/ArticleRepository.kt` | 全局 `Settings`、账号 `AccountSettings`、`Prefs`、`AccountPrefs`、`SecretBox`、`FlagStore`、`FeedOrdering`、`ArticleRepository` |
| `data/db/RunnelDatabase.kt` | Room 数据库与 DAO（事务一律走 `db.inTransaction {}`） |
| `sync/SyncEngine.kt` | `SyncEngine`、`SyncWorker`、`Opml`、`IconFinder`、`isPublicCleartext`、`DemoData`/`DemoBackend` |
| `sync/greader/GReaderBackend.kt` | Google Reader API 客户端与 FreshRSS/Miniflux 同步实现 |
| `sync/local/LocalBackend.kt` | 本机订阅源抓取（条件请求 304）、RSS/Atom/JSON Feed 解析与同步 |
| `content/ArticleProcessor.kt` | HTML 清洗/摘要/srcset 挑图、`PageVideo`、`FullTextFetcher`、`ReaderImageCache`、`OfflineImages` |
| `perf/PerfMonitor.kt` | `RefreshRate`、`PerfMonitor`（JankStats、点击诊断日志） |
| `ui/nav/Navigator.kt` | 自写页面栈（保留栈顶三层）、`Route`、`ReaderSession`、`SwipeBackGuard` |
| `ui/components/Bars.kt` | 顶/底栏、`LargeTitleList`、`SheetHost`/`SheetPages`、长按菜单、上拉组件、设置表单行、图标 |
| `ui/home/HomeScreen.kt` | 账号列表 `AccountsScreen`、账号首页 `HomeScreen`、添加/编辑订阅表单 |
| `ui/list/ArticleListScreen.kt` | 文章列表（快照、分组、筛选、侧滑、长按、上拉）、全局搜索 `SearchScreen` |
| `ui/reader/ReaderScreen.kt` | 阅读页、`WebViewPool`、`ReaderHtml`、阅读样式面板、长按存/分享图片 |
| `ui/settings/SettingsSheet.kt` | 设置弹窗、`AppIcon`（activity-alias 换图标）、开源许可页 |
| `ui/login/LoginScreen.kt` | 添加账号服务列表与服务器登录表单 |
| `ui/theme/Theme.kt` / `ui/Format.kt` | 主题色板、`Motion` 弹簧参数 / 时间格式化与文章分享/打开动作 |

- **新增设置**：全局设置改 `ArticleRepository.kt` 的 `Settings`（JSON 序列化自动读写）与 `SettingsSheet.kt`；账号级设置改 `AccountSettings` 与 `AccountPage`。
- **同步策略**：`SyncMode.ON_START`（文案“打开时”）严禁注册后台 WorkManager 任务；冷启动立即同步，后台切回前台按 `SyncEngine.FOREGROUND_SYNC_COOLDOWN_MS`（1 小时）冷却同步；`BACKGROUND` 为 1–6 小时后台周期同步 + 打开/切回前台 1 小时冷却补刷。

## 4. 待办

1. 首页全局搜索 UI（`SearchScreen`）按新风格翻新。
2. 阅读页顶栏/底栏随滚动自动隐藏。
3. 图片点击全屏查看；文件夹直接改名/删除。
4. 接入 Feedly 等更多服务（实现 `AccountBackend`）。

## 5. 关键坑

- **Compose 回调闭包**：禁止读组合期局部变量（如 `val built = state.built`），回调内只读状态对象的实时属性。
- **短列表回弹**：Compose 列表可滚动才触发回弹，`LargeTitleList` 末尾垫高 1px 不可删。
- **阅读页防跳篇**：`VerticalPager` 必须保留 `LocalBringIntoViewSpec = NoBringIntoView`，避免 WebView 获焦后 `requestChildRectangleOnScreen` 意外翻页。
- **视频全屏不重载**：`ReaderHtml` 上下留白通过脚本改 CSS 变量，不要放进 HTML `remember` key。
- **数据库事务**：`db.inTransaction {}` 块内只调 Room suspend DAO，不能跨线程挂起等待。
- **页面转场**：`Navigator` 转场期间 `transitioning = true`，新 `push`/`pop`/`replaceTop` 会被忽略。
- **本地测试**：模拟器优先用 API 36（API 36.1 易崩 SurfaceFlinger）；查阅读页 WebView 用 `isAttachedToWindow` 而非 `isShown`，点底部面板前先 `waitForIdle()`。
- **其他**：Miniflux 添加内网订阅会返回 HTTP 500；“保留已读 = 不保留”会在下次同步清理所有已读且未星标文章；不做 Bionic Reading 与跨账号合并显示。
