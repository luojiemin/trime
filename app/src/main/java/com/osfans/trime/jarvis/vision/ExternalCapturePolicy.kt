/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.jarvis.vision

/** Pure lifecycle policy for retaining voice/vision session only across expected system camera/photo-picker windows. */
object ExternalCapturePolicy {
    const val TIMEOUT_MS = 120_000L

    data class State(
        val inFlight: Boolean = false,
        val requestId: String? = null,
        val startedAtElapsedMs: Long = 0L,
        val targetMode: String = "",
        val originHostPackage: String = "",
    )

    enum class Action {
        IDLE,
        HIDE_PANEL_KEEP_SESSION,
        RESTORE_PANEL_HANDLE_RESULT,
        CLEANUP_CLOSE_SESSION,
    }

    data class Result(val state: State, val action: Action, val reason: String)

    fun launch(requestId: String, mode: String, nowElapsedMs: Long, originHostPackage: String = ""): Result = Result(
        State(
            inFlight = true,
            requestId = requestId,
            startedAtElapsedMs = nowElapsedMs,
            targetMode = mode,
            originHostPackage = originHostPackage,
        ),
        Action.HIDE_PANEL_KEEP_SESSION,
        "external_launched",
    )

    /** Only a matching requestId ends the external capture; stale results never clear or alter an active capture. */
    fun onProxyFinished(current: State, returnedRequestId: String, nowElapsedMs: Long): Result {
        if (!current.inFlight || returnedRequestId.isBlank() || returnedRequestId != current.requestId) {
            return Result(current, Action.IDLE, "stale_or_unexpected_return_ignored")
        }
        if (nowElapsedMs - current.startedAtElapsedMs >= TIMEOUT_MS) {
            return Result(State(), Action.CLEANUP_CLOSE_SESSION, "proxy_returned_after_timeout")
        }
        return Result(State(), Action.RESTORE_PANEL_HANDLE_RESULT, "proxy_finished_restore_and_handle")
    }

    /**
     * Expected system camera/picker/proxy/systemui windows keep session alive with panel hidden.
     * Any unrelated third-party app window closes & cleans up safely; original timeout is never extended by window events.
     */
    fun onWindowChanged(
        current: State,
        windowPackage: String?,
        activeAppPackage: String?,
        expectedSystemPackages: Set<String>,
        ownPackageName: String,
        nowElapsedMs: Long,
    ): Result {
        if (!current.inFlight) return Result(current, Action.IDLE, "not_in_flight")
        if (nowElapsedMs - current.startedAtElapsedMs >= TIMEOUT_MS) {
            return Result(State(), Action.CLEANUP_CLOSE_SESSION, "external_timeout_on_window_event")
        }
        val pkgs = listOfNotNull(windowPackage?.takeIf { it.isNotBlank() }, activeAppPackage?.takeIf { it.isNotBlank() })
        if (pkgs.isEmpty()) return Result(current, Action.HIDE_PANEL_KEEP_SESSION, "empty_window_event_ignored")

        val allExpected = pkgs.all { p ->
            p in expectedSystemPackages ||
                p == ownPackageName ||
                p == "com.android.systemui" ||
                (current.originHostPackage.isNotBlank() && p == current.originHostPackage)
        }
        return if (allExpected) {
            Result(current, Action.HIDE_PANEL_KEEP_SESSION, "expected_system_target_window")
        } else {
            Result(State(), Action.CLEANUP_CLOSE_SESSION, "unexpected_external_app_window")
        }
    }

    fun onTimeout(current: State, nowElapsedMs: Long): Result {
        if (!current.inFlight) return Result(current, Action.IDLE, "timeout_noop_not_in_flight")
        if (nowElapsedMs - current.startedAtElapsedMs >= TIMEOUT_MS) {
            return Result(State(), Action.CLEANUP_CLOSE_SESSION, "external_timeout_120s")
        }
        return Result(current, Action.HIDE_PANEL_KEEP_SESSION, "timeout_not_yet_due")
    }

    fun onBackOrCancel(current: State, reason: String = "user_cancel"): Result {
        if (!current.inFlight) return Result(current, Action.IDLE, "cancel_not_in_flight")
        return Result(State(), Action.CLEANUP_CLOSE_SESSION, reason)
    }
}
