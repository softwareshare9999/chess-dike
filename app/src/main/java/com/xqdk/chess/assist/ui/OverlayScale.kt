/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist.ui

import android.content.Context
import com.xqdk.chess.R

/**
 * 悬浮窗显示大小档（2026-12-13，issue #20 修正）：
 * 整体等比缩放主面板与教练窗，不改 XML 列宽契约；窗口仍是 WRAP_CONTENT，
 * 由两个窗口根 View 的 contentScale/onMeasure 上报缩放后尺寸。
 *
 * 档位取值：标准（现状）/紧凑（85%）/迷你（70%）。屏幕宽度不足 400dp 的机型
 * 首次运行默认"紧凑"（见 AssistConfig.overlayScale 的智能默认）。
 */
enum class OverlayScale(val key: String, val factor: Float, private val labelRes: Int) {
    STANDARD("standard", 1.0f, R.string.overlay_scale_standard),
    COMPACT("compact", 0.85f, R.string.overlay_scale_compact),
    MINI("mini", 0.70f, R.string.overlay_scale_mini),
    ;

    fun label(ctx: Context): String = ctx.getString(labelRes)

    companion object {
        /** 未知/缺失键回退标准档（持久化脏值防御；智能默认在 AssistConfig 层） */
        fun fromKey(key: String?): OverlayScale =
            entries.firstOrNull { it.key == key } ?: STANDARD
    }
}
