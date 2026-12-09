package com.caro.nba.service

import com.caro.nba.datasource.DataSourceCommon
import com.caro.nba.datasource.impl.findZhibo8IdOrDayBefore
import com.caro.nba.model.NBAGame
import com.caro.nba.model.NewsArticle
import com.caro.nba.model.ShareRecap
import java.time.LocalDate

/**
 * 分享图战报取数：直播吧赛后战报文章（[NewsService.fetchZhanbao]）→ [ShareRecap]
 *
 * - 只有终场比赛才有战报；文章通常在终场后一段时间才发布，未发布返回 null（调用方降级为基础比分卡）
 * - 战报按直播吧比赛 id 取；比分列表曾降级到其他源（gameId 非直播吧体系）时，
 *   按「美东日期 + 两队缩写」反查直播吧 id 再取
 *
 * 不依赖 IntelliJ 平台组件，可在 IDE 之外直接调用验证。
 */
object ShareRecapService {

    /**
     * 取本场比赛的赛后战报内容。
     * @param easternDate 比赛所属的美东日期（反查直播吧 id 用；日期错位一天时反查内部会按前一天兜底）
     */
    fun load(game: NBAGame, easternDate: LocalDate): ShareRecap? {
        if (game.status != "finished") return null
        val article = fetchArticle(game.gameId)
            ?: resolveZhibo8Id(game, easternDate)
                ?.takeIf { it != game.gameId }
                ?.let { fetchArticle(it) }
        return article?.let { ShareRecap.from(it, game.awayTeam.name, game.homeTeam.name) }
    }

    private fun fetchArticle(zhibo8Id: String): NewsArticle? {
        val article = runCatching { NewsService().fetchZhanbao(zhibo8Id).getOrNull() }.getOrNull()
        DataSourceCommon.debugLog("分享图战报: id=$zhibo8Id -> ${if (article != null) "已取到「${article.title}」" else "暂无"}")
        return article
    }

    /** gameId 可能属于其他数据源（新浪 mid / ESPN eventId）时，按日期+队名反查直播吧 id */
    private fun resolveZhibo8Id(game: NBAGame, easternDate: LocalDate): String? {
        val homeAbbr = game.homeTeam.abbreviation
        val awayAbbr = game.awayTeam.abbreviation
        if (homeAbbr.isBlank() || awayAbbr.isBlank()) return null
        return findZhibo8IdOrDayBefore(easternDate, homeAbbr, awayAbbr)
    }
}
