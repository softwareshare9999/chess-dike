/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess.assist

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 单格特征描述子（纯 JVM，复用缓冲，零分配）。
 *
 * 三个互补通道，全部只用格子**中心窗口**（[CellFeatureExtractor.CORE]² 块），
 * 外圈留给选中环、上一步标记圈、光标方框等临时装饰：
 * - [coreAll]：中心窗口亮度描述子（零均值、单位范数）——和该格自己的"空背景"
 *   模板比对（底色/格线交叉图案稳定）；
 * - [core]：中心窗口**墨迹强度**描述子——以棋子盘面（窗口四角）为局部底色，
 *   只保留"字形笔画"相对底色的强度，不同皮肤的盘面底色不参与比对；
 * - [red] / [ink]：墨迹红度与覆盖率。象棋同一兵种红黑字形常常完全一致（都是"車"），
 *   亮度相关性无法区分阵营，必须靠颜色：红子笔画 R−G 明显为正、黑子≈0。
 */
class CellFeature {
    val coreAll = FloatArray(CellFeatureExtractor.CORE * CellFeatureExtractor.CORE)
    val core = FloatArray(CellFeatureExtractor.CORE * CellFeatureExtractor.CORE)

    /** 归一化前的均值（平坦格——如纯色块——用来区分"同色空白"与"不同底色"） */
    var coreAllMean = 0f
    var coreMean = 0f
    var coreAllFlat = false
    var coreFlat = false

    /** 墨迹红度：Σ w·(R−G) / Σ w，w = 与背景色的差异（超过容差部分） */
    var red = 0f

    /** 墨迹覆盖率 0..1：空格接近 0（只剩几条格线） */
    var ink = 0f
}

/**
 * 从 [FastCellSampler] 的 32×32 小图提取 [CellFeature]。
 *
 * 【线程】只用识别 worker 线程（与 OnnxBoardRecognizer 同制式）。
 */
object CellFeatureExtractor {
    /** 中心窗口边长（块数）：20px ≈ 22% 格宽，套住字形主体，又远小于常见标记环半径 */
    const val CORE = 10

    private const val PATCH = FastCellSampler.PATCH

    /** 32×32 小图 -> 块均值描述子的块边长（像素） */
    private const val BLOCK = 2

    /** 红度权重：与背景色的最大通道差超过该值才算墨迹（木色底/浅格线不计入） */
    private const val BG_TOL = 30

    /** 背景色估计用的角块边长（棋子居中，四角必是背景） */
    private const val CORNER_BLOCK = 4

    /**
     * 从 [patch] 的 [offset] 起（连续 [FastCellSampler.PATCH_PIXELS] 个 ARGB）提取特征。
     */
    fun extract(patch: IntArray, offset: Int, out: CellFeature) {
        val corePx = CORE * BLOCK
        val coreStart = (PATCH - corePx) / 2

        // 1) 中心窗口亮度块均值（空格判读用：格线交叉图案，标记环在窗口外）
        var o = 0
        for (gy in 0 until CORE) {
            val rowBase = offset + (coreStart + gy * BLOCK) * PATCH + coreStart
            for (gx in 0 until CORE) {
                val base = rowBase + gx * BLOCK
                var sum = 0
                for (dy in 0 until BLOCK) {
                    val row = base + dy * PATCH
                    for (dx in 0 until BLOCK) sum += luminance(patch[row + dx])
                }
                out.coreAll[o++] = sum.toFloat() / (BLOCK * BLOCK)
            }
        }

        // 2) 中心窗口墨迹强度：局部底色 = 窗口四角均值（棋子盘面/留白），
        //    只保留笔画相对底色的偏离——盘面底色与外圈高亮环都不参与字形比对
        var faceR = 0
        var faceG = 0
        var faceB = 0
        run {
            var sr = 0
            var sg = 0
            var sb = 0
            val last = corePx - CORNER_BLOCK
            for (y in 0 until CORNER_BLOCK) {
                for (x in 0 until CORNER_BLOCK) {
                    var p = patch[offset + (coreStart + y) * PATCH + coreStart + x]
                    sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
                    p = patch[offset + (coreStart + y) * PATCH + coreStart + last + x]
                    sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
                    p = patch[offset + (coreStart + last + y) * PATCH + coreStart + x]
                    sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
                    p = patch[offset + (coreStart + last + y) * PATCH + coreStart + last + x]
                    sr += (p shr 16) and 0xFF; sg += (p shr 8) and 0xFF; sb += p and 0xFF
                }
            }
            val n = 4 * CORNER_BLOCK * CORNER_BLOCK
            faceR = sr / n
            faceG = sg / n
            faceB = sb / n
        }
        o = 0
        for (gy in 0 until CORE) {
            val rowBase = offset + (coreStart + gy * BLOCK) * PATCH + coreStart
            for (gx in 0 until CORE) {
                val base = rowBase + gx * BLOCK
                var sum = 0f
                for (dy in 0 until BLOCK) {
                    val row = base + dy * PATCH
                    for (dx in 0 until BLOCK) {
                        val p = patch[row + dx]
                        val diff = maxOf(
                            abs(((p shr 16) and 0xFF) - faceR),
                            abs(((p shr 8) and 0xFF) - faceG),
                            abs((p and 0xFF) - faceB),
                        )
                        if (diff > BG_TOL) sum += (diff - BG_TOL)
                    }
                }
                out.core[o++] = sum / (BLOCK * BLOCK)
            }
        }

        // 3) 归一化（零均值 + 单位范数；平坦图范数为 0，单独记下均值区分同色/异色）
        out.coreAllMean = meanOf(out.coreAll)
        out.coreAllFlat = normalize(out.coreAll)
        out.coreMean = meanOf(out.core)
        out.coreFlat = normalize(out.core)

        // 4) 墨迹红度/覆盖率：只用中心窗口；以棋子盘面（窗口四角）为参照色——
        //    盘面本身不计入，红度就完全由笔画颜色决定（红≈150+，黑≈0）；
        //    外圈标记环同样在窗口外
        var sumW = 0f
        var sumRG = 0f
        var count = 0
        for (y in coreStart until coreStart + corePx) {
            val row = offset + y * PATCH
            for (x in coreStart until coreStart + corePx) {
                val p = patch[row + x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val diff = maxOf(abs(r - faceR), abs(g - faceG), abs(b - faceB))
                val w = (diff - BG_TOL).toFloat()
                if (w > 0f) {
                    sumW += w
                    sumRG += w * (r - g)
                }
                count++
            }
        }
        if (sumW > 0f) {
            out.red = sumRG / sumW
            out.ink = sumW / (255f * count)
        } else {
            out.red = 0f
            out.ink = 0f
        }
    }

    private fun luminance(p: Int): Int =
        (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8

    /** 原地零均值 + 单位范数；返回 true = 平坦图（范数≈0，已清零） */
    private fun normalize(a: FloatArray): Boolean {
        var mean = 0f
        for (v in a) mean += v
        mean /= a.size
        var sq = 0f
        for (i in a.indices) {
            val v = a[i] - mean
            a[i] = v
            sq += v * v
        }
        if (sq <= 1e-6f) {
            a.fill(0f)
            return true
        }
        val inv = 1f / sqrt(sq)
        for (i in a.indices) a[i] *= inv
        return false
    }

    private fun meanOf(a: FloatArray): Float {
        var mean = 0f
        for (v in a) mean += v
        return mean / a.size
    }
}
