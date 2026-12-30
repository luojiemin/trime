/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.ai

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

class KimiSseParserTest :
    BehaviorSpec({
        given("Kimi config endpoint and key masking") {
            then("endpoints normalize cleanly and keys never appear in full") {
                KimiConfig.resolveEndpoint("https://api.kimi.com/coding/v1/") shouldBe "https://api.kimi.com/coding/v1/chat/completions"
                KimiConfig.resolveEndpoint("https://api.kimi.com/coding/v1") shouldBe "https://api.kimi.com/coding/v1/chat/completions"
                KimiConfig.resolveEndpoint("https://api.kimi.com/coding/v1/chat/completions") shouldBe "https://api.kimi.com/coding/v1/chat/completions"

                KimiConfig.maskApiKey(null) shouldBe "未配置"
                KimiConfig.maskApiKey("   ") shouldBe "未配置"
                KimiConfig.maskApiKey("abc") shouldBe "已配置（••••）"
                val masked = KimiConfig.maskApiKey("sk-secret1234567890")
                masked.contains("7890") shouldBe true
                masked shouldNotContain "123456"
            }
        }

        given("chat completions request body") {
            then("it always sends explicit model, stream=true and reasoning_effort=low") {
                val raw = KimiSseParser.buildRequestBody(
                    model = "k3.2-flash",
                    systemPrompt = "sys",
                    userText = "第一行\n\"quoted\"",
                )
                val obj = Json.parseToJsonElement(raw) as JsonObject
                obj["model"]?.jsonPrimitive?.contentOrNull shouldBe "k3.2-flash"
                obj["stream"]?.jsonPrimitive?.boolean shouldBe true
                obj["reasoning_effort"]?.jsonPrimitive?.contentOrNull shouldBe "low"
                val messages = obj["messages"]!!.jsonArray
                messages.size shouldBe 2
                messages[0].jsonPrimitiveOrNullRole() shouldBe "system"
                messages[1].let { m ->
                    (m as JsonObject)["content"]?.jsonPrimitive?.contentOrNull shouldBe "第一行\n\"quoted\""
                }

                shouldThrow<IllegalArgumentException> {
                    KimiSseParser.buildRequestBody("   ", "sys", "user")
                }
            }
        }

        given("SSE line parsing") {
            then("it ignores non-data lines, [DONE] and reasoning_content") {
                KimiSseParser.parseLine("") shouldBe null
                KimiSseParser.parseLine(": ping") shouldBe null
                KimiSseParser.parseLine("event: message") shouldBe null
                KimiSseParser.parseLine("data: [DONE]")?.isDone shouldBe true

                val reasoningOnly = KimiSseParser.parseLine(
                    """data: {"model":"k3.2-flash","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"思考过程"},"finish_reason":null}]}""",
                )
                reasoningOnly?.contentDelta shouldBe ""
                reasoningOnly?.model shouldBe "k3.2-flash"
            }

            then("it extracts content delta, finish_reason and error payloads without throwing") {
                val content = KimiSseParser.parseLine(
                    """data: {"model":"k3.2-flash","choices":[{"index":0,"delta":{"content":"你好"},"finish_reason":null}]}""",
                )
                content?.contentDelta shouldBe "你好"
                content?.finishReason shouldBe null

                val fin = KimiSseParser.parseLine(
                    """data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
                )
                fin?.finishReason shouldBe "stop"

                val err = KimiSseParser.parseLine(
                    """data: {"error":{"message":"Invalid API key","type":"invalid_authentication_error"}}""",
                )
                err?.errorType shouldBe "invalid_authentication_error"
                err?.errorMessage shouldBe "Invalid API key"

                val malformed = KimiSseParser.parseLine("data: {broken")
                malformed?.errorType shouldBe "sse_parse_error"

                val httpErr = KimiSseParser.parseHttpErrorBody("""{"error":{"message":"bad model","type":"invalid_request_error"}}""")
                httpErr shouldBe ("invalid_request_error" to "bad model")
            }
        }
    })

private fun kotlinx.serialization.json.JsonElement.jsonPrimitiveOrNullRole(): String? {
    val obj = this as? JsonObject ?: return null
    return obj["role"]?.jsonPrimitive?.contentOrNull
}
