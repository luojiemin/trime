/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.KimiSseParser
import com.osfans.trime.ime.ai.provider.AiChatMessage
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.provider.GeminiBodyBuilder
import com.osfans.trime.ime.ai.provider.GeminiResponseParser
import com.osfans.trime.ime.ai.provider.OpenAiChatBodyBuilder
import com.osfans.trime.screenassist.ScreenPanelMode
import com.osfans.trime.screenassist.ScreenSendPlanner
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

class AiOutputAndContextPolicyTest :
    BehaviorSpec({
        val json = Json { ignoreUnknownKeys = true }

        given("简洁/标准/详细三档输出预算与 Provider 推理参数差异（思考与正文预算分离）") {
            then("Kimi maxTokens 与 reasoning_effort：默认非深入档 low，详细档预算大于简洁档；深入模式 high 且预算更大") {
                val b = AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.BRIEF)
                val s = AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.STANDARD)
                val d = AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.DETAILED)
                b.maxTokens shouldBe 2_048
                s.maxTokens shouldBe 4_096
                d.maxTokens shouldBe 8_192
                b.reasoningEffort shouldBe "low"
                (b.maxTokens < d.maxTokens) shouldBe true

                val deepD = AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.DETAILED, deepMode = true)
                deepD.reasoningEffort shouldBe "high"
                deepD.maxTokens shouldBe 12_288
                val contB = AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.BRIEF, isTruncationContinuation = true)
                (contB.maxTokens >= 8_192) shouldBe true
            }

            then("DeepSeek 普通 thinking disabled 小预算，深入 thinking enabled 大预算；Gemini thinkingBudget 独立且不挤压正文 maxOutputTokens") {
                val dsNormal = AiOutputPolicy.budget(AiProviderId.DEEPSEEK, AiAnswerLength.STANDARD)
                dsNormal.deepSeekThinkingEnabled shouldBe false
                dsNormal.maxTokens shouldBe 2_048
                val dsDeep = AiOutputPolicy.budget(AiProviderId.DEEPSEEK, AiAnswerLength.STANDARD, deepMode = true)
                dsDeep.deepSeekThinkingEnabled shouldBe true
                dsDeep.maxTokens shouldBe 8_192

                for (len in AiAnswerLength.entries) {
                    val g = AiOutputPolicy.budget(AiProviderId.GEMINI, len)
                    (g.thinkingBudget != null) shouldBe true
                    (g.maxTokens >= (g.thinkingBudget ?: 0) + 1_024) shouldBe true
                }
                val gBrief = AiOutputPolicy.budget(AiProviderId.GEMINI, AiAnswerLength.BRIEF)
                gBrief.thinkingBudget shouldBe 0
            }

            then("提示词档位：简洁短要点、标准结构清晰适量（不强制过短篇幅精炼）、详细含背景/步骤/例子/注意事项；深入模式 UI 提示更慢更耗额度") {
                val sysBrief = AiOutputPolicy.systemPrompt("基础系统指令", AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.BRIEF), false)
                val sysStd = AiOutputPolicy.systemPrompt("基础系统指令", AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.STANDARD), false)
                val sysDetail = AiOutputPolicy.systemPrompt("基础系统指令", AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.DETAILED), false)
                sysBrief shouldContain "简洁"
                sysStd shouldContain "结构"
                sysStd shouldNotContain "篇幅精炼"
                sysDetail shouldContain "背景"
                sysDetail shouldContain "步骤"
                sysDetail shouldContain "例子"
                sysDetail shouldContain "注意事项"
                AiOutputPolicy.DEEP_MODE_STATUS_NOTE shouldContain "更慢"
                AiOutputPolicy.DEEP_MODE_STATUS_NOTE shouldContain "额度"
            }
        }

        given("上下文预算裁剪、超出摘要与追问规划") {
            then("30 轮历史裁剪不超过 maxTurns(10轮=20条) 与 maxChars，去掉错误/空消息，起始为 user，丢弃部分生成有界本地摘要") {
                val msgs = mutableListOf<AiChatMessage>()
                for (i in 1..30) {
                    msgs.add(AiChatMessage(role = "user", content = "第${i}轮问题 ".repeat(30), createdAtMs = i * 10L))
                    msgs.add(AiChatMessage(role = "assistant", content = "第${i}轮回答 ".repeat(40), createdAtMs = i * 10L + 1))
                }
                msgs.add(AiChatMessage(role = "assistant", content = "失败错误说明", error = "network_error", createdAtMs = 999L))
                val sel = AiContextBudget.select(msgs, maxTurns = 10, maxChars = 3_000, summaryMaxChars = 300)
                (sel.history.size <= 20) shouldBe true
                sel.history.none { it.error != null } shouldBe true
                sel.history.first().role shouldBe "user"
                (sel.totalHistoryChars <= 3_000) shouldBe true
                (sel.droppedCount > 0) shouldBe true
                (sel.droppedSummary.length <= 300) shouldBe true
                (sel.droppedSummary.isNotEmpty()) shouldBe true
            }

            then("问屏幕首轮可带图但会话只存脱敏文字，后续默认 FOLLOW_UP 不附旧截图且 history 含文字摘要；显式 UPDATE_SNAPSHOT 才附新图") {
                val summary = "合成屏幕文字 NEBULA"
                val firstStoreText = "【屏幕文字】$summary\n问题：这是什么"
                val newIn = TurnPlanInput(
                    existingSession = null,
                    source = AiSessionSource.SCREEN_IMAGE,
                    userText = firstStoreText,
                    storeUserText = firstStoreText,
                    kind = AiTurnKind.NEW_TOPIC,
                    length = AiAnswerLength.STANDARD,
                    deepMode = false,
                    provider = AiProviderId.KIMI,
                    baseSystemPrompt = "screen base prompt",
                    attachImage = AiImagePart("image/jpeg", "QUJDRA=="),
                )
                val first = AiTurnPlanner.plan(newIn)
                first.images.size shouldBe 1
                first.history.isEmpty() shouldBe true

                val session = AiChatSession(
                    sessionId = "sc1",
                    mode = AiSessionSource.SCREEN_IMAGE.wire,
                    title = "屏幕问答",
                    createdAtMs = 1,
                    updatedAtMs = 2,
                    provider = "kimi",
                    model = "k3.2-flash",
                    messages = listOf(
                        AiChatMessage(role = "user", content = first.storeUserMessage),
                        AiChatMessage(role = "assistant", content = "这是合成图"),
                    ),
                )
                val follow = AiTurnPlanner.plan(
                    newIn.copy(existingSession = session, userText = "再解释第一点", storeUserText = "再解释第一点", kind = AiTurnKind.FOLLOW_UP, attachImage = null),
                )
                follow.images shouldBe emptyList()
                follow.history.any { it.content.contains("NEBULA") } shouldBe true
                follow.userText shouldBe "再解释第一点"

                val upd = AiTurnPlanner.plan(
                    newIn.copy(existingSession = session, userText = "新画面呢", storeUserText = "新画面文字", kind = AiTurnKind.UPDATE_SNAPSHOT, attachImage = AiImagePart("image/jpeg", "TkVX")),
                )
                upd.images.size shouldBe 1
                upd.images.first().base64Data shouldBe "TkVX"
            }

            then("继续展开是一次带上下文追问且用常规档位预算（非始终高 token），截断续答标记 merge 并带部分回答上下文") {
                val session = AiChatSession(
                    sessionId = "s-exp",
                    mode = AiSessionSource.KEYBOARD_ASK.wire,
                    title = "t",
                    createdAtMs = 1,
                    updatedAtMs = 2,
                    provider = "kimi",
                    model = "k3.2-flash",
                    messages = listOf(
                        AiChatMessage(role = "user", content = "什么是协程"),
                        AiChatMessage(role = "assistant", content = "半截答案", truncated = true, finishReason = "length"),
                    ),
                )
                val exp = AiTurnPlanner.plan(
                    TurnPlanInput(session, AiSessionSource.KEYBOARD_ASK, "", "继续展开", AiTurnKind.EXPAND, AiAnswerLength.STANDARD, false, AiProviderId.KIMI, "base"),
                )
                exp.images shouldBe emptyList()
                exp.history.size shouldBe 2
                exp.userText shouldContain "继续展开"
                exp.maxTokens shouldBe AiOutputPolicy.budget(AiProviderId.KIMI, AiAnswerLength.STANDARD).maxTokens
                exp.storeUserMessage shouldBe "继续展开"

                val cont = AiTurnPlanner.plan(
                    TurnPlanInput(session, AiSessionSource.KEYBOARD_ASK, "", "继续", AiTurnKind.CONTINUE_TRUNCATED, AiAnswerLength.STANDARD, false, AiProviderId.KIMI, "base"),
                )
                cont.mergeWithPreviousAssistant shouldBe true
                cont.history.last().content shouldBe "半截答案"
                cont.maxTokens shouldBe 8_192
            }
        }

        given("Provider 请求体多轮 history、思考参数与默认单轮兼容") {
            then("history 为空时保持原 OpenAI 2 条 / Gemini 1 条请求结构；DeepSeek thinking 默认 disabled") {
                val openAi = json.parseToJsonElement(
                    OpenAiChatBodyBuilder.buildBody(AiProviderId.KIMI, AiChatRequest(model = "k3.2-flash", systemPrompt = "s", userText = "u"), true),
                ) as JsonObject
                (openAi["messages"] as JsonArray).size shouldBe 2
                openAi.containsKey("max_tokens") shouldBe false

                val ds = json.parseToJsonElement(
                    OpenAiChatBodyBuilder.buildBody(AiProviderId.DEEPSEEK, AiChatRequest(model = "deepseek-flash", systemPrompt = "s", userText = "u"), true),
                ) as JsonObject
                ((ds["thinking"] as JsonObject)["type"]!!.jsonPrimitive.content) shouldBe "disabled"
                ds.containsKey("max_tokens") shouldBe false

                val gem = json.parseToJsonElement(GeminiBodyBuilder.buildBody(AiChatRequest(model = "gemini-2.5-flash", systemPrompt = "s", userText = "u"))) as JsonObject
                (gem["contents"] as JsonArray).size shouldBe 1
                gem.containsKey("generationConfig") shouldBe false

                val kimiReq = json.parseToJsonElement(KimiSseParser.buildRequestBody("k3.2-flash", "s", "u")) as JsonObject
                (kimiReq["messages"] as JsonArray).size shouldBe 2
                kimiReq.containsKey("max_tokens") shouldBe false
            }

            then("多轮 history 按角色映射（Gemini assistant→model）且 thinkingBudget/maxTokens/reasoning_effort/thinking 生效，图片只挂在当前最后 user 消息") {
                val hist = listOf(
                    AiChatMessage(role = "user", content = "第一问"),
                    AiChatMessage(role = "assistant", content = "第一答"),
                )
                val req = AiChatRequest(
                    model = "k3.2-flash",
                    systemPrompt = "sys",
                    userText = "第二问",
                    history = hist,
                    maxTokens = 4096,
                    reasoningEffort = "high",
                    images = listOf(AiImagePart("image/jpeg", "AAA")),
                    thinkingBudget = 1024,
                )
                val oa = json.parseToJsonElement(OpenAiChatBodyBuilder.buildBody(AiProviderId.KIMI, req, true)) as JsonObject
                val msgs = oa["messages"] as JsonArray
                msgs.size shouldBe 4
                msgs.map { (it as JsonObject)["role"]!!.jsonPrimitive.content } shouldBe listOf("system", "user", "assistant", "user")
                oa["reasoning_effort"]!!.jsonPrimitive.content shouldBe "high"
                oa["max_tokens"]!!.jsonPrimitive.content shouldBe "4096"
                (msgs[1] as JsonObject)["content"]!!.jsonPrimitive.content shouldBe "第一问"
                ((msgs[3] as JsonObject)["content"] as JsonArray).size shouldBe 2

                val kimiBody = json.parseToJsonElement(KimiSseParser.buildRequestBody("k3.2-flash", "sys", "第二问", reasoningEffort = "high", maxTokens = 4096, history = hist)) as JsonObject
                val kMsgs = kimiBody["messages"] as JsonArray
                kMsgs.size shouldBe 4
                kMsgs.map { (it as JsonObject)["role"]!!.jsonPrimitive.content } shouldBe listOf("system", "user", "assistant", "user")
                kimiBody["reasoning_effort"]!!.jsonPrimitive.content shouldBe "high"

                val dsReq = req.copy(model = "deepseek-flash", deepSeekThinking = true, images = emptyList())
                val dsBody = json.parseToJsonElement(OpenAiChatBodyBuilder.buildBody(AiProviderId.DEEPSEEK, dsReq, true)) as JsonObject
                ((dsBody["thinking"] as JsonObject)["type"]!!.jsonPrimitive.content) shouldBe "enabled"

                val gBody = json.parseToJsonElement(GeminiBodyBuilder.buildBody(req.copy(model = "gemini-2.5-flash"))) as JsonObject
                val contents = gBody["contents"] as JsonArray
                contents.map { (it as JsonObject)["role"]!!.jsonPrimitive.content } shouldBe listOf("user", "model", "user")
                val gc = gBody["generationConfig"] as JsonObject
                gc["maxOutputTokens"]!!.jsonPrimitive.content shouldBe "4096"
                ((gc["thinkingConfig"] as JsonObject)["thinkingBudget"]!!.jsonPrimitive.content) shouldBe "1024"
            }

            then("length 与 MAX_TOKENS 截断识别；问历史 Tab 在 ScreenSendPlanner 显式拒绝直接屏幕发送") {
                com.osfans.trime.ime.ai.KimiStreamReducer.isLengthTruncated("length") shouldBe true
                com.osfans.trime.ime.ai.KimiStreamReducer.isLengthTruncated("MAX_TOKENS") shouldBe true
                com.osfans.trime.ime.ai.KimiStreamReducer.isLengthTruncated("stop") shouldBe false

                ScreenPanelMode.ASK_HISTORY.label shouldBe "问历史"
                val p = ScreenSendPlanner.plan(
                    ScreenPanelMode.ASK_HISTORY,
                    hasImage = true,
                    hasSafeSummary = true,
                    imageContext = com.osfans.trime.screenassist.ScreenSafetyGate.ContextSnapshot(true, true, "com.osfans.trime.debug"),
                    nowMs = 10_000L,
                )
                p.allowed shouldBe false
                p.code shouldBe "history_tab"

                val gemTrunc = GeminiResponseParser.parseDataPayload("""{"candidates":[{"content":{"parts":[{"thought":true,"text":"想"},{"text":"正文"}]},"finishReason":"MAX_TOKENS"}]}""")!!
                gemTrunc.contentDelta shouldBe "正文"
                gemTrunc.finishReason shouldBe "MAX_TOKENS"
            }
        }
    })
