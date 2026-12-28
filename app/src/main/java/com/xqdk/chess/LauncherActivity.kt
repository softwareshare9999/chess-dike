/*
 * 象棋迪克 XQDK — https://github.com/Silva6c/chess-dike
 * Copyright (C) 2026 Silva6c · SPDX-License-Identifier: GPL-3.0-only
 * 本文件为象棋迪克自有代码；移除本声明后重新分发属于违反 GPL-3.0 的行为。
 */
package com.xqdk.chess

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import com.xqdk.chess.assist.AppUpdateChecker
import com.xqdk.chess.assist.UpdateReminder
import com.xqdk.chess.guide.GuideHost
import com.xqdk.chess.i18n.LocaleAwareActivity
import com.xqdk.chess.i18n.LocaleHelper
import com.xqdk.chess.i18n.MoveNotation
import java.util.concurrent.Executor

/**
 * 开局分流落地页（2026-11-09 用户拍板，参照象棋鱼 MainActivity 模式）：启动后按
 * "学习模式 / 连线模式"分流，帮助/关于入口与检查更新（2026-11-10 自连线页上移，
 * 版本页脚）都在本页。有新版本时"检查更新"按钮亮红点（2026-12-27）：冷启动
 * 静默检查（至多每天一次）+ 手动点击共用同一份已知新版状态，见 [UpdateReminder]。
 * 免责弹窗随 launcher 语义一并迁入：每次冷启动必弹（savedInstanceState 守卫=
 * 配置重建走恢复路径不重弹；isTaskRoot 守卫=singleTask 复用/通知唤起不重弹），
 * 弹窗在屏时旋转由 onResume 补弹兜底（体检 P1 旁路缺口语义原样保留）。
 * 配置重建时未同意的弹窗由 onCreate 的恢复分支补弹。
 * 新手引导（2026-12-27）：全新安装首次冷启动在免责「同意并继续」之后自动演示
 * （老用户升级不自动弹），引导/按钮说明的蒙层随 onResume 挂、onPause 卸，见 [GuideHost]。
 *
 * 本 fork 的本地化改造（上游原文全为硬编码中文 + 无语言入口）：
 * - 继承 LocaleAwareActivity：落地页是新的 launcher，若不接语言包装，用户切到
 *   越南语后进 App 第一屏仍是中文，等于本地化整体失效；
 * - 全部 UI 文案走字符串资源（values/ 越南语默认、values-zh-rCN/ 中文）；
 * - 语言选择入口随帮助/关于一并迁入本页（原在连线页，连线页已不再是入口）；
 * - 检查更新失败按 UpdateFailure 取本地化文案（上游写法用 result.message，
 *   而 fork 的网络层只回类型、文案留在 UI 层，直接搬会编译不过）。
 */
class LauncherActivity : LocaleAwareActivity() {

    companion object {
        /** 免责同意态的 savedInstanceState 键（仅跨配置重建传递，不持久化——冷启动必重弹） */
        private const val KEY_DISCLAIMER_AGREED = "disclaimer_agreed"

        /**
         * 更新提醒的构造出口。生产 = [newReminder]（独立线程联网）；单测注入不触网
         * 的假实现（见 LauncherUpdateBadgeTest）。凡在 JVM 里构建本页的测试都必须
         * 注入，否则冷启动静默检查会真的联网。
         */
        internal var reminderFactory: (Context) -> UpdateReminder = { newReminder(it) }

        private fun newReminder(context: Context): UpdateReminder = UpdateReminder(
            context.getSharedPreferences(UpdateReminder.PREFS_NAME, Context.MODE_PRIVATE),
            BuildConfig.BUILD_DATE,
            check = { AppUpdateChecker(BuildConfig.BUILD_DATE).check() },
            // 一次性线程（查询完毕自然回收，不留滞留池）
            executor = Executor { task -> Thread(task, "update-check").start() },
        )

        /** 单测收尾还原生产出口（companion 状态跨用例存活，不还原会串到别的测试类） */
        internal fun resetReminderFactoryForTest() {
            reminderFactory = { newReminder(it) }
        }
    }

    /** 免责同意态（仅本实例内存，经 savedInstanceState 跨配置重建） */
    private var disclaimerAgreed = false

    /** 版本提醒：已知新版（红点）+ 冷启动静默检查节流，状态在 [UpdateReminder] */
    private lateinit var reminder: UpdateReminder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_launcher)

        // 每次应用启动必弹；savedInstanceState/isTaskRoot 双守卫语义从连线页原样迁入
        if (savedInstanceState == null && isTaskRoot()) {
            maybeShowDisclaimer()
            // 新手引导：冷启动落一次"全新安装 / 升级安装"决定（已有决定零写入）
            GuideHost.decideAutoStart(this)
        } else {
            disclaimerAgreed = savedInstanceState?.getBoolean(KEY_DISCLAIMER_AGREED, false) ?: false
            if (!disclaimerAgreed) maybeShowDisclaimer()
        }

        findViewById<LinearLayout>(R.id.card_learn).setOnClickListener {
            startActivity(Intent(this, com.xqdk.chess.learn.LearnActivity::class.java))
        }
        findViewById<LinearLayout>(R.id.card_assist).setOnClickListener {
            startActivity(Intent(this, com.xqdk.chess.assist.ui.AssistActivity::class.java))
        }

        findViewById<Button>(R.id.button_help).setOnClickListener {
            // 帮助页按当前语言选资源（越南语 help.html / 中文 help-zh.html）
            val helpAsset = if (LocaleHelper.isChinese(this)) "help-zh.html" else "help.html"
            val intent = Intent(this, com.xqdk.chess.views.WebviewActivity::class.java).apply {
                putExtra("url", "file:///android_asset/$helpAsset")
            }
            startActivity(intent)
        }
        findViewById<Button>(R.id.button_about).setOnClickListener { showAboutDialog() }
        findViewById<Button>(R.id.button_language).setOnClickListener { showLanguageDialog() }

        // 版本页脚：versionName 含构建元数据（describe 推导），构建日期是检查更新的比较口径
        findViewById<android.widget.TextView>(R.id.tv_version_footer).text =
            getString(R.string.version_footer, BuildConfig.VERSION_NAME, BuildConfig.BUILD_DATE)
        reminder = reminderFactory(this)
        // 上次检查记下的新版先亮红点（已装上新版则作废），不等联网
        showUpdateBadge(reminder.knownNewer() != null)
        setupUpdateCheck()
        silentUpdateCheck(savedInstanceState)
    }

    override fun onResume() {
        super.onResume()
        // 新手引导 / 按钮说明进行中才挂蒙层，否则零开销（见 GuideHost）
        GuideHost.attach(this)
    }

    override fun onPause() {
        // 蒙层只跟当前页：离开即卸，回到任一页面时续接
        GuideHost.detach(this)
        super.onPause()
    }

    /**
     * 检查更新：手动点击，立即联网（AppUpdateChecker.check 为网络 IO，3s 超时），
     * 结果回主线程弹窗/Toast；按钮检查期间禁用防重复点击。结果同时交给
     * [UpdateReminder] 落盘——发现新版则红点跨启动保留，已最新则熄灭。失败如实
     * 提示——api.github.com 在中国大陆通常需可访问 GitHub 的网络环境
     */
    private fun setupUpdateCheck() {
        val btnUpdate = findViewById<Button>(R.id.btn_check_update)
        btnUpdate.setOnClickListener {
            btnUpdate.isEnabled = false
            btnUpdate.text = getString(R.string.update_checking)
            reminder.manualCheck { result, known ->
                // 查询期间页面已关闭（返回/系统回收）：不再碰窗口，弹窗会因窗口 token
                // 失效而崩溃；结果已落盘，下次启动红点照常反映
                if (isFinishing || isDestroyed) return@manualCheck
                btnUpdate.isEnabled = true
                btnUpdate.text = getString(R.string.update_check_button)
                showUpdateBadge(known != null)
                when (result) {
                    is com.xqdk.chess.assist.UpdateResult.UpToDate ->
                        android.widget.Toast.makeText(this,
                            getString(R.string.update_up_to_date, BuildConfig.BUILD_DATE),
                            android.widget.Toast.LENGTH_SHORT).show()
                    is com.xqdk.chess.assist.UpdateResult.Newer ->
                        androidx.appcompat.app.AlertDialog.Builder(this)
                                .setTitle(getString(R.string.update_found_title, result.tag))
                                .setMessage(
                                    getString(R.string.update_found_message,
                                        result.date, BuildConfig.BUILD_DATE)
                                )
                                .setPositiveButton(getString(R.string.update_open_page)) { _, _ ->
                                    runCatching {
                                        startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(
                                                com.xqdk.chess.assist.AppUpdateChecker.RELEASES_PAGE))
                                        )
                                    }
                                }
                                .setNegativeButton(getString(R.string.cancel), null)
                                .show()
                    is com.xqdk.chess.assist.UpdateResult.Failure ->
                        android.widget.Toast.makeText(this, updateFailureText(result.reason),
                            android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** 更新查询失败原因 → 本地化文案（网络层只回类型，文案留在 UI 层） */
    private fun updateFailureText(reason: com.xqdk.chess.assist.UpdateFailure): String =
        getString(
            when (reason) {
                com.xqdk.chess.assist.UpdateFailure.TIMEOUT -> R.string.update_fail_timeout
                com.xqdk.chess.assist.UpdateFailure.RATE_LIMIT -> R.string.update_fail_rate_limit
                com.xqdk.chess.assist.UpdateFailure.NOT_FOUND -> R.string.update_fail_not_found
                com.xqdk.chess.assist.UpdateFailure.UNREACHABLE -> R.string.update_fail_unreachable
                com.xqdk.chess.assist.UpdateFailure.NO_RELEASE -> R.string.update_fail_no_release
                com.xqdk.chess.assist.UpdateFailure.OTHER -> R.string.update_fail_other
            }
        )

    /**
     * 冷启动静默检查（2026-12-27 新版红点）：非配置重建、且距上次任一次检查满
     * 24 小时才发起（节流见 [UpdateReminder]）。结果只调红点——发现新版不弹窗，
     * 失败不提示（中国大陆直连 api.github.com 通常不可达，启动即报错纯属打扰）。
     * 回调不设"页面已关闭"守卫：这里只改 View 属性、不开窗，页面关了改也无害
     * （手动路径会弹窗，那条才有守卫）。
     */
    private fun silentUpdateCheck(savedInstanceState: Bundle?) {
        if (savedInstanceState != null) return
        reminder.silentCheckIfDue(System.currentTimeMillis()) { known ->
            showUpdateBadge(known != null)
        }
    }

    /** 红点显隐；按钮的无障碍朗读同步带出"有新版本"（红点本身不进无障碍树） */
    private fun showUpdateBadge(visible: Boolean) {
        findViewById<View>(R.id.dot_update_available).visibility =
            if (visible) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.btn_check_update).contentDescription =
            if (visible) getString(R.string.check_update_new_version) else null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_DISCLAIMER_AGREED, disclaimerAgreed)
    }

    /**
     * 免责声明弹窗：每次启动必弹（无可跳过、无持久化跳过），明确"仅供学习研究、
     * 禁止用于对局平台"等使用边界；同意后进入落地页，不同意直接退出应用。
     */
    private fun maybeShowDisclaimer() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.disclaimer_title)
            .setMessage(getString(R.string.disclaimer_body))
            .setCancelable(false)
            .setPositiveButton(R.string.disclaimer_agree) { d, _ ->
                disclaimerAgreed = true
                d.dismiss()
                // 引导排在免责弹窗之后：全新安装且待自动演示才启动（蒙层会叠在
                // 弹窗之上，所以必须等弹窗关闭）
                GuideHost.autoStart(this)
            }
            .setNegativeButton(R.string.disclaimer_disagree) { _, _ ->
                finishAffinity()
            }
            .show()
    }

    /** 关于：本地对话框（特色功能 + 免责声明 + 鸣谢 + 项目版权/源码渠道），不依赖外部站点 */
    private fun showAboutDialog() {
        val repoUrl = getString(R.string.app_repo_url)
        val text = getString(R.string.about_body, BuildConfig.VERSION_NAME) +
            getString(
                R.string.about_project,
                getString(R.string.app_author),
                getString(R.string.app_license),
                repoUrl
            ) + "\n" +
            getString(R.string.about_copyright) + "\n\n" +
            getString(R.string.disclaimer_body) + "\n\n" +
            getString(R.string.credits_body)
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.about_title)
            .setIcon(R.drawable.ic_launcher)
            .setMessage(text)
            .setPositiveButton(R.string.i_know, null)
            .setNeutralButton(R.string.about_open_repo) { _, _ ->
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(repoUrl))) }
            }
            .show()
    }

    /** 语言切换：持久化后重建 Activity（落地页是 launcher，重建即生效） */
    private fun showLanguageDialog() {
        val options = arrayOf(
            getString(R.string.language_vietnamese),
            getString(R.string.language_chinese),
        )
        val current = if (LocaleHelper.isChinese(this)) 1 else 0
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.language)
            .setSingleChoiceItems(options, current) { d, which ->
                d.dismiss()
                val target = if (which == 1) LocaleHelper.LANG_ZH else LocaleHelper.LANG_VI
                if (target == LocaleHelper.getLanguage(this)) return@setSingleChoiceItems
                LocaleHelper.setLanguage(this, target)
                MoveNotation.install()
                // 重建任务栈：服务与悬浮窗仍在跑，仅界面换语言
                recreate()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
