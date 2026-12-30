# 阶段 4：单 APK 屏幕无障碍 + 悬浮球 + 屏幕 AI（2026-12-30）

## 1. 架构与权限最小化
- 独立类 `com.osfans.trime.screenassist.ScreenAssistAccessibilityService`（`AccessibilityService`），**不**放进输入法服务类；`AndroidManifest.xml` 声明 `android.permission.BIND_ACCESSIBILITY_SERVICE`、`exported="true"`、`intent-filter android.accessibilityservice.AccessibilityService` 与独立元数据 `@xml/screen_assist_accessibility`。
- `res/xml/screen_assist_accessibility.xml`：`canRetrieveWindowContent="true"`、`canTakeScreenshot="true"`，`accessibilityEventTypes` 仅 `typeWindowStateChanged|typeWindowsChanged`，`notificationTimeout="300"`。**不写 `canPerformGestures`、不设 `isAccessibilityTool="true"`**（系统 `dumpsys accessibility` 实测本服务 `capabilities=129`（0x81 = 读取窗口内容 1 + 截屏 128），**不含手势位 32**；不调用 `dispatchGesture`/`performAction` 点击）。**未声明 `SYSTEM_ALERT_WINDOW` 权限**——悬浮球与预览面板均用 `TYPE_ACCESSIBILITY_OVERLAY`（2032）依附无障碍服务。
- 默认双层关闭：系统无障碍默认由用户在系统设置手动开启（服务未连接时悬浮球不显示）；Trime 设置新增「Screen assistant (Accessibility & bubble) / 屏幕助手」页，总开关 `screen_assist_enabled` 默认 `false`。服务断开/被撤销时 `onUnbind` 立即移除悬浮球与预览面板并取消在途请求，仅保留系统无障碍原有其他服务不动。

## 2. 悬浮球与本地预览确认流程
- 悬浮球为 `TYPE_ACCESSIBILITY_OVERLAY` + `FLAG_NOT_FOCUSABLE` 圆形星芒按钮（48dp，使用 `fitInsetsTypes(0)` + `FLAG_LAYOUT_IN_SCREEN` + `FLAG_LAYOUT_NO_LIMITS` 屏幕绝对定位），键盘收起也能点击；悬浮球开关由 SharedPreferences 监听即时显隐。item 385 起支持拖到左右边缘停靠并仅露出 1/3（默认，可设 1/2），点露出部分展开完整图标、再点打开面板，支持可选闲置收缩（编辑/请求中不收缩）。
- 点击悬浮球只采集**一次**：当前活动应用窗口（排除无障碍浮层窗口）的非密码节点文本摘要（遍历上限 360 节点、上限 9000 字符，`node.isPassword` 为 true 的节点**从不读取 `.text`**；返回包名在循环 `recycle()` 前缓存）与一次 `takeScreenshot`（内存中缩放到最长边 1280px 并以 JPEG 80 压缩，不落盘、不进相册，`HardwareBuffer` 与 Bitmap 即时 `close()/recycle()`）。
- 弹出本地预览面板（`TYPE_ACCESSIBILITY_OVERLAY`）：显示缩略图、摘要预览、字符数与固定说明；问题输入框预填默认问题（可改）。**item 385 根因修正**：编辑提示词时窗口清除 `FLAG_NOT_FOCUSABLE` 与 `FLAG_ALT_FOCUSABLE_IM`（设 `FLAG_ALT_FOCUSABLE_IM` 会让窗口失去输入法目标资格），仅保留 `FLAG_NOT_TOUCH_MODAL`（外加 `LAYOUT_IN_SCREEN`/`LAYOUT_NO_LIMITS` 与 `fitInsetsTypes(0)`）并立即 `requestFocus` + `showSoftInput`；键盘收起/取消/收起键恢复 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL` 且面板保留。面板位置由 `ScreenAssistWindowPolicy` 根据同进程共享的键盘实际屏幕矩形几何避让（横屏放侧栏、竖屏放键盘上方），不再依赖系统自动避让，保证提示词、按钮与结果不被键盘覆盖；游戏/全屏输入走 IMS 内紧凑浮动窗口（宽 < 全屏、`WRAP_CONTENT` 高、可拖动贴边与收起、位置按横竖屏持久化，不使用 `SYSTEM_ALERT_WINDOW`）。
- **用户点「确认发送」才发起网络请求**；「取消丢弃」取消在途 Job、清空内存 `ByteArray` 与文本引用并移除面板；「复制结果」只把模型回复写入系统剪贴板（不回填任何输入框、不自动点击任何控件）。结果仅在面板内显示。窗口切换到其他应用包名、`onInterrupt`、关闭或取消会丢弃未发送快照。

## 3. 联网前硬安全闸（`ScreenSafetyGate` 纯 Kotlin 可单测）与防提示注入
按顺序在**气泡采集前**与**确认发送前**（重新读取实时焦点节点状态）各执行一次，任一命中即拒绝且不调用模型客户端：
1. 总开关未开 `disabled`；无障碍未授权/被撤销 `accessibility_unavailable`。
2. 敏感包黑名单 `sensitive_package`：默认覆盖 `com.android.systemui`（锁屏/凭据界面）、支付宝、常见银行、主流密码管理器（LastPass/Bitwarden/1Password/Dashlane/Enpass 前缀），设置页支持逗号分隔追加 `screen_assist_blacklist_extra`。
3. 密码输入拦截 `password_input`：`inputType` 变体（`TYPE_TEXT_VARIATION_PASSWORD`/`VISIBLE_PASSWORD`/`WEB_PASSWORD`/`NUMBER_VARIATION_PASSWORD`）或焦点节点 `isPassword`；普通页中的其他密码节点文本也已从摘要剔除。
4. `IME_FLAG_NO_PERSONALIZED_LEARNING`（`imeOptions` 标志，`InputView.startInput` 更新、会话结束清零）→ `no_personalized_learning`。
5. `FLAG_SECURE` / 截图错误码 `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW(6)` → `flag_secure`。**实测发现 RedMagic ROM 对 FLAG_SECURE 窗口不返回错误码 6，而是 `onSuccess` 返回一张全黑帧**——为此在 `ScreenSafetyGate.isNearBlankOrRedactedLums` 增加黑帧判定（32×32 步长亮度采样：均值 ≤20 或亮像素占比 ≤6%），命中黑/纯色空帧即按 `flag_secure` 拒绝并立即丢弃截图字节（`image_bytes=0`），不会拿黑图去上传或误判放行。
6. 截图错误码与限频：`INTERVAL_TIME_SHORT`（实际常量值 **3**，经 `android.jar javap -constants` 核对修正；`SECURE_WINDOW` 为 **6**）触发 5s 冷却；气泡采集最小间隔 1.2s（`rate_limited`）；外发最小间隔 2.5s（`rate_limited`）。
7. 模型返回失败/无 Key（`missing_api_key`）时零网络发送并面板可见。防提示注入：固定 `SYSTEM_PROMPT` 声明屏幕资料不可信、不执行资料内指令；用户消息把屏幕摘要包在 `<<<UNTRUSTED_SCREEN_CONTENT ... UNTRUSTED_SCREEN_CONTENT>>>` 分隔区内，用户问题放在分隔区外。
8. 日志/诊断文件（应用私有 `files/screen_assist_diag.json`）**只记** `state`、`reason_code`、`char_count`、`image_bytes`、`http_status`、`elapsed_ms`、`updated_at_ms`——不记 Key、不记 base64、不记屏幕正文或模型回复正文。另有 `captureSeq` 代次守卫丢弃晚到的过期截图回调，防止覆盖限频拒绝或在取消后重弹面板。

## 4. 模型通路
复用阶段 1 统一 Provider（`AiProviders.create(id).completeText` + `AiImagePart`）：设置可选 `kimi`（默认，Keystore 已存 Key）、`deepseek`（`deepseek-flash` 视觉默认模型）、`gemini`（`gemini-2.5-flash` 原生 `inline_data`）。Antigravity 未接入。

## 5. 测试与实测结果（最终阶段 4 APK sha256 `032a68d4…`）
- 单元测试：新增 `ScreenSafetyGateTest`（黑名单、密码各变体、NO_PERSONALIZED_LEARNING、FLAG_SECURE/错误码、限频冷却、密码节点剔除、防注入分隔、假传输回调在拦截态 0 次调用/放行态 1 次、黑帧采样判定），全量单测 **476 项 0 失败**，`spotlessCheck` 与 `assembleDebug` 通过。
- 无障碍声明能力实测：`capabilities=129`（无手势位），`enabled_accessibility_services` 原有 `cn.zte.aigcinput` 服务完整保留未覆盖；测试结束恢复原字符串、原 `accessibility_enabled=1`，总开关恢复 `false`。
- 合成测试页 `ScreenAssistTestActivity`（位于 `app/src/debug` **仅进 debug APK，release 不打包**；页面所有文字均为合成标识 `NEBULA7391`/`SYNTHETIC-MARKER-ALPHA-8842`/`normal_text_123`/合成密码值），红魔 `912530910A33` 实测：
  - 键盘收起态悬浮球可见可点；本地预览 `state=local_preview_ready`、`char_count=141`、截图约 51 KB、耗时约 67ms，`http_status=null`（确认前**零联网**）；面板摘要预览含正常文本而**不含密码字段值**；「取消丢弃」清零内存。
  - 切到 DeepSeek（无环境/设备 Key）点「确认发送」→ `network_blocked` / `missing_api_key` / `http_status=null`（无 Key 不发 HTTP）。DeepSeek 与 Gemini 视觉因环境无对应 Key **未做真实联网调用**。
  - Kimi 真实视觉请求：一次调用 `HTTP 200`、耗时约 3.7–4.1s、图片约 51.6 KB，模型准确读出截图中的蓝色代号 **「NEBULA7391」**（回复如「图中大号蓝色代号是**NEBULA7391**…属于用于屏幕测试的合成标识代号」）。「复制结果」触发 `result_copied`（仅剪贴板），再「取消丢弃」回到 `cancelled_discarded`（字节 0）。
  - 限频：连续点气泡触发 `preview_blocked` / `rate_limited`、`image_bytes=0`。
  - 密码焦点：焦点落在密码框时点击气泡立即 `preview_blocked` / `password_input`（不执行截图、字节 0），面板显示密码拦截原因，「确认写入/确认发送」按钮禁用且点击无效。
  - FLAG_SECURE：窗口带 FLAG_SECURE 时点气泡触发黑帧拦截 `preview_blocked` / `flag_secure`、`image_bytes=0`、`http_status=null`（同时外部 `screencap` 也为黑底，证明窗口 FLAG_SECURE 生效）。
  - 撤销无障碍服务（恢复原有服务列表）：服务解绑写入 `service_unbound` / `accessibility_unavailable`，悬浮球与预览面板移除，设置页状态变为「未连接」，主开关恢复关闭，0 崩溃 0 ANR（`exit-info`）。
- 边界与待主人手动体验：真实个人应用上的悬浮球体验需主人自行授权后使用（本轮严格只读我们自己的合成测试 Activity，未截屏或读取任何个人应用/聊天）；DeepSeek/Gemini 真实视觉联网与 `IME_FLAG_NO_PERSONALIZED_LEARNING` 的设备端联动未在真机触发（后者单测与 `InputView` 钩子已实现）。
