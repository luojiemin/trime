/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai.session

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.screenassist.ScreenSafetyGate
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger

private class FakeSessionProvider(
    private val providerId: AiProviderId = AiProviderId.KIMI,
    private val script: (AiChatRequest) -> List<KimiStreamEvent>,
) : AiChatProvider {
    override val id: AiProviderId = providerId
    val requests = mutableListOf<AiChatRequest>()
    val callCount get() = requests.size

    override fun streamChat(baseUrl: String, apiKey: String, request: AiChatRequest): Flow<KimiStreamEvent> {
        requests.add(request)
        val events = script(request)
        return flow {
            events.forEach { emit(it) }
        }
    }
}

private class SpyRepo(
    private val delegate: InMemoryAiHistoryRepository = InMemoryAiHistoryRepository(),
) : AiHistoryRepository by delegate {
    var upsertCount = 0
        private set

    override fun upsert(session: AiChatSession, nowMs: Long): AiChatSession? {
        upsertCount++
        return delegate.upsert(session, nowMs)
    }
}

class AiSessionRunnerTest :
    BehaviorSpec({
        val ep = RunnerEndpoint("https://fake.local/v1", "fake-key", "k3.2-flash")

        fun baseParams(
            sessionId: String,
            source: AiSessionSource = AiSessionSource.KEYBOARD_ASK,
            kind: AiTurnKind,
            existing: AiChatSession? = null,
            text: String = "问题",
        ) = RunTurnParams(
            sessionId = sessionId,
            source = source,
            existingSession = existing,
            userText = text,
            storeUserText = text,
            kind = kind,
            provider = AiProviderId.KIMI,
            endpoint = ep,
            baseSystemPrompt = "你是助手",
            length = AiAnswerLength.STANDARD,
            deepMode = false,
        )

        given("AiSessionRunner 统一追问、三入口上下文与键盘永不附图") {
            then("两轮键盘会话第二轮携带首轮 user/assistant 上下文且会话消息落库") {
                runBlocking {
                    val repo = InMemoryAiHistoryRepository()
                    val provider = FakeSessionProvider { req -> listOf(KimiStreamEvent.Delta("回答：" + req.userText.take(4)), KimiStreamEvent.Done(200, "k3.2-flash", "stop")) }
                    val runner = AiSessionRunner(repo) { provider }

                    val r1 = runner.runTurn(baseParams("s-kb", kind = AiTurnKind.NEW_TOPIC, text = "第一问"))
                    (r1 is AiSessionResult.Ok) shouldBe true
                    val s1 = (r1 as AiSessionResult.Ok).session
                    val r2 = runner.runTurn(baseParams("s-kb", kind = AiTurnKind.FOLLOW_UP, existing = s1, text = "第二追问"))
                    (r2 is AiSessionResult.Ok) shouldBe true
                    provider.requests.size shouldBe 2
                    provider.requests[1].images shouldBe emptyList()
                    provider.requests[1].history.map { it.role } shouldBe listOf("user", "assistant")
                    provider.requests[1].history[0].content shouldBe "第一问"
                    (r2 as AiSessionResult.Ok).session.messages.size shouldBe 4
                    repo.get("s-kb")?.messages?.size shouldBe 4
                }
            }

            then("debug maxTokensOverride 生效于真实构造的 AiChatRequest，null/非正数回落档位预算") {
                runBlocking {
                    val repo = InMemoryAiHistoryRepository()
                    val provider = FakeSessionProvider { listOf(KimiStreamEvent.Delta("ok"), KimiStreamEvent.Done(200, null, "length")) }
                    val runner = AiSessionRunner(repo) { provider }
                    runner.runTurn(baseParams("s-ov1", kind = AiTurnKind.NEW_TOPIC, text = "q").copy(maxTokensOverride = 180))
                    provider.requests.last().maxTokens shouldBe 180
                    runner.runTurn(baseParams("s-ov2", kind = AiTurnKind.NEW_TOPIC, text = "q").copy(maxTokensOverride = -1))
                    provider.requests.last().maxTokens shouldBe 4_096
                }
            }

            then("键盘会话即使未来源对象混入图片参数也绝不附到非屏幕来源请求") {
                runBlocking {
                    val repo = InMemoryAiHistoryRepository()
                    val provider = FakeSessionProvider { listOf(KimiStreamEvent.Delta("ok"), KimiStreamEvent.Done(200, null, "stop")) }
                    val runner = AiSessionRunner(repo) { provider }
                    val p = baseParams("s-noimg", source = AiSessionSource.KEYBOARD_ASK, kind = AiTurnKind.NEW_TOPIC, text = "问").copy(
                        image = AiImagePart("image/jpeg", "QUJD"),
                    )
                    runner.runTurn(p)
                    provider.requests.first().images shouldBe emptyList()
                }
            }
        }

        given("length / MAX_TOKENS 截断续答：半截不当完整答案、继续携带部分答案合并") {
            then("Kimi finishReason=length 首轮存截断状态，CONTINUE_TRUNCATED 请求带部分回答并合并为完整正文") {
                runBlocking {
                    val repo = InMemoryAiHistoryRepository()
                    var call = 0
                    val provider = FakeSessionProvider {
                        call++
                        if (call == 1) listOf(KimiStreamEvent.Delta("前半段"), KimiStreamEvent.Done(200, null, "length")) else listOf(KimiStreamEvent.Delta("后半段"), KimiStreamEvent.Done(200, null, "stop"))
                    }
                    val runner = AiSessionRunner(repo) { provider }
                    val r1 = runner.runTurn(baseParams("s-tr", kind = AiTurnKind.NEW_TOPIC, text = "讲个故事"))
                    val ok1 = r1 as AiSessionResult.Ok
                    ok1.isTruncated shouldBe true
                    ok1.finishReason shouldBe "length"
                    ok1.session.lastTruncated shouldBe true
                    ok1.session.messages.last().truncated shouldBe true

                    val r2 = runner.runTurn(baseParams("s-tr", kind = AiTurnKind.CONTINUE_TRUNCATED, existing = ok1.session, text = ""))
                    val ok2 = r2 as AiSessionResult.Ok
                    ok2.answerText shouldBe "前半段后半段"
                    ok2.isTruncated shouldBe false
                    ok2.session.lastTruncated shouldBe false
                    ok2.session.messages.count { it.role == "assistant" } shouldBe 1
                    provider.requests[1].history.last().content shouldBe "前半段"
                    provider.requests[1].maxTokens shouldBe 8_192
                }
            }

            then("Gemini finishReason=MAX_TOKENS 同样识别截断；二次截断仍保持可继续") {
                runBlocking {
                    val repo = InMemoryAiHistoryRepository()
                    var call = 0
                    val provider = FakeSessionProvider {
                        call++
                        if (call == 1) listOf(KimiStreamEvent.Delta("A"), KimiStreamEvent.Done(200, "gemini", "MAX_TOKENS")) else listOf(KimiStreamEvent.Delta("B"), KimiStreamEvent.Done(200, "gemini", "MAX_TOKENS"))
                    }
                    val runner = AiSessionRunner(repo) { provider }
                    val r1 = runner.runTurn(baseParams("s-gem", kind = AiTurnKind.NEW_TOPIC, text = "q").copy(provider = AiProviderId.GEMINI))
                    (r1 as AiSessionResult.Ok).isTruncated shouldBe true
                    val r2 = runner.runTurn(baseParams("s-gem", kind = AiTurnKind.CONTINUE_TRUNCATED, existing = r1.session, text = "").copy(provider = AiProviderId.GEMINI))
                    val ok2 = r2 as AiSessionResult.Ok
                    ok2.answerText shouldBe "AB"
                    ok2.isTruncated shouldBe true
                    ok2.session.lastTruncated shouldBe true
                }
            }

            then("截断且正文为空归 length_empty 错误而非假成功，错误状态入库且后续上下文排除错误消息") {
                runBlocking {
                    val repo = InMemoryAiHistoryRepository()
                    var call = 0
                    val provider = FakeSessionProvider {
                        call++
                        if (call == 1) listOf(KimiStreamEvent.Done(200, null, "length")) else listOf(KimiStreamEvent.Delta("正常"), KimiStreamEvent.Done(200, null, "stop"))
                    }
                    val runner = AiSessionRunner(repo) { provider }
                    val r1 = runner.runTurn(baseParams("s-empty", kind = AiTurnKind.NEW_TOPIC, text = "难推理"))
                    val f = r1 as AiSessionResult.Failed
                    f.errorType shouldBe "length_empty"
                    val failedSession = f.session!!
                    (failedSession.lastError != null) shouldBe true
                    failedSession.lastTruncated shouldBe true
                    (repo.get("s-empty")?.lastError != null) shouldBe true

                    runner.runTurn(baseParams("s-empty", kind = AiTurnKind.FOLLOW_UP, existing = failedSession, text = "换个问法"))
                    provider.requests[1].history.none { it.error != null } shouldBe true
                }
            }
        }

        given("迟到响应、会话切换与隐私拦截绝不写错库或漏发") {
            then("会话切换/新请求导致 isStale=true 的迟到流立即中止：不 upsert、不触发最终存储、后续部分回调停止") {
                runBlocking {
                    val spy = SpyRepo()
                    val staleFlag = AtomicInteger(0)
                    var partialCalls = 0
                    val provider = FakeSessionProvider {
                        listOf(
                            KimiStreamEvent.Delta("tok1"),
                            KimiStreamEvent.Delta("tok2-after-switch"),
                            KimiStreamEvent.Done(200, null, "stop"),
                        )
                    }
                    val runner = AiSessionRunner(spy) { provider }
                    val res = runner.runTurn(
                        baseParams("s-stale", kind = AiTurnKind.NEW_TOPIC, text = "第一问").copy(
                            isStale = { staleFlag.get() > 0 },
                            onPartial = {
                                partialCalls++
                                if (partialCalls == 1) staleFlag.set(1)
                            },
                        ),
                    )
                    (res is AiSessionResult.Stale) shouldBe true
                    spy.upsertCount shouldBe 0
                    spy.get("s-stale") shouldBe null
                    partialCalls shouldBe 1
                }
            }

            then("敏感闸 allowNetwork=false 直接 Blocked：0 次 provider 调用、0 次存储；allowPersist=false 时给内存结果但不落历史") {
                runBlocking {
                    val spy = SpyRepo()
                    val provider = FakeSessionProvider { listOf(KimiStreamEvent.Delta("A"), KimiStreamEvent.Done(200, null, "stop")) }
                    val runner = AiSessionRunner(spy) { provider }

                    val blocked = runner.runTurn(baseParams("s-pwd", kind = AiTurnKind.NEW_TOPIC, text = "密码题").copy(allowNetwork = false, allowPersist = false))
                    (blocked is AiSessionResult.Blocked) shouldBe true
                    provider.callCount shouldBe 0
                    spy.upsertCount shouldBe 0

                    val noPersist = runner.runTurn(baseParams("s-priv", kind = AiTurnKind.NEW_TOPIC, text = "无痕问题").copy(allowPersist = false))
                    (noPersist is AiSessionResult.Ok) shouldBe true
                    (noPersist as AiSessionResult.Ok).persisted shouldBe false
                    provider.callCount shouldBe 1
                    spy.upsertCount shouldBe 0
                    spy.list() shouldBe emptyList()
                }
            }

            then("屏AI 历史入库隐私闸：密码各变体/密码节点/NO_PERSONALIZED/FLAG_SECURE/黑名单(默认与自定义)/关闭开关全部拒绝，正常页放行") {
                val clean = ScreenSafetyGate.ContextSnapshot(enabled = true, accessibilityGranted = true, packageName = "com.osfans.trime.debug")
                AiHistoryPrivacy.canStoreScreenSession(clean, networkPlanAllowed = true, textGateAllowed = true) shouldBe true
                AiHistoryPrivacy.canStoreScreenSession(clean, networkPlanAllowed = false, textGateAllowed = true) shouldBe false

                val denied = listOf(
                    clean.copy(inputType = ScreenSafetyGate.TYPE_CLASS_TEXT or ScreenSafetyGate.TYPE_TEXT_VARIATION_PASSWORD),
                    clean.copy(inputType = ScreenSafetyGate.TYPE_CLASS_NUMBER or ScreenSafetyGate.TYPE_NUMBER_VARIATION_PASSWORD),
                    clean.copy(focusedNodeIsPassword = true),
                    clean.copy(imeNoPersonalizedLearning = true),
                    clean.copy(hasSecureFlag = true),
                    clean.copy(packageName = "com.eg.android.AlipayGphone"),
                    clean.copy(packageName = "com.custom.privateapp", extraBlacklist = "com.custom"),
                    clean.copy(enabled = false),
                    clean.copy(accessibilityGranted = false),
                )
                denied.forEach { ctx ->
                    val planOk = true
                    AiHistoryPrivacy.canStoreScreenSession(ctx, networkPlanAllowed = planOk, textGateAllowed = true) shouldBe false
                }
            }
        }
    })
