/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.gates

import com.osfans.trime.ime.ai.KimiStreamEvent
import com.osfans.trime.ime.ai.provider.AiChatProvider
import com.osfans.trime.ime.ai.provider.AiChatRequest
import com.osfans.trime.ime.ai.provider.AiImagePart
import com.osfans.trime.ime.ai.provider.AiProviderId
import com.osfans.trime.ime.ai.session.AiAnswerLength
import com.osfans.trime.ime.ai.session.AiSessionResult
import com.osfans.trime.ime.ai.session.AiSessionRunner
import com.osfans.trime.ime.ai.session.AiSessionSource
import com.osfans.trime.ime.ai.session.AiTurnKind
import com.osfans.trime.ime.ai.session.InMemoryAiHistoryRepository
import com.osfans.trime.ime.ai.session.RunTurnParams
import com.osfans.trime.ime.ai.session.RunnerEndpoint
import com.osfans.trime.jarvis.vision.VisionPromptPolicy
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking

private class RecordingVisionProvider : AiChatProvider {
    override val id: AiProviderId = AiProviderId.KIMI
    val requests = mutableListOf<AiChatRequest>()

    override fun streamChat(baseUrl: String, apiKey: String, request: AiChatRequest): Flow<KimiStreamEvent> {
        requests.add(request)
        return flowOf(
            KimiStreamEvent.HttpMeta(200, "fake-vision"),
            KimiStreamEvent.Delta("合成视觉回答"),
            KimiStreamEvent.Done(200, "fake-vision", "stop"),
        )
    }
}

class JarvisVisionSessionAndManifestGateTest :
    BehaviorSpec({
        given("阶段 A 带图会话 0 图片入库与 Manifest/权限/点击劫持门禁") {
            then("首轮带图模型收到图片但历史仅存脱敏文字，追问轮 0 图片，敏感拦截时 0 网络 0 历史") {
                runBlocking {
                    val provider = RecordingVisionProvider()
                    val repo = InMemoryAiHistoryRepository()
                    val runner = AiSessionRunner(repo) { provider }
                    val jpeg = ByteArray(128) { 0x55.toByte() }
                    val part = AiImagePart("image/jpeg", java.util.Base64.getEncoder().encodeToString(jpeg))

                    val store1 = VisionPromptPolicy.storeUserText(VisionPromptPolicy.Action.SUMMARY, "总结这张图", 1280, 720, true)
                    val r1 = runner.runTurn(
                        RunTurnParams(
                            sessionId = "vision-s1",
                            source = AiSessionSource.SCREEN_IMAGE,
                            existingSession = null,
                            userText = VisionPromptPolicy.modelUserText(VisionPromptPolicy.Action.SUMMARY, "", "中文"),
                            storeUserText = store1,
                            kind = AiTurnKind.NEW_TOPIC,
                            provider = AiProviderId.KIMI,
                            endpoint = RunnerEndpoint("https://api.kimi.com/coding/v1", "sk-test", "k3.2-flash"),
                            baseSystemPrompt = VisionPromptPolicy.SYSTEM_PROMPT,
                            length = AiAnswerLength.STANDARD,
                            deepMode = false,
                            image = part,
                            allowNetwork = true,
                            allowPersist = true,
                        ),
                    )
                    r1.shouldBeInstanceOf<AiSessionResult.Ok>()
                    provider.requests.size shouldBe 1
                    provider.requests[0].images.size shouldBe 1
                    provider.requests[0].images[0].base64Data.isNotEmpty() shouldBe true

                    val storedSession = repo.list().single()
                    for (m in storedSession.messages) {
                        VisionPromptPolicy.isImageFreeHistoryText(m.content) shouldBe true
                        m.content shouldNotContain "data:image"
                    }

                    val r2 = runner.runTurn(
                        RunTurnParams(
                            sessionId = "vision-s1",
                            source = AiSessionSource.SCREEN_IMAGE,
                            existingSession = r1.session,
                            userText = "图里第二个词是什么",
                            storeUserText = "[图像追问·纯文字] 图里第二个词是什么",
                            kind = AiTurnKind.FOLLOW_UP,
                            provider = AiProviderId.KIMI,
                            endpoint = RunnerEndpoint("https://api.kimi.com/coding/v1", "sk-test", "k3.2-flash"),
                            baseSystemPrompt = VisionPromptPolicy.SYSTEM_PROMPT,
                            length = AiAnswerLength.STANDARD,
                            deepMode = false,
                            image = null,
                            allowNetwork = true,
                            allowPersist = true,
                        ),
                    )
                    r2.shouldBeInstanceOf<AiSessionResult.Ok>()
                    provider.requests.size shouldBe 2
                    provider.requests[1].images.shouldBeEmpty()
                    provider.requests[1].history.none { it.content.contains("data:image") } shouldBe true

                    val beforeCount = provider.requests.size
                    val blocked = runner.runTurn(
                        RunTurnParams(
                            sessionId = "vision-blocked",
                            source = AiSessionSource.SCREEN_IMAGE,
                            existingSession = null,
                            userText = "敏感图",
                            storeUserText = "敏感图",
                            kind = AiTurnKind.NEW_TOPIC,
                            provider = AiProviderId.KIMI,
                            endpoint = RunnerEndpoint("https://api.kimi.com/coding/v1", "sk-test", "k3.2-flash"),
                            baseSystemPrompt = VisionPromptPolicy.SYSTEM_PROMPT,
                            length = AiAnswerLength.STANDARD,
                            deepMode = false,
                            image = part,
                            allowNetwork = false,
                            allowPersist = false,
                        ),
                    )
                    blocked.shouldBeInstanceOf<AiSessionResult.Blocked>()
                    provider.requests.size shouldBe beforeCount
                    repo.get("vision-blocked") shouldBe null
                }
            }

            then("Manifest 不新增 CAMERA/相册/媒体定位/麦克风 FGS 权限，代理 Activity 非导出，exported 白名单不变") {
                val manifest = readMainSource("AndroidManifest.xml")
                manifest shouldNotContain "android.permission.CAMERA"
                manifest shouldNotContain "READ_MEDIA_IMAGES"
                manifest shouldNotContain "ACCESS_MEDIA_LOCATION"
                manifest shouldNotContain "android.permission.READ_EXTERNAL_STORAGE"
                manifest shouldNotContain "foregroundServiceType=\"microphone\""
                manifest shouldContain ".jarvis.vision.JarvisVisionProxyActivity"
                val proxyBlock = manifest.substringAfter(".jarvis.vision.JarvisVisionProxyActivity").substringBefore("/>")
                proxyBlock shouldContain "android:exported=\"false\""
                proxyBlock shouldContain "@android:style/Theme.Translucent.NoTitleBar"
            }

            then("新控制器按钮全部防遮挡点击劫持、支持相机 FileProvider 与 Photo Picker 入口、代理临时目录独立") {
                val voiceCtrl = readMainSource("java/com/osfans/trime/jarvis/voice/JarvisVoiceDialogController.kt")
                val visionCtrl = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionController.kt")
                val proxy = readMainSource("java/com/osfans/trime/jarvis/vision/JarvisVisionProxyActivity.kt")

                val vChipBody = voiceCtrl.substringAfter("fun chip(").substringBefore("val row1")
                val visChipBody = visionCtrl.substringAfter("fun chip(").substringBefore("val titleRow")
                vChipBody shouldContain "filterTouchesWhenObscured = true"
                visChipBody shouldContain "filterTouchesWhenObscured = true"

                proxy shouldContain "MediaStore.ACTION_IMAGE_CAPTURE"
                proxy shouldContain "MediaStore.EXTRA_OUTPUT"
                proxy shouldContain "MediaStore.ACTION_PICK_IMAGES"
                proxy shouldContain "FLAG_GRANT_WRITE_URI_PERMISSION"
                proxy shouldContain "jarvis_camera_tmp"
                proxy shouldContain "FileProvider.getUriForFile"

                val pp = readMainSource("res/xml/provider_paths.xml")
                pp shouldContain "jarvis_camera_tmp"
                pp shouldNotContain "root-path"

                val a11yXml = readMainSource("res/xml/screen_assist_accessibility.xml")
                a11yXml shouldNotContain "canPerformGestures"
                a11yXml shouldNotContain "flagRequestTouchExplorationMode"
            }
        }
    })
