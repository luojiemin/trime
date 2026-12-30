# AIEFF IME 功能检查点存档说明（2026-12-30）

本文档随检查点 commit 入库，汇总此前长期未提交、现已完成真机验证的成果，便于后续逐阶段存档时对照。
详细本机测试台账与截图保留在本机仓库外层目录（不入库），见文末「本机证据位置」。

## 1. 本检查点覆盖的功能阶段

1. P0「新增待办」崩溃修复
   - 根因：`TodoWindow`（`BoardWindow` 的非 AppCompat `ContextThemeWrapper` 上下文）使用了 `androidx.appcompat.app.AlertDialog`，触发 `IllegalStateException: You need to use a Theme.AppCompat theme`。
   - 修复：改用框架 `android.app.AlertDialog`，正按钮自定义点击逻辑，`MarkdownTodoParser.normalizeTodoInput` 规范化文本，空白输入不写入文件。

2. P1 跑马灯与工具栏可配置
   - 跑马灯三项开关（Obsidian 设置页）：状态信息（默认开）、未完成待办摘要（默认开）、已完成待办摘要（默认关）。
   - 全关或空状态时回退到状态提示文字，保证跑马灯不空白；已完成开关只过滤显示，不修改或删除 Vault 文件。
   - 工具栏「润色」与「剪贴板」可见性开关（虚拟键盘设置页）：默认隐藏润色、显示剪贴板，切换即时生效。`Toolbar_clipboard` 复用既有 `clipboard_window` 命令与 `ClipboardWindow`。

3. P2 代码键盘与四 Mode 板窗口
   - 参考公开 Coding Keyboard Adfree（包 `com.ajay.paidCk`）键位设计：代码键盘单层提供 `Esc`、独立 `Del`、数字直达、四方向 `←↑↓→`、`Tab`、常用括号与编程符号直出。未复制专有资源。
   - 进入代码模式设置 `ascii_mode=true`，离开恢复原 `ascii_mode`。
   - 时间键短按插入时间，长按循环格式（日期+时分 / 纯日期 / 带秒时间）。

4. P3 Kimi 问AI 与流式卡片
   - 工具栏 `问AI`（`kimi_ai`）与 `润色` 走 `AiCardController` / `KimiClient` SSE 流式请求，模型显式 `k3.2-flash`。
   - API Key 存于 Android Keystore 加密存储（`KimiKeyStore`）或运行时环境变量 `KIMI_API_KEY` 读取，代码与仓库内无硬编码明文密钥；错误信息经脱敏处理。
   - 卡片提供关闭/替换/追加入工确认；输入上下文切换取消请求。

5. P4 语音、词库与本轮功能扩展
   - **语音**：接入系统 `SpeechRecognizer` + `RecognitionListener`，无第三方大型依赖。默认 `zh-CN` 主语言 + `zh-CN, en-US` 偏好列表（可在 `Voice / speech recognition` 设置中文+英文 / 仅中文 / 仅英文）。
     - 入口按主人最新口径：点击/长按语音入口进入即开始识别；最新空格方案中空格短按仍输入空格，**空格长按进入语音并立即开始识别**，顶部工具栏不再重复放语音按钮。
     - 停止等待最终结果一次性上屏，取消不上屏，切走 Mode 或关闭键盘停麦；未授予 `RECORD_AUDIO` 或服务不可用时在面板红字显示原因。透明桥接 `VoicePermissionActivity` 负责运行时权限申请。
   - **方案清单精简**：`SchemaListPolicy` 统一维护活跃 `schema_list` 为 `rime_ice`（雾凇全拼）、`double_pinyin`（自然码双拼）、`luna_pinyin`（繁体朙月拼音）、`melt_eng`（英文 Easy English Nano）、`wenyan_poem`（可选文言诗句）。`luna_pinyin_simp` 资源保留但不再出现在方案菜单。
   - **英文补全与中文词库**：`melt_eng` 加入 `schema_list`；上游 `iDvel/rime-ice` 核对版本为 commit `1b6b7d8f02889df9a7fb17e6597bcb4b3835c8f9`（2026-12-23），与本地 `cn_dicts`/`en_dicts` 一致。新增独立扩展词表 `cn_dicts/aieff_ext.dict.yaml`（挂载于 `rime_ice.dict.yaml`），不覆盖上游表与 `custom_phrase`。
   - **自然码形义辅码**：`zrm_aux_*` Lua 扩展与词码表挂载于 `double_pinyin`，含许可文件。
   - **传统 QWERTY 与 OB 路径**：`default` 26 字母为标准 QWERTY 排列，a 长按全选、x/c/v 剪切复制粘贴长按；移除旧底部三键分发栏，待办工具栏短按开面板、长按写默认 Inbox；待办面板含「存日记 / 刷新 / 新增待办 / 选 Vault」。日记与 Inbox 支持 Vault 内安全相对路径（拒绝绝对路径、`..`、反斜杠等）。
   - **文言诗句本地检索 MVP**：`wenyan_poem` 使用公版古典诗词/文言名句 144 条（原文 Public Domain，整理与拼音/标签 CC0 1.0，许可见 `wenyan_poem_LICENSE.txt`）。主 `script_translator` 挂 `wenyan_poem` 静态词表（整句拼音、主题词拼音、作者拼音编码），次级 `script_translator@pinyin_fallback` 挂 `rime_ice` 做普通全拼兜底。本地规则检索，不等同 AI 语义理解。
   - **Z/B/N 与 Shift 文本选择**：打字键盘 Z/B/N 长按分别选光标所在词/句/段（`BreakIterator` + 换行段落边界，删除 Z 原反引号与 B 原 `~` 长按）；长按 Shift 进入带键盘内提示横幅的选择模式，H/J/K/L 分别向左/下/上/右扩展选区（基于 `InputConnection.setSelection` 锚点/活动端追踪），非 HJKL 键不改写文本或选区；按 Esc、再长按 Shift 或切输入会话退出，短按 Shift 大小写不变。

## 2. 测试与验证摘要

- 本检查点工作区（提交前复跑确认）：根 `spotlessCheck`、`:app:testDebugUnitTest`（434 个用例，0 failures / 0 errors / 0 skipped）、`:app:assembleDebug` 全部通过；构建使用 SerialGC 低内存参数。
- 红魔（NX809J / Android 16）真机验证（只用隔离测试目录 `TrimeTestVault`）：最终 APK SHA-256 `212e1dc2c54590961c0eb3dd64f2f8bf01579ed38c875f26b7cb95a8a0b605fe`，上述方案精简、文言 8 例与回退、空格短/长按语音、Z/B/N 与 Shift 精确选区偏移断言、代码键盘回归、26 键 QWERTY、OB 增删存日记、剪贴板复用、问AI 卡片均实测通过，装机后 `exit-info` 0 `APP CRASH`/`ANR`。
- 未实测边界：环境无法注入真人说话音频，语音识别服务返回 `ERROR_NO_MATCH=7`；未声称真人语音转文字上屏通过，需主人对手机实测。

## 3. 本机证据位置（有意不入库）

以下本机文件位于仓库外层或体积较大/含本机测试台账，不随本 commit 提交：

- 完整测试台账 `F:\AI\ime\PLAN.md`（仓库外层目录，含本机路径、各轮测试记录与历史日志索引）。
- 屏幕无障碍与悬浮球调研 `F:\AI\ime\docs\screen-ai-model-research-20261229.md`（仓库外层目录，仅调研未实现屏幕服务）。
- 本机构建/验证日志与截图（`F:\AI\ime\build-next.log`、`F:\AI\ime\redmagic-next-*.png`、`F:\AI\ime\redmagic-next-verify.log` 等，体积大且属于运行产物，不入 Git）。

## 4. 后续逐阶段存档规则

- 每个独立功能阶段在测试通过后再单独 commit，并按当时主人授权执行 push。
- 提交前必扫密钥/个人数据，排除 APK、`build/`、日志、截图、`hs_err`、临时脚本与 `local.properties`。
- 本存档仅授权当前检查点提交与非强推 push，不授予未来自动 push 的永久权限。
