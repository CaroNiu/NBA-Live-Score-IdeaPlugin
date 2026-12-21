package com.caro.nba

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent

/** Marketplace 地址（plugin id 30496） */
internal object MarketplaceLinks {
    /** 评分页 */
    const val REVIEWS_URL = "https://plugins.jetbrains.com/plugin/30496/reviews"
}

/**
 * 评分引导——放在用户有好感的时刻（区别于 RatingPromptActivity 的「装满 7 天后的某次启动弹一次」）：
 * - 分享成功弹窗：刚生成分享图的那一刻
 * - 关注球队赢球的完赛通知
 *
 * 防纠缠：任一入口被点击后全部不再出现；两个入口各自有出现次数上限（出现即计数）。
 */
internal object RatingNudge {
    private const val MAX_SHARE_HINTS = 3
    private const val MAX_WIN_PROMPTS = 5

    /** 分享成功弹窗是否展示评分入口（展示即占一次额度） */
    fun takeShareDialogSlot(settings: NBASettingsState): Boolean {
        if (settings.ratingLinkClicked || settings.ratingHintShownCount >= MAX_SHARE_HINTS) return false
        settings.ratingHintShownCount += 1
        return true
    }

    /** 主队赢球的完赛通知是否带「去评分」（带上即占一次额度） */
    fun takeWinNoticeSlot(settings: NBASettingsState): Boolean {
        if (settings.ratingLinkClicked || settings.ratingWinPromptCount >= MAX_WIN_PROMPTS) return false
        settings.ratingWinPromptCount += 1
        return true
    }

    /** 用户点了评分入口：之后所有评分引导不再出现 */
    fun markClicked(settings: NBASettingsState) {
        settings.ratingLinkClicked = true
    }
}

/** 通知动作：打开 Marketplace 评分页（点击即视为已引导，之后不再提示） */
class OpenMarketplaceRatingAction : AnAction("⭐ 去 Marketplace 评分") {
    override fun actionPerformed(e: AnActionEvent) {
        RatingNudge.markClicked(NBASettingsState.getInstance())
        BrowserUtil.browse(MarketplaceLinks.REVIEWS_URL)
    }
}
