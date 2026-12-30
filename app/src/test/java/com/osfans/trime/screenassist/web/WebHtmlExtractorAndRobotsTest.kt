/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.screenassist.web

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

class WebHtmlExtractorAndRobotsTest :
    BehaviorSpec({
        given("HTML 正文轻量提取与去噪") {
            then("提取 title、段落与列表，彻底去除 script/style/nav/footer 内容") {
                val html = """
                    <html><head><title>合成测试文章</title><style>.x{display:none} SECRET_STYLE</style><script>var k="SECRET_SCRIPT";</script></head>
                    <body><nav>顶部导航不要外发</nav><header>页眉不要</header>
                    <p>第一段 &amp; 第二段</p><ul><li>要点一</li><li>要点二</li></ul>
                    <aside>侧边栏</aside><footer>页脚</footer></body></html>
                """.trimIndent()
                val r = WebHtmlExtractor.extract(html)
                r.title shouldBe "合成测试文章"
                r.text shouldContain "第一段 & 第二段"
                r.text shouldContain "要点一"
                r.text shouldNotContain "SECRET_SCRIPT"
                r.text shouldNotContain "SECRET_STYLE"
                r.text shouldNotContain "顶部导航不要外发"
                r.text shouldNotContain "侧边栏"
            }

            then("实体在剥标签后再解码，正文中的尖括号文本保留为文字而不执行") {
                val r = WebHtmlExtractor.extract("<html><body><p>&lt;script&gt;alert(1)&lt;/script&gt; &#x4E2D; &#25991;</p></body></html>")
                r.text shouldContain "<script>alert(1)</script>"
                r.text shouldContain "中 文"
            }

            then("pre 代码块缩进保留不被行清理吃掉") {
                val html = "<html><body><p>代码如下：</p><pre><code>fun hello() {\n    println(\"hi\")\n}</code></pre></body></html>"
                val r = WebHtmlExtractor.extract(html)
                r.text shouldContain "fun hello() {"
                r.text shouldContain "    println(\"hi\")"
            }

            then("正文预算截断保留总字符数与 truncated 标记") {
                val big = "<html><body><p>" + "字".repeat(20_000) + "</p></body></html>"
                val r = WebHtmlExtractor.extract(big, maxBodyChars = 500)
                r.text.length shouldBe 500
                r.truncated shouldBe true
                r.totalTextChars shouldBe 20_000
            }

            then("JS 重度空壳页面与验证码/登录页被识别标记") {
                val shell = "<html><body><div id='app'></div>" + "<script src='/chunk.js'></script>".repeat(1_000) + "</body></html>"
                val rShell = WebHtmlExtractor.extract(shell)
                rShell.likelyJsHeavy shouldBe true

                val challenge = WebHtmlExtractor.extract("<html><body><p>请先完成滑块人机验证（captcha）</p></body></html>")
                challenge.loginOrChallenge shouldBe true
            }
        }

        given("robots.txt 规则解析与尊重") {
            then("空 robots 默认允许；Disallow 命中路径拒绝且 Allow 最长匹配优先") {
                RobotsPolicy.isAllowed("", "TrimeScreenAssistReader/1.0", "/any") shouldBe true
                val robots = "User-agent: *\nDisallow: /private\nAllow: /private/public/\n"
                RobotsPolicy.isAllowed(robots, "TrimeScreenAssistReader/1.0", "/private/secret") shouldBe false
                RobotsPolicy.isAllowed(robots, "TrimeScreenAssistReader/1.0", "/private/public/a") shouldBe true
                RobotsPolicy.isAllowed(robots, "TrimeScreenAssistReader/1.0", "/open") shouldBe true
            }

            then("专用 User-agent 组优先于 * 通配组") {
                val robots = "User-agent: *\nDisallow: /\n\nUser-agent: TrimeScreenAssistReader\nAllow: /\n"
                RobotsPolicy.isAllowed(robots, "TrimeScreenAssistReader/1.0", "/page") shouldBe true
                RobotsPolicy.isAllowed(robots, "OtherBot", "/page") shouldBe false
            }
        }
    })
