# 阶段 1：统一模型 Provider 与文言 AI 语义候选（2026-12-30）

## 1. 统一 Provider 抽象

- 接口：`ime/ai/provider/AiProviderTypes.kt` 的 `AiChatProvider`，请求 `AiChatRequest`（模型、系统提示、用户文本、可选 `AiImagePart` 图片列表、`jsonMode`、`reasoningEffort`），返回现有 `KimiStreamEvent` 流（复用 `KimiStreamReducer` 状态机）。
- 支持提供方（`AiProviderId`）：`KIMI`、`DEEPSEEK`、`GEMINI`。**不包含、也不接入 Antigravity**（遵循官方条款禁止将 Antigravity 订阅/OAuth 用于第三方 IME 推理）。
- Kimi：`KimiChatProviderAdapter` 在无图片时直接复用已验证的 `KimiClient` 纯文本通路；带图片（后续阶段屏幕视觉）走 `OpenAiCompatProvider` 多模态请求。默认 `k3.2-flash`、`reasoning_effort = "low"`。
- DeepSeek：OpenAI 兼容 `https://api.deepseek.com/chat/completions`，默认模型 `deepseek-flash`（官方当前视觉与文本均支持的模型，见调研 §2）；请求体显式 `thinking: {"type":"disabled"}` 以降低时延，不传 `temperature`/`presence_penalty` 等思考模式无效参数；SSE 解析复用 `KimiSseParser` 只读 `content`、忽略 `reasoning_content`。
- Gemini：官方原生 REST `streamGenerateContent?alt=sse`（`https://generativelanguage.googleapis.com/v1beta/models/<model>:streamGenerateContent?alt=sse`），默认模型 `gemini-2.5-flash`（非预览硬编码型号）；密钥放请求头 `x-goog-api-key` 而非 URL；支持 `inline_data` 图片输入与 `responseMimeType: application/json`；解析器跳过 `thought: true` 的思考片段，处理 `promptFeedback.blockReason` 安全拦截。
- 错误与日志：所有传输错误经 `sanitize(message, apiKey)` 把 API Key 替换为 `***` 并截断 200 字；不记录图片 base64、不记录完整正文。模型 ID 经白名单正则 `[A-Za-z0-9._-]{1,80}` 校验防止路径注入。

## 2. 独立 Keystore 密钥与设置页

- `ProviderKeyStore`：Kimi 委托既有 `KimiKeyStore`（保留用户已保存的 Kimi Key 与别名 `trime_kimi_api_key_v1` 完全兼容）；DeepSeek/Gemini 使用各自独立的 Android Keystore AES/GCM 密钥别名 `trime_<provider>_api_key_v1` 与独立偏好字段加密保存。
- 设置入口：主界面「Kimi AI settings」（沿用原入口）新增：
  - 默认 AI 提供方（问AI/润色）：`ai_chat_provider`（默认 `kimi`）。`AiCardController` 按所选 Provider 路由，状态行显示 `provider=<名称>`。
  - DeepSeek / Gemini 各自的 API Key 输入弹窗（密码框显示，保存后摘要只显示 `已配置（••••尾号）`）、Base URL 和模型配置。
  - 文言诗句 AI 语义候选开关（`wenyan_ai_enabled`，**默认关闭以节省额度**）与文言 AI 提供方（`wenyan_ai_provider`，默认 `kimi`）。

## 3. 文言 AI 语义候选规则与 UI 区分

- 本地典籍离线候选：原有 `wenyan_poem` 144 条本地词表与 `script_translator` 离线可用；`wenyan_poem.schema.yaml`（v1.2）本地候选注释格式为 `本地典籍`（同时 AI 候选条前导标签明示 `本地典籍见上:`）。
- AI 语义候选：当用户切到「文言诗句」方案、开启设置开关并输入拼音时，`WenyanAiEngine` 触发防抖（650ms）请求模型：
  - 要求严格 JSON `{"items":[{"text","source","meaning","type"}]}`（解析器兼容代码块围栏与前后杂文本提取 JSON 对象）。
  - `type` 为 `quote`/`allusion` 归为 `QUOTE`（UI 标签 `AI引文`）；`style`/`imitation` 等归为 `STYLE`（UI 标签 `AI仿古/生成`）。
  - 防伪造出处：本地校验函数将候选正文与本地 144 条典籍比对；AI 引文未经本地语料验证时标签强制显示 **`AI引文·待核`**，且 `sourceLabel` 显示 **`出处待核`**，不把模型给出的未验证出处当事实展示。解析失败或网络失败回退本地候选，不影响输入。
  - 只作为候选：AI 结果在键盘上方的横向候选条中以 chip 显示（`本地典籍见上:` / `AI引文…` / `AI引文·待核…` / `AI仿古/生成…`），**只有用户点击 chip 才 `commitText` 上屏**，从不自动替换输入框文本。点击时先清组合态再提交，避免残留拼音。
  - 取消/过期/缓存/限频/上限：新查询取消旧 Job 并递增代次，迟到响应因代次不符丢弃；重复查询在 Loading 中合并；LRU 缓存最多 50 条、TTL 10 分钟（相同查询命中缓存不重复联网）；两次真实网络请求最小间隔默认 2 秒；候选上限默认 5 条（硬上限 8）。切离文言方案或输入会话结束时自动取消并隐藏。

## 4. 测试与真实请求边界

- 离线单测（新增 18 个，全量共 452 个 0 失败）：
  - `ProviderStage1Test`：Provider 白名单无 Antigravity、模型名防注入、Kimi/DeepSeek 参数差异（`reasoning_effort` vs `thinking.disabled`、无 `temperature`）、多模态 `image_url` base64 格式、Gemini 原生 body/URL/安全拦截/跳过 `thought` 解析；用假 `HttpURLConnection` 测传输流、401 错误 Key 脱敏、Gemini `x-goog-api-key` 请求头与 URL 不含 Key、协程取消触发 `disconnect()`。
  - `WenyanAiCoreTest`：JSON/围栏/夹杂文本/坏 JSON 解析、本地 144 条词表读取、`待核` 与出处隐藏规则、去重与候选数上限；假 `fetcher` 测防抖合并、取消与过期响应丢弃、缓存命中与过期重取、无网络 IOException 回退、非 JSON 回退、禁用开关零请求、限频间隔生效。
- 真机验证（红魔 `912530910A33`）：安装构建 sha256 `7a020149…` 完整跑通以下流程，随后仅将前导标签字符串改为 `本地典籍见上:` 重建（新 APK sha256 `b75e1e84…`，未再改逻辑）：
  - AI 开关关闭时本地 `jutouwangmingyue` 离线候选上屏 `举头望明月`；设置页开关 ON/OFF 持久化验证通过（截图 `redmagic-ai-s1-provider-settings-*.png`、`redmagic-ai-s1-local-offline-cands.png`）。
  - 开启后用真实设备 Keystore 中已存 Kimi Key，输入现代主题拼音 `xiangnian`（非本地主题编码）：约 1 个真实请求返回 AI 候选，截图 `redmagic-ai-s1-wenyan-ai-cands.png` 显示 `AI引文·待核｜日日思君不见君` 等 chip；点首个 chip 后字段精确为 `日日思君不见君` 且无拼音残留（截图 `redmagic-ai-s1-wenyan-ai-committed.png`）。
  - Kimi 纯文本问AI 回归通过（`hi` 不变，截图 `redmagic-ai-s1-askai-kimi-regress.png`）。全阶段真机共 **2 次**小额 Kimi 请求；装机后 `exit-info` 无 APP CRASH/ANR。
- **未做真实请求的项**：环境变量 `DEEPSEEK_API_KEY` 与 `GEMINI_API_KEY` 在本机均不存在（进程与用户级环境变量均检查为 absent），按任务规则 DeepSeek 与 Gemini **未做真实联网请求**，仅做假客户端/假连接单测与设置存储逻辑验证。
