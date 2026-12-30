# 阶段 2：问 AI 受控执行 Obsidian 文件操作（2026-12-30）

## 支持的工具（模型白名单只有 4 种）
- `append_inbox_todo`：向已配置 Inbox（默认 `TrimeInbox.md`）新增待办 `- [ ] ...`。
- `append_daily_note`：向已配置当天日记（默认 `YYYY-MM-DD.md`）追加 `- ...`。
- `toggle_todo`：勾选或取消勾选目标 `.md` 内唯一匹配的待办（按 `todo_text` 精确/唯一包含匹配或 `line_index` 提示；多条匹配、找不到或已是目标状态一律拒绝）。
- `append_markdown`：向指定 Vault 内相对 `.md` 路径追加正文（保留多行，自动补空行分隔）。

原有 `create_note` 保留在 `ObsidianAiToolPlan.Tool` 枚举中兼容既有离线接口，但**不暴露给模型 JSON 解析器**（模型输出 `create_note` 会被判越权拒绝）。模型也不能执行任意代码、删除文件、覆盖非空文件或访问 Vault 外路径。

## 安全链路（先于任何写入）
1. 模型只输出结构化 JSON（`ObsidianAiToolModel.parseModelOutput` 拒绝未知 `tool`、未知字段、`create_note`）；本地确定性斜杠指令 `/todo`、`/daily`、`/toggle`、`/untoggle`、`/append` 不联网直接生成同样的 `Request`。
2. `ObsidianAiToolPlan.buildPlan` 强制：
   - `req.vaultTreeUri` 与当前 `AppPrefs.Obsidian.treeUri` 完全一致；校验 SAF 持久读写权限仍在。
   - `ObsidianRelativePath.resolveRelativePath` 拒绝绝对路径、`..`、盘符、反斜杠、控制/特殊字符，强制 `.md` 后缀与字符上限；Inbox/日记强制使用用户配置的相对路径。
   - 生成 before/after 全文与 `previewSummary` + 行级差异预览，以及绑定 `before` 哈希、`after` 哈希、`fileExisted`、过期时间（120s）的 `userToken`。
3. UI 卡片（待办面板「AI 写库」或 `kimi_ai` option `ob_tool`）展示差异预览；用户点「确认写入」才执行，「取消」作废计划并清空待确认计划。
4. `ObsidianAiConfirmationLedger.confirmAndExecuteSuspend` 原子消费一次性 planId（防重放），校验未过期、token 匹配、Vault 未切换、`expectedSessionToken == currentSessionToken`（输入会话计数、包名、fieldId、inputType 与 `InputConnection` 实例标识）。
5. `ObsidianSafTodoSource.writePlannedAfterText` 在 SAF `mutex` 内重新读取真实文件，与 `plan.beforeText`/`fileExisted` 逐字节比对，**文件快照有任何外部变化则抛异常拒绝写入，绝不覆盖**；通过后才写回 `plan.afterText`。结果写回 AI 卡片与 `TodoRuntime` 状态行（跑马灯可见），失败原因红字显示。

## 使用说明
1. 手动选 Vault（主人首次或换机时）：主界面「Obsidian / Todos」（或键盘「待办」面板 →「选 Vault」）→ 点「Obsidian Vault folder (SAF)」→ 系统目录选择器选目标文件夹 → 「使用此文件夹 / 允许」授予读写权限。测试只用隔离 `TrimeTestVault`。
2. 在目标输入框输入自然语言指令（模型根据已配置 `ai_chat_provider` 出 JSON 计划），例如「帮我把买牛奶记成待办」「把买牛奶这条勾选掉」。
3. 或输入离线指令（不消耗模型额度）：
   - `/todo 买牛奶`
   - `/daily 今天完成了阶段二验收`
   - `/toggle 买牛奶` 或 `/untoggle 买牛奶`
   - `/append Notes/想法.md 追加一段想法`
4. 切到「待办」面板点「AI 写库」（指令取自当前输入框或选中文本；也可用预设键 `Kimi_ob_tool`）。核对差异预览后点「确认写入」，点「取消」不写。

## 测试与边界
- 单元测试：`ObsidianAiToolPlanTest`（更新枚举列表为 5 项并保留原有用例）、新增 `ObsidianStage2ToolTest`（4 类工具计划、路径攻击、JSON 拒绝 `run_shell`/`create_note`/多余字段、本地指令三态、临时真实文件上的会话拒绝/快照变化拒绝/重放拒绝）；`ThemeGoldenTest` presetKeys 计数随新增 `Kimi_ob_tool` 更新为 121。合计 458 项单测全过，`spotlessCheck` 与 `assembleDebug` 通过。
- 红魔 `912530910A33` 隔离 `TrimeTestVault` 真 SAF 实测全部通过（详见 `F:\AI\ime\PLAN.md` 与 `redmagic-ai-stage2-verify.log`），仅消耗 2 次小额真实 Kimi 请求；未触碰任何个人 Vault。
