/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import com.osfans.trime.util.customFormatDateTime

enum class TimeInsertFormat(
    val pattern: String,
    val label: String,
) {
    DATE_TIME_MINUTE("yyyy-MM-dd HH:mm", "日期+时分"),
    DATE_ONLY("yyyy-MM-dd", "纯日期"),
    DATE_TIME_SECOND("yyyy-MM-dd HH:mm:ss", "日期+带秒时间"),
    ;

    fun next(): TimeInsertFormat = entries[(ordinal + 1) % entries.size]
}

object TimeInserter {
    var format: TimeInsertFormat = TimeInsertFormat.DATE_TIME_MINUTE
        private set

    fun currentText(): String = customFormatDateTime(format.pattern)

    fun cycleFormat(): TimeInsertFormat {
        format = format.next()
        return format
    }
}
