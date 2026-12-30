# AI 统一会话、追问、问历史与回答档位使用说明（item 387）

## 1. 入口与三档长度

- 键盘工具栏「问AI」：进入统一会话卡片。屏AI「问屏幕 / 问文字 / 问历史」三个 Tab 与键盘问AI共用同一套本地会话模型与历史存储。
- 回答长度在「Kimi AI settings → AI 回答长度偏好」设置（键盘卡片顶部「简洁 / 标准 / 详细」按钮也可循环切换同一全局设置）：
  - **简洁**：短段落或 3–6 个要点，直奔结论。Kimi 预算 `2048` tokens；DeepSeek `1024` tokens（thinking disabled）；Gemini `maxOutputTokens=2048`、`thinkingBudget=0`。
  - **标准（默认）**：先给结论再分要点说明，结构清楚、内容适量。Kimi `4096`（`reasoning_effort=low`）；DeepSeek `2048`；Gemini `maxOutputTokens=4096`、`thinkingBudget=1024`。
  - **详细**：包含背景、步骤、例子与注意事项（按问题适用程度组织）。Kimi `8192`；DeepSeek `4096`；Gemini `maxOutputTokens=8192`、`thinkingBudget=2048`。Kimi 的思考 token 与正文共用 `max_tokens`，所以各档给 Kimi 留出额外推理空间。
- 「继续展开」按钮是一次手动触发的追问（补充背景/步骤/例子/注意事项），不是每轮都开高预算，因此比始终拉高 token 更省成本。
- 「深入模式」默认关闭。开启后在 Kimi 用 `reasoning_effort=high`、预算最高 `12288`；DeepSeek 开启 `thinking: enabled`、预算最高 `12288`；Gemini 提高 `thinkingBudget` 并保证 `maxOutputTokens` 大于思考预算。开启时界面明确提示「深入模式：预计更慢/更耗额度」；失败卡片提供「重试」。空正文不会当成功答案展示。

## 2. 继续追问、截断续答与原文安全

- 键盘卡片在会话内继续追问方式：
  - 在下方宿主输入框输入追问问题，点卡片「输入框追问」；
  - 点「继续展开」展开上一条回答；
  - 点「问历史」打开任意历史会话后接着追问。
- 当模型返回 `finish_reason=length`（Kimi/DeepSeek）或 `finishReason=MAX_TOKENS`（Gemini）时：
  - 状态明确显示「回答被长度截断」，不把半段标记为完整答案；
  - 显示「继续」按钮，点击后携带上一轮部分正文并让模型从断点直接续写，本地合并成完整一条 assistant 消息；
  - 若续写再次截断，「继续」仍可继续点。
- 若小预算被思考耗尽导致正文为空，显示为 `length_empty` 失败（非空正文成功），提示重试或切更详细档。
- 历史追问**绝不自动替换输入框原文**；原文只在你主动点「替换 / 追加 / 复制」时操作。输入框切换焦点/字段变化会关闭当前卡片并递增会话保护代次，迟到响应不写新字段也不写历史库。

## 2A. 屏AI「问文字」页面上下文优先级与发送前预览（主人补充）

- 「问文字」不截图，纯文本回答当前页面相关内容，上下文按优先级选择：
  1. **选中文字**（chip 显示 `选中文字`）：通过 `AccessibilityNodeInfo.textSelectionStart/End` 合法选区范围提取（非密码节点优先；无有效区间时回退非密码 `isSelected` 选中项），默认提示词「解释一下」直接作用于这段选中文字；
  2. **当前页面**（chip 显示 `当前页面`）：无有效选区时，优先取焦点附近文字（最多 2,000 字），再补当前可见安全文字摘要并去重；
  3. **仅提问**（chip 显示 `仅提问`）：页面无可用安全文字时只发你的手动问题。
- 上下文有硬预算：单轮选区/页面上下文最多 **6,000 字**，问题最多 **500 字**；节点遍历上限仍为 360 节点、单节点文本 160 字摘要，绝不无界整页外发。密码节点从不读取 `.text`，`FLAG_NOT_FOCUSABLE` 密码节点（`isPassword` 或密码 inputType）连同无痕 `NO_PERSONALIZED_LEARNING`、默认/自定义黑名单在发送前硬拦截，且被拦会话不入库。
- 发送前面板提示词下方实时显示**来源 chip（来源 + 上下文字数 + 问题字数）与可折叠预览**（默认显示前 60 字折叠预览，点预览区展开/折叠查看完整预算内上下文）；点来源 chip 可重新读取当前页面选区/文字刷新预览。
- 发送后首轮问题与上下文包装进不可信分隔区（经 `ScreenPromptBuilder` 防注入转义）存入本地会话纯文字历史；同一会话后续追问只发新问题、沿用会话已存的脱敏文字上下文且不带截图，也能在「问历史」中搜索并打开继续追问。

- **「更新屏幕快照」按钮仅在「问屏幕」模式显示和允许调用**（`ScreenTextContextPolicy.isSnapshotRefreshAllowed`）；在「问文字」与「问历史」下隐藏并清空待刷新标记，不会用快照覆盖「问文字」的选区/页面文字语义。

## 3. 屏AI 追问与屏幕快照规则

- 屏AI 面板在「问屏幕」「问文字」旁新增「问历史」Tab。
- 点悬浮球打开面板仍自动聚焦提示词并弹出键盘（游戏/全屏时弹紧凑浮动键盘）；面板与键盘几何避让保证文字和结果可见。
- 同一会话内继续追问：
  - 「问屏幕」首轮可以把经安全闸允许的截图发送给模型，但**本地会话只保存脱敏文字摘要**（不保存截图与 base64）；
  - 后续追问默认**沿用历史中的脱敏文字上下文，不自动重复上传旧截图**；
  - 需要最新画面时先明确点面板下方「更新屏幕快照」，本地更新预览后输入问题点「发送」，本轮才带新快照（`UPDATE_SNAPSHOT`），后续轮又回到纯文字上下文。
- 发送前每次都重新执行安全闸：密码框/密码节点、`FLAG_SECURE`、`IME_FLAG_NO_PERSONALIZED_LEARNING`（无痕/不个性化学习）、默认或自定义敏感应用黑名单、总开关/无障碍未授权均硬拦截。

## 4. 「问历史」管理与本地存储

- 屏AI「问历史」Tab 和键盘问AI卡片「问历史」按钮均可查看同一批历史（来源标签区分「键盘问AI / 问屏幕 / 问文字」，并显示预览、provider/model、时间与截断/错误标记）：
  - 屏AI 顶部搜索框实时按标题或正文过滤；键盘卡片历史视图可用「用输入框词筛选」（受 InputPrivacyGuard 保护，密码/无痕框不读筛选词）。
  - 点条目打开会话继续追问；右侧「删除」删除单条；「清空历史」需在 4 秒内**再点一次确认**，仅删除 AI 历史库，不影响输入框、剪贴板数据库或 Vault。
- 本地存储位置：应用私有目录 `filesDir/ai_history/ai_chat_history.json`（`kotlinx.serialization` + 原子移动替换写入，损坏文件回退为空列表不崩溃）。
- 默认只存文字（消息 role/content、截断/错误/finishReason 状态、provider/model、标题与时间），不存截图、图片 base64、API Key 或密码节点。存储前还会清洗误粘贴的 `data:image/...;base64`、长 base64 串及 `sk-/pk-`/`AIza` 样式密钥为占位符。
- 默认保留期 **30 天**（可选 `7 天 / 30 天 / 永久`，在 Kimi AI 设置页「AI 历史会话保留期」修改）。容量上限默认 **100 个会话 / 约 50 万字**，超出时按 `updatedAtMs` 最旧优先确定性淘汰（同时间按 `sessionId` 排序），过期清理同样在读写时执行。
- 历史仅本机可见；不自动备份、不导出（导出或备份需主人另行明确授权动作）。被密码/无痕/黑名单/FLAG_SECURE/隐私闸拦截的会话**不入库**。


## 5. 状态提示优先级与历史搜索键盘行为（2026-12-31 vivo 验收补充）

- **拦截原因优先显示**：「问文字」或其他 Tab 被安全闸/黑名单拦截（`plan.allowed=false`）时，面板状态栏优先显示具体拦截原因（如「当前应用包名「…」在敏感黑名单中，禁止读取或上传屏幕」「当前为密码输入，已拦截」），不再被「仅发送你输入的问题」或默认预览文案覆盖；发送按钮同步禁用。
- **问历史搜索框键盘**：点击搜索框与点击提示词共用同一面板编辑状态机与延迟/重试软键盘逻辑，浮层窗口切到可聚焦并拿到窗口焦点后再弹键盘；收起键盘（如按 Back）后自动恢复面板 `FLAG_NOT_FOCUSABLE`（去掉 `FLAG_ALT_FOCUSABLE_IM`）与编辑标记，不残留遮挡游戏的焦点窗口。重开面板时清空上次搜索过滤状态，保证搜索框文本与过滤条件一致。
- **真机验收记录**：已在 vivo（Android 14，serial `10AD152MG6000U2`）对同一最终二进制（代码 commit `84188707b57b1c9509fa10494655da2f7839ae44`）完成 8 组真实 Kimi 验收并全过；663 项 JVM 单测、根 `spotlessCheck`、`:app:assembleDebug` 全绿。验收后默认输入法、无障碍、息屏时长、旋转、权限、本地 AI 历史与已存 Key 密文均恢复原状（恢复报告 `all_ok=true`）。详细耗时、APK SHA-256、截图与 restore JSON 索引见 `F:/AI/ime/PLAN.md` 第 26 节与 `F:/AI/ime/vivo-ai-history-final-summary.json`。


## 6. 退出与快捷启用、翻译、本地生词本与读网页（2026-12-31 新增）

### 6.1 退出与键盘快捷开关

- **面板/悬浮球退出**：面板工具行首位「退出屏幕助手」按钮、或长按悬浮球打开气泡菜单点「退出屏幕助手」，会取消在途请求、恢复窗口 `FLAG_NOT_FOCUSABLE`（清 `FLAG_ALT_FOCUSABLE_IM`）后移除面板、移除悬浮球、设 `screen_assist_enabled=false`。
- 退出**不等于撤销系统无障碍权限**：无障碍服务保持连接但进入真正零事件休眠——退出时会调用 `setServiceInfo` 将 `serviceInfo.eventTypes = 0`、`serviceInfo.flags = 0`，SystemServer 不再向本服务分发窗口变更 IPC（真机 `dumpsys accessibility` 实测 `eventTypes=` 为空）；同时清零截图字节并回收缩略图。重新开启开关时恢复原 `eventTypes`（`typeWindowStateChanged|typeWindowsChanged`）与 `flags`（`flagRetrieveInteractiveWindows`），恢复单个悬浮球、默认提示词与既有历史，不会重复创建服务或面板。
- **键盘工具栏溢出菜单**（`•••`/四宫格菜单）：新增动态状态项 `屏助：启用` / `屏助：退出` / `屏助(需授权)`（另附「翻译选区」「生词本」入口）。已授权时点一下即可启用或退出悬浮球，无需进入主设置；未授权时点一下跳转系统无障碍设置并提示开启服务，不会自动开启 `screen_assist_enabled`。

### 6.2 翻译

- 入口：键盘卡片「翻译」按钮、工具栏溢出「翻译选区」、屏AI 面板工具行「翻译」。目标语言在「Kimi AI settings → 翻译默认目标语言」选择（中英互译自动默认 / 中文 / English），屏AI 面板「译→…」小按钮也可直接循环切换并保存。
- 上下文优先级与对应入口一致：键盘优先选中文本（无选区回退字段文本）；屏AI「问文字」优先选区、其次焦点/当前页文字，屏AI「问屏幕」使用选区/页面安全文字（翻译轮不附截图）。自动中英互译在中文源时译成 English、非中文源时译成中文。
- 译文保留原段落、列表与代码结构，只输出译文不加无关解释；会话来源标记为「翻译」（`mode=translate`），首条本地记录带 `[翻译→目标语言]` 标签。
- 键盘卡片译文支持「复制」「追加」「替换」（隐私闸 + 单次提交 + 原文变更拒绝 + `inputUndoRunner` 撤销记录）和「输入框追问」；屏AI 浮层维持只读宿主原则，提供「复制」和继续「发送」追问。密码/无痕/黑名单拦截路径 0 网络 0 入库。

### 6.3 本地生词本

- 入口：键盘卡片「加入生词本」或屏AI 面板「加入生词本」（需选中单词/短语，≤80 字且非完整句），查看管理用面板「生词本」或键盘溢出「生词本」（也可在设置页进入）。
- 保存词条 `term`、原文语境 `context`、释义 `meaning`、来源 URL/页面标题（有则）与创建时间；若刚翻译完该词，会把当前译文**本地直接带入释义**（不额外联网）。
- 生词本存于应用私有目录 `files/vocab_book/vocab_book.json`（原子写入，默认上限 2,000 条按最近更新淘汰）：**与问历史完全分离，清空 AI 历史不会删除生词本**；不会自动写入个人 Obsidian。
- 「生词本」管理页支持列表、实时搜索、行内编辑释义、确认删除、导出 Markdown（`导出MD`）与 CSV（`导出CSV`，写私有 `files/vocab_book/exports/` 并在界面显示与复制路径）。
- **AI 释义**：默认关闭自动请求；只有手动点该条「AI释义」或在生词本/设置中明确打开「自动AI释义」开关且通过隐私闸（黑名单等复核）时才请求 AI，且结果只更新生词本、`allowPersist=false` 绝不写入问历史。敏感/黑名单语境不发送。

### 6.4 读取指定网页（读网页）

- 入口：屏AI 面板工具行「读网页」→ 输入 `http(s)` 链接（打开栏位自动聚焦 URL 输入框并弹键盘）→ 点「读取预览」。预览阶段只在本地显示网页标题、正文字符数与正文前 600 字预览（0 AI 请求、0 历史写入）。
- 预览就绪后可选「总结 / 解释 / 翻译 / 提问」（「提问」需先在提示词框输入具体问题）发送给模型，来源标签「读网页」（`mode=web_page`）进入统一会话，可继续文字追问（不附图片）。「翻译」按当前默认目标语言规则翻译网页正文。
- 安全与限制：
  - 仅 http/https；阻止 `file/content/data/javascript` 等协议、userinfo 凭据、`localhost`/`.local`、回环/私网/链路本地/ULA/CGNAT IP（含 DNS 解析结果与 IPv4-mapped IPv6、数字变形 IP）；**每次跳转与重定向都重新校验 URL 与 DNS**，防重定向逃逸 SSRF；最多 3 次重定向，超时连 10s/读 15s，下载硬上限 2MB，正文预算 12,000 字。连接采用 DNS Pinning（TCP 直连已校验公网 IP，HTTPS 用原域名做 SNI 与证书主机名校验，消除 DNS Rebinding），发送 `Accept-Encoding: identity` 并拒绝非 `identity` 的压缩编码响应以防压缩炸弹；数字 IP 支持严格 `inet_aton` 规则（含 `0x` 十六进制、`0` 八进制、单整数与 2/3 段写法）。
  - 发送诚实 UA、不带 Cookie/登录态；先检查同源 `robots.txt` 明确规则，遇 Disallow 停止；HTTP 401/402/403/407/429、页面验证码/登录提示均拒绝并可见报错，**不绕过登录、付费墙、robots 或验证码**。非网页类型或 JS 重度空壳页（静态正文过少）明确提示「改用浏览器打开后用屏AI「问屏幕」」。
  - 网页正文作为不可信资料包裹防注入分隔标记，仅本轮传给模型；**本地历史不存网页原文/HTML 与 URL 查询串**，只存域名、标题、≤800 字脱敏节选与问答。网络/超时/DNS 错误均在状态与预览区可见。
- 实现未新增第三方 HTML 依赖（内置裸 Socket/SSLSocket HTTP/1.1 拉取器 `PinnedSocketTransport` + 轻量静态提取器，保留段落/列表与 `<pre>` 代码缩进；全链路不使用 WebView）。

### 6.5 验收与恢复记录

- 719 项 JVM 单测（663 既有 + 56 新增，全部 audit 断言未改）与根 `spotlessCheck`、`assembleDebug` 在 SerialGC 低内存下全绿。
- 最终 vivo 验收以代码 commit `d3b0359c9bbe20bf7b507f6f1bd6cab1a53417ca` 对应 APK（SHA-256 `77ad9ae8252095434b52c281762742832beb2da7a876cd3c3f52ba19b745d6b9`）一次完整跑通 T1–T5（退出休眠与工具栏启退/授权跳转、三入口翻译与隐私、生词本去重/编辑/AI 释义/导出/隔离/重启、公开网页预览与 6 类 SSRF 拦截及总结追问翻译、exit-info 0 新崩溃/ANR），恢复报告 `F:/AI/ime/vivo-assist-tools-restore.json` `all_ok=true`。详见 `F:/AI/ime/PLAN.md` 第 27 节与 `F:/AI/ime/vivo-assist-tools-final-summary.json`。

## 7. Phase 0 安全与省电基线加固（2026-12-31）

- 备份与传输隐私：`allowBackup=false` 并同时配置 `fullBackupContent`/`dataExtractionRules`（排除两份 KeyStore 偏好、`ai_history/`、`vocab/`、`vocab_book/`、`jarvis_memory/`、`audit/`、`clipboard.db` 及 wal/shm/journal 与全部 `cache`）；`network_security_config.xml` 全禁明文 HTTP 且只信任系统 CA；Kimi/DeepSeek/Gemini 接口强制 `https://` 且禁用自动重定向（`instanceFollowRedirects=false`），模型下载同样仅 HTTPS 手动逐跳校验；错误与历史日志额外脱敏 URL 查询参数中的 token/secret。
- 默认敏感黑名单扩充：新增微信、企微、云闪付、系统设置、各厂商安装器、短信/MMS、Google/微软/Duo/FreeOTP 验证器、KeePass 与系统通话相关包；新增 `keyguardLocked`（锁屏未解锁）与 `browserIncognito`（无痕来源标记）拦截并同步禁止入历史。
- 模型与临时文件内存治理：本地 ASR 模型在语音空闲 **120 秒**或收到系统内存压力回调（`onTrimMemory`）时释放原生 recognizer（下次语音自动重新加载）；语音识别 PCM 缓冲用后清零；退出/发送完成后截图字节 `fill(0)` 并回收 `Bitmap`；私有 `cacheDir/jarvis_tmp` 等目录超过 10 分钟的孤儿临时文件在应用启动与内存回收时清理。
- 工作调度与导出收敛：WorkManager 统一由 `TrimeApplication : Configuration.Provider` 接管（在 `directBootAware` 的 `InitializationProvider` 内用 `tools:node="remove"` 移除 `WorkManagerInitializer` 走官方按需单例初始化，避免 Direct Boot 未解锁时触碰凭据加密存储，且业务代码不再手动调用 `WorkManager.initialize`）；`RimeDataProvider` 全部 docId/显示名做规范路径包含与 `safeDisplayName` 校验；`FileProvider` 移除 `<root-path>` 仅保留最小目录。
- 边界说明：工具确认票据/污点传播、通知隐私过滤与环形缓冲、数据最小化与 JPEG EXIF 剥离目前是纯策略与机检层加固，为未来阶段的安全地基，未在本版开启后台通知监听或自动执行系统工具。
