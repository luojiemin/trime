/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.voice

object VoiceDefaultModelPolicy {
    data class ModelBenchSummary(
        val wire: String,
        val meanMixedErr: Double,
        val meanCer: Double,
        val meanWer: Double,
        val meanReleaseMs: Double,
        val meanRtf: Double,
        val pssDeltaMb: Double,
        val loadMs: Long,
    )

    data class Choice(val wire: String, val reason: String)

    const val MAX_ACCEPTABLE_RELEASE_MS = 1200.0
    const val MAX_ACCEPTABLE_RTF = 0.8
    const val MAX_ACCEPTABLE_PSS_DELTA_MB = 550.0

    /** Picks the lowest-error candidate only when clearly more accurate than current default AND latency/RTF/PSS acceptable. */
    fun choose(summaries: Map<String, ModelBenchSummary>, currentDefaultWire: String = LocalModelKind.ZIPFORMER.wire): Choice {
        val cur = summaries[currentDefaultWire]
            ?: return Choice(currentDefaultWire, "缺少当前默认模型基准数据，保留现默认")
        val candidates = summaries.values
            .filter { it.wire != currentDefaultWire }
            .sortedBy { it.meanMixedErr }

        for (cand in candidates) {
            val absGain = cur.meanMixedErr - cand.meanMixedErr
            val relGain = if (cur.meanMixedErr > 0.0) absGain / cur.meanMixedErr else 0.0
            val accurateEnough = absGain >= 0.03 || relGain >= 0.12
            val latencyOk = cand.meanReleaseMs <= MAX_ACCEPTABLE_RELEASE_MS
            val rtfOk = cand.meanRtf <= MAX_ACCEPTABLE_RTF
            val memOk = cand.pssDeltaMb <= MAX_ACCEPTABLE_PSS_DELTA_MB
            if (accurateEnough && latencyOk && rtfOk && memOk) {
                return Choice(
                    cand.wire,
                    "样例混合错误率较现默认下降 ${"%.1f".format(relGain * 100)}%（${"%.4f".format(cur.meanMixedErr)}→${"%.4f".format(cand.meanMixedErr)}），松手到结果均值 ${"%.0f".format(cand.meanReleaseMs)}ms、RTF ${"%.3f".format(cand.meanRtf)}、PSS 增量 ${"%.0f".format(cand.pssDeltaMb)}MB 均在门槛内",
                )
            }
        }
        return Choice(
            currentDefaultWire,
            "无候选同时满足「明显更准（错误率绝对下降≥0.03或相对下降≥12%）且松手延迟≤1200ms、RTF≤0.8、PSS增量≤550MB」，保留现默认",
        )
    }
}
