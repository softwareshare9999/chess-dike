/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/**
 * 快速逐格采样器（纯 JVM，可单测）。
 *
 * 目的：把"每帧整盘 450×500 透视重采样 + 280×315 缩放 + Swin 全盘分类（真机
 * ~100-180ms）"换成"90 个格子各取 32×32 小图（个位数 ms）"，供
 * [FastCellTemplateBank] 做逐格模板匹配；几何直接复用 RTMPose 四角缓存，零额外推理。
 *
 * 坐标：四角 -> 450×500 俯视图（交点落在 pad 内侧四角），与
 * [OnnxBoardRecognizer] 的 warp 完全一致；每格以交点为中心取 [PATCH_SPAN] 格宽的
 * 正方形（略小于一格，避免吃到相邻棋子边缘）。采样点由俯视图经单应逆变换回到
 * 原帧、双线性插值，因此保留原帧全分辨率（不经过 450×500 的 2.5 倍降采样）。
 *
 * 【雷区】采样计划在构造时一次性算好（约 90×32×32 个点），只在角点变化时重建；
 * 构造/采样都只在识别 worker 线程调用（与 OnnxBoardRecognizer 同制式）。
 */
class FastCellSampler(
    private val frameW: Int,
    private val frameH: Int,
    corners: FloatArray,
) {

    companion object {
        const val CELLS = 90

        /** 每格采样边长（像素）：32×32 留出足够笔画细节，特征层再降到 16×16 */
        const val PATCH = 32
        const val PATCH_PIXELS = PATCH * PATCH

        private const val WARP_W = 450f
        private const val WARP_H = 500f
        private const val WARP_PAD = 50f

        /** 采样边长占格距比例：小于 1 是为了不吃到相邻格的棋子边缘 */
        private const val PATCH_SPAN = 0.92f

        /** 与 OnnxBoardRecognizer.warpBoard 相同的目标角点（俯视图内四角） */
        private val WARP_CORNERS = floatArrayOf(
            WARP_PAD, WARP_PAD,
            WARP_W - WARP_PAD, WARP_PAD,
            WARP_PAD, WARP_H - WARP_PAD,
            WARP_W - WARP_PAD, WARP_H - WARP_PAD,
        )

        /** 两组角点是否等价（0.5px 内视为同一几何，避免抖动静止时反复重建计划） */
        fun sameCorners(a: FloatArray?, b: FloatArray?): Boolean {
            if (a == null || b == null || a.size != b.size) return false
            for (i in a.indices) if (abs(a[i] - b[i]) > 0.5f) return false
            return true
        }
    }

    private val count = CELLS * PATCH_PIXELS
    private val off00 = IntArray(count)
    private val off10 = IntArray(count)
    private val off01 = IntArray(count)
    private val off11 = IntArray(count)
    private val w00 = FloatArray(count)
    private val w10 = FloatArray(count)
    private val w01 = FloatArray(count)
    private val w11 = FloatArray(count)

    init {
        require(corners.size == 8) { "四角需 8 个坐标" }
        val homography = OnnxGeom.solveHomography(corners, WARP_CORNERS)
        val inv = OnnxGeom.invertHomography(homography)
        val stepX = (WARP_W - 2 * WARP_PAD) / 8f
        val stepY = (WARP_H - 2 * WARP_PAD) / 9f
        val side = min(stepX, stepY) * PATCH_SPAN
        val stepPx = side / PATCH
        val maxX = (frameW - 1).toFloat()
        val maxY = (frameH - 1).toFloat()
        var n = 0
        for (row in 0 until 10) {
            val centerY = WARP_PAD + row * stepY
            for (col in 0 until 9) {
                val centerX = WARP_PAD + col * stepX
                val left = centerX - side / 2f
                val top = centerY - side / 2f
                for (py in 0 until PATCH) {
                    val wy = top + (py + 0.5f) * stepPx
                    for (px in 0 until PATCH) {
                        val wx = left + (px + 0.5f) * stepPx
                        val den = inv[6] * wx + inv[7] * wy + inv[8]
                        var sx = ((inv[0] * wx + inv[1] * wy + inv[2]) / den).toFloat()
                        var sy = ((inv[3] * wx + inv[4] * wy + inv[5]) / den).toFloat()
                        if (sx < 0f) sx = 0f else if (sx > maxX) sx = maxX
                        if (sy < 0f) sy = 0f else if (sy > maxY) sy = maxY
                        val x0 = floor(sx).toInt()
                        val y0 = floor(sy).toInt()
                        val fx = sx - x0
                        val fy = sy - y0
                        val x1 = min(x0 + 1, frameW - 1)
                        val y1 = min(y0 + 1, frameH - 1)
                        off00[n] = y0 * frameW + x0
                        off10[n] = y0 * frameW + x1
                        off01[n] = y1 * frameW + x0
                        off11[n] = y1 * frameW + x1
                        val ax = 1f - fx
                        val ay = 1f - fy
                        w00[n] = ax * ay
                        w10[n] = fx * ay
                        w01[n] = ax * fy
                        w11[n] = fx * fy
                        n++
                    }
                }
            }
        }
    }

    /**
     * 采样一帧到 [dst]（按格子顺序连续排列，每格 [PATCH_PIXELS] 个 ARGB）。
     *
     * @param dst 长度至少 [CELLS]×[PATCH_PIXELS]
     */
    fun sample(frame: IntArray, dst: IntArray) {
        require(frame.size >= frameW * frameH) { "帧像素数与尺寸不符" }
        var o = 0
        for (i in 0 until count) {
            val p00 = frame[off00[i]]
            val p10 = frame[off10[i]]
            val p01 = frame[off01[i]]
            val p11 = frame[off11[i]]
            val a00 = w00[i]
            val a10 = w10[i]
            val a01 = w01[i]
            val a11 = w11[i]
            val r = (a00 * ((p00 shr 16) and 0xFF) + a10 * ((p10 shr 16) and 0xFF) +
                a01 * ((p01 shr 16) and 0xFF) + a11 * ((p11 shr 16) and 0xFF)).toInt()
            val g = (a00 * ((p00 shr 8) and 0xFF) + a10 * ((p10 shr 8) and 0xFF) +
                a01 * ((p01 shr 8) and 0xFF) + a11 * ((p11 shr 8) and 0xFF)).toInt()
            val b = (a00 * (p00 and 0xFF) + a10 * (p10 and 0xFF) +
                a01 * (p01 and 0xFF) + a11 * (p11 and 0xFF)).toInt()
            dst[o++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}
