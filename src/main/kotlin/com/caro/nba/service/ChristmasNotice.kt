package com.caro.nba.service

import com.caro.nba.NBASettingsState
import com.caro.nba.NBAScorePanel
import com.caro.nba.datasource.DataSourceCommon
import com.caro.nba.model.GameTime
import com.caro.nba.model.NBAGame
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * 圣诞大战提醒（美东 12 月 25 日的全年焦点比赛日；北京时间落在 12 月 26 日凌晨到中午）
 *
 * 三条通知，面向全部装机用户（含未关注球队的沉睡用户），受「比赛通知」总开关控制：
 * 1. 比赛日前一天 15:00 之后：「明日开打」+ 全部对阵与本地开球时刻——全年最好的召回时机
 * 2. 比赛日当天首次检查：「今日赛程」+ 实时状态
 * 3. 圣诞大战之后的第一个比赛日：「战报」+ 终场比分（「比赛日」= 当天有 NBA 比赛，不是比赛日就顺延）
 *
 * - 比赛日的本地日期由赛程本身推出来（最早一场的本地日期），任何时区都适用
 * - 数据拉取失败或有比赛没打完时不置位，下一轮（每小时）重试
 * - 通知复用「NBA Score Notifications」组与 OpenNbaScoreToolWindowAction
 */
object ChristmasNotice {

    /** 「明日开打」最早发送时刻（本地时间）：比赛日前一天的下午 */
    private val EVE_NOTICE_AFTER: LocalTime = LocalTime.of(15, 0)

    /** 一轮检查的结果：当天是否发出了「今日赛程」「战报」（晨间提醒据此省掉与之重复的部分） */
    class Outcome(val scheduleSent: Boolean = false, val resultsSent: Boolean = false) {
        companion object {
            internal val NONE = Outcome()
        }
    }

    /**
     * 由 DailyBriefingWatcher 每轮检查时调用（后台线程，含网络请求）。
     * @param now 本地时间（便于测试注入）
     */
    fun check(settings: NBASettingsState, today: LocalDate, now: LocalTime = LocalTime.now()): Outcome {
        if (!settings.notifyEnabled) return Outcome.NONE
        // 只在圣诞前后一周才去拉赛程，其余日期零请求（比赛日及其后第一个比赛日的本地日期视时区在 12-25 ~ 12-29 之间）
        if (today.monthValue != 12 || today.dayOfMonth !in 23..30) return Outcome.NONE

        val games = NBADataService().getGames(LocalDate.of(today.year, 12, 25)).getOrNull()?.games
        if (games.isNullOrEmpty()) return Outcome.NONE
        val gameDay = games.mapNotNull { GameTime.start(it)?.toLocalDate() }.minOrNull() ?: return Outcome.NONE

        val isEve = today == gameDay.minusDays(1)
        val isDay = today == gameDay
        if (!isEve && !isDay) return checkResults(settings, today, gameDay, games)

        if (isEve && now.isBefore(EVE_NOTICE_AFTER)) return Outcome.NONE
        val todayStr = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        if (settings.christmasNoticeDate == todayStr) return Outcome.NONE

        val followed = settings.followedTeams.toSet()
        if (isEve) {
            notify(
                "🎄 圣诞大战明日开打",
                christmasNoticeLines(games, followed, showStatus = false) +
                    "<br><span style='color:gray'>点「打开 NBA Score」关注球队，开赛 / 关键分 / 完赛自动提醒</span>"
            )
        } else {
            notify(
                "🎄 圣诞大战今日赛程",
                christmasNoticeLines(games, followed, showStatus = true) +
                    "<br><span style='color:gray'>点「打开 NBA Score」看文字直播与弹幕，完赛一键生成战报分享图</span>"
            )
        }
        settings.christmasNoticeDate = todayStr
        return if (isDay) Outcome(scheduleSent = true) else Outcome.NONE
    }

    /** 圣诞大战战报：之后的第一个比赛日发终场比分。数据没取到 / 没打完 / 当天不是比赛日都先不发，下一轮再试 */
    private fun checkResults(settings: NBASettingsState, today: LocalDate, gameDay: LocalDate, christmasGames: List<NBAGame>): Outcome {
        val todayStr = today.format(DateTimeFormatter.ISO_LOCAL_DATE)
        if (settings.christmasNoticeDate == todayStr) return Outcome.NONE

        val todayGames = NBADataService().getGames(NBAScorePanel.toEasternDate(today)).getOrNull()?.games
            ?: return Outcome.NONE
        val finished = christmasGames.filter { it.status == "finished" }
        if (!christmasResultsReady(christmasGames, finished, today, gameDay, todayGames.size)) return Outcome.NONE

        notify(
            "🎄 圣诞大战战报",
            christmasNoticeLines(finished, settings.followedTeams.toSet(), showStatus = true) +
                "<br><span style='color:gray'>今日共 ${todayGames.size} 场，点「打开 NBA Score」看赛程；圣诞大战的分享图带圣诞主题</span>"
        )
        settings.christmasNoticeDate = todayStr
        return Outcome(resultsSent = true)
    }

    private fun notify(title: String, htmlContent: String) {
        ApplicationManager.getApplication().invokeLater {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("NBA Score Notifications")
                .createNotification(title, htmlContent, NotificationType.INFORMATION)
                .addAction(OpenNbaScoreToolWindowAction())
                .notify(null)
        }
    }
}

/**
 * 「圣诞大战战报」是否可以发：今天是圣诞大战之后、且是之后第一个比赛日（当天有 NBA 比赛，不是比赛日就顺延），
 * 并且比赛都打完了。
 *
 * - 次日之内（today == gameDay + 1）要求全部完赛，还在打就等
 * - 再往后（延期等异常）按已完赛的结果发，但只要有比赛仍在进行就继续等
 * - 超过 gameDay + 5 不再发
 *
 * @param finished 圣诞大战中已完赛的比赛
 * @param todayGameCount 今天（请求日期口径）的 NBA 场次数；0 = 今天不是比赛日
 */
internal fun christmasResultsReady(
    christmasGames: List<NBAGame>,
    finished: List<NBAGame>,
    today: LocalDate,
    gameDay: LocalDate,
    todayGameCount: Int
): Boolean {
    if (!today.isAfter(gameDay) || today.isAfter(gameDay.plusDays(5))) return false
    if (todayGameCount <= 0) return false
    if (christmasGames.any { it.status == "in_progress" }) return false
    if (finished.isEmpty()) return false
    if (today == gameDay.plusDays(1) && finished.size < christmasGames.size) return false
    return true
}

/**
 * 圣诞大战提醒正文：每场一行，按开球时间排序。关注球队加粗；有比分时领先（获胜）的一方也加粗。
 * @param showStatus false = 只列开球时刻与对阵（赛前）；true = 已开赛的换成实时比分 / 终场比分
 */
internal fun christmasNoticeLines(games: List<NBAGame>, followed: Set<String>, showStatus: Boolean): String {
    fun name(raw: String, highlight: Boolean = false): String {
        val normalized = DataSourceCommon.normalizeChineseTeamName(raw)
        return if (highlight || normalized in followed) "<b>$normalized</b>" else normalized
    }
    return games
        .sortedBy { GameTime.start(it)?.toInstant() ?: Instant.MAX }
        .joinToString("<br>") { g ->
            when {
                !showStatus || g.status == "scheduled" ->
                    "${GameTime.localKickoff(g) ?: "--:--"}  ${name(g.awayTeam.name)} vs ${name(g.homeTeam.name)}"
                g.status == "finished" ->
                    "✅ ${name(g.awayTeam.name, g.awayScore > g.homeScore)} " +
                        "<b>${g.awayScore} - ${g.homeScore}</b> ${name(g.homeTeam.name, g.homeScore > g.awayScore)}"
                else ->
                    "🔴 <b>${g.awayScore} - ${g.homeScore}</b> " +
                        "${name(g.awayTeam.name, g.awayScore > g.homeScore)} vs ${name(g.homeTeam.name, g.homeScore > g.awayScore)}" +
                        "（${g.getStatusDisplay()}）"
            }
        }
}
