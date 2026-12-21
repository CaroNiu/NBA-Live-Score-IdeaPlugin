package com.caro.nba.service

import com.caro.nba.NBASettingsState
import com.caro.nba.ShareImageDialog
import com.caro.nba.ShareImageGenerator
import com.caro.nba.UsageTracker
import com.caro.nba.model.NBAGame
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 关注球队比分监听（应用级单例）
 *
 * 职责：
 * 1. 定时轮询「关注的球队」在美东今天的比赛（走 NBADataService 多源降级链）
 * 2. 检测状态迁移发 IDE 通知：开赛 / 进入新的一节 / 关键分（分差 ≤5）/ 完赛
 *    （完赛通知带「生成分享图」入口——主队刚打完球是最愿意分享的时刻）
 * 3. 维护「关注比赛列表」推给状态栏 widget，多场时由 widget 轮播显示
 *
 * 设计要点：
 * - 通知每场比赛每类只发一次（快照 announced 集合去重），重启 IDE 不补发旧状态
 * - 有人订阅才轮询（状态栏 widget 注册即订阅；全部注销自动停轮询，不浪费请求）
 * - 轮询节奏：有进行中的关注比赛 15s，其余 60s（等开赛）；设置变更即时生效
 * - 线程模型与各面板一致：协程内同步请求，结果经 invokeLater 回 EDT 通知订阅者
 */
object FollowScoreWatcher {

    /** 有进行中的关注比赛时的轮询间隔 */
    private const val ACTIVE_INTERVAL_MS = 15_000L

    /** 无进行中比赛时的轮询间隔（等开赛/等关注配置变化） */
    private const val IDLE_INTERVAL_MS = 60_000L

    /** 关注比赛全部完赛后：数据不再变化，降到 5 分钟低频（仅保留通知/状态栏的基本检查） */
    private const val FINISHED_INTERVAL_MS = 300_000L

    /** 订阅者：状态栏 widget 等，回调在 EDT */
    interface Listener {
        fun onFollowedGamesChanged(games: List<NBAGame>)
    }

    private data class Snapshot(
        val status: String,
        val period: Int,
        val scoreDiff: Int,
        val announced: MutableSet<String>
    )

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val snapshots = ConcurrentHashMap<String, Snapshot>()

    @Volatile
    private var pollJob: Job? = null

    @Volatile
    private var refreshRequested = false

    @Volatile
    private var disposed = false

    /** 分享图生成中（通知动作防连点：避免同一场比赛弹出多个预览） */
    @Volatile
    private var shareGenerating = false

    /** 当前关注比赛列表（最近一次轮询结果，供 widget 初始化/轮播显示） */
    @Volatile
    var followedGames: List<NBAGame> = emptyList()
        private set

    // ---------------- 订阅 ----------------

    fun addListener(listener: Listener) {
        listeners.addIfAbsent(listener)
        startPollingIfNeeded()
        // 立即把已有结果推给新订阅者（首次注册时通常为空列表，widget 先隐藏）
        notifyListeners()
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty()) {
            pollJob?.cancel()
            pollJob = null
        }
    }

    /** 设置页 apply 后调用：关注球队/开关可能变化，清快照并立即重新拉取 */
    fun onSettingsChanged() {
        snapshots.clear()
        if (listeners.isNotEmpty()) startPollingIfNeeded()
    }

    /**
     * 手动刷新（状态栏刷新按钮等调用）：打断本轮等待立即拉一次。
     * 轮询等待按 200ms 分片，标记位在下一个分片即被响应。
     */
    fun refreshNow() {
        refreshRequested = true
        startPollingIfNeeded()
    }

    // ---------------- 轮询 ----------------

    private fun startPollingIfNeeded() {
        if (disposed || pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive) {
                refreshRequested = false
                val interval = pollOnce()
                // 分片等待：期间手动刷新请求可立即唤醒下一轮
                var waited = 0L
                while (isActive && !refreshRequested && waited < interval) {
                    delay(200)
                    waited += 200
                }
            }
        }
    }

    /**
     * 单轮轮询：拉关注球队比赛 → 迁移检测发通知 → 推送焦点比赛
     * @return 下一轮间隔毫秒
     */
    private fun pollOnce(): Long {
        val settings = NBASettingsState.getInstance()
        val followed = settings.followedTeams
        if (followed.isEmpty() || listeners.isEmpty()) return IDLE_INTERVAL_MS * 2
        // 状态栏与通知都关了：没有消费者，不发请求（重新开启经 onSettingsChanged 即时生效）
        if (!settings.statusBarEnabled && !settings.notifyEnabled) return IDLE_INTERVAL_MS * 2

        val today = LocalDate.now(ZoneId.of("America/New_York"))
        val result = NBADataService().getGames(today)
        val followedSet = followed.toSet()
        val games = result.getOrNull()?.games?.filter { g ->
            g.awayTeam.name in followedSet || g.homeTeam.name in followedSet
        } ?: emptyList()

        if (result.isSuccess) {
            // 拉取失败时保留旧列表（数据源抖动不应让状态栏 widget 闪烁消失）
            followedGames = games
            if (games.isNotEmpty()) detectAndNotify(games, today)
        }
        notifyListeners()

        return when {
            games.any { it.status == "in_progress" } -> ACTIVE_INTERVAL_MS
            games.isNotEmpty() && games.all { it.status == "finished" } -> FINISHED_INTERVAL_MS
            else -> IDLE_INTERVAL_MS
        }
    }

    // ---------------- 状态迁移与通知 ----------------

    /**
     * 按比赛对比状态快照，触发一次性通知：
     * - scheduled -> in_progress：开赛
     * - period 增加：进入第 N 节 / 加时
     * - 进行中分差 <=5 且上次 >5：关键分时刻（一场最多提醒一次）
     * - -> finished：完赛 + 最终比分（通知带「生成分享图」入口）
     * @param easternDate 本轮轮询的美东日期（分享图取战报时反查直播吧 id 用）
     */
    private fun detectAndNotify(games: List<NBAGame>, easternDate: LocalDate) {
        for (game in games) {
            val old = snapshots[game.gameId]
            val newDiff = Math.abs(game.homeScore - game.awayScore)
            val announced: MutableSet<String> = old?.announced ?: initialAnnounced(game)

            if (old != null) {
                if (old.status == "scheduled" && game.status == "in_progress" && "start" !in announced) {
                    announced += "start"
                    notifyInfo("比赛开始", "${game.awayTeam.name} vs ${game.homeTeam.name} 已开赛")
                }
                if (game.status == "in_progress" && game.period > old.period && game.period >= 1 && "q${game.period}" !in announced) {
                    announced += "q${game.period}"
                    notifyInfo(
                        if (game.period <= 4) "进入第${game.period}节" else "进入加时",
                        "${game.awayTeam.name} ${game.awayScore}-${game.homeScore} ${game.homeTeam.name}"
                    )
                }
                if (game.status == "in_progress" && newDiff <= 5 && old.scoreDiff > 5 && "clutch" !in announced) {
                    announced += "clutch"
                    notifyInfo(
                        "关键分时刻（分差 $newDiff）",
                        "${game.awayTeam.name} ${game.awayScore}-${game.homeScore} ${game.homeTeam.name}，比赛胶着"
                    )
                }
                if (old.status != "finished" && game.status == "finished" && "finish" !in announced) {
                    announced += "finish"
                    // 关注的球队赢球：情绪最高点，带一次「去 Marketplace 评分」（没点过且最多 5 次）
                    val settings = NBASettingsState.getInstance()
                    val winner = when {
                        game.homeScore > game.awayScore -> game.homeTeam.name
                        game.awayScore > game.homeScore -> game.awayTeam.name
                        else -> null
                    }
                    val ratingAction = if (winner != null && winner in settings.followedTeams &&
                        com.caro.nba.RatingNudge.takeWinNoticeSlot(settings)
                    ) {
                        listOf(com.caro.nba.OpenMarketplaceRatingAction())
                    } else {
                        emptyList()
                    }
                    notifyInfo(
                        "比赛结束",
                        "最终比分：${game.awayTeam.name} ${game.awayScore}-${game.homeScore} ${game.homeTeam.name}",
                        // 完赛即分享：分享图（带插件二维码）此前只有比分卡片右键菜单一个入口
                        extraActions = listOf(ShareGameImageAction(game, easternDate)) + ratingAction
                    )
                    // 战报探测（完赛闭环）：直播吧为该场发布了战报则追加提醒。
                    // 战报多在终场后几分钟内发布，只在终场那一刻探一次几乎必然落空——
                    // 改为终场后 0 / 2 / 6 / 12 分钟各探一次，命中即停。该提醒出现时分享图能带上全文战报
                    val finishedGame = game
                    Thread {
                        for (waitMs in longArrayOf(0, 2 * 60_000L, 4 * 60_000L, 6 * 60_000L)) {
                            try {
                                if (waitMs > 0) Thread.sleep(waitMs)
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                            val article = runCatching { NewsService().fetchZhanbao(finishedGame.gameId).getOrNull() }.getOrNull()
                            if (article != null) {
                                runCatching {
                                    notifyInfo(
                                        "📝 战报已发布",
                                        "${article.title}——详情页点击「📰 战报」查看",
                                        extraActions = listOf(ShareGameImageAction(finishedGame, easternDate, "📸 生成战报分享图"))
                                    )
                                }
                                return@Thread
                            }
                        }
                    }.apply { isDaemon = true }.start()
                }
            }

            snapshots[game.gameId] = Snapshot(game.status, game.period, newDiff, announced)
        }
        // 清理已完赛的快照，避免长期驻留
        snapshots.keys.retainAll(games.map { it.gameId }.toSet())
    }

    /** 首次见到的比赛：按当前状态预填 announced，避免「IDE 启动即轰炸」补发旧状态 */
    private fun initialAnnounced(game: NBAGame): MutableSet<String> = when (game.status) {
        "finished" -> mutableSetOf("start", "finish")
        "in_progress" -> mutableSetOf("start")
        else -> mutableSetOf()
    }

    /**
     * @param extraActions 排在「打开 NBA Score」之后的附加通知动作（如完赛通知的生成分享图）
     */
    private fun notifyInfo(title: String, content: String, extraActions: List<AnAction> = emptyList()) {
        if (!NBASettingsState.getInstance().notifyEnabled) return
        ApplicationManager.getApplication().invokeLater {
            val notification = NotificationGroupManager.getInstance()
                .getNotificationGroup("NBA Score Notifications")
                .createNotification(title, content, NotificationType.INFORMATION)
                .addAction(OpenNbaScoreToolWindowAction())
            extraActions.forEach { notification.addAction(it) }
            notification.notify(null)
        }
    }

    /**
     * 生成分享图：后台生成（战报文章与队徽网络加载），EDT 复制到剪贴板并弹预览（与比分卡片的分享入口同一套主题/水印设置）。
     * 终场比赛会带上赛后战报（未发布则为基础比分卡）。
     * 通知入口没有所属面板，日期标签取当天——完赛通知在比赛当日触发。
     * @param project 事件所属项目，通知无项目上下文时可为 null（预览弹窗退化为无父窗口）
     * @param easternDate 比赛所属的美东日期（取战报时反查直播吧 id 用）
     */
    fun showSharePreview(project: Project?, game: NBAGame, easternDate: LocalDate) {
        if (shareGenerating) return
        shareGenerating = true
        scope.launch {
            val settings = NBASettingsState.getInstance()
            val dateLabel = LocalDate.now().format(DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA))
            val recap = ShareRecapService.load(game, easternDate)
            val image = runCatching {
                ShareImageGenerator.generate(
                    game,
                    dateLabel,
                    // 圣诞大战且用户仍用默认主题时自动换成圣诞主题
                    ShareImageGenerator.themeFor(settings.shareImageTheme, game),
                    settings.shareImageWatermark,
                    recap
                )
            }.getOrNull()
            ApplicationManager.getApplication().invokeLater {
                shareGenerating = false
                if (image == null) {
                    notifyInfo("分享图生成失败", "队徽网络加载异常，请稍后在比分卡片右键「生成分享图」重试")
                    return@invokeLater
                }
                ShareImageGenerator.copyToClipboard(image)
                ShareImageDialog(project, image, ShareImageDialog.noteFor(game, recap)).show()
            }
        }
    }

    private fun notifyListeners() {
        val games = followedGames
        ApplicationManager.getApplication().invokeLater {
            listeners.forEach { it.onFollowedGamesChanged(games) }
        }
    }
}

/** 通知动作：激活 NBA Score 工具窗口 */
class OpenNbaScoreToolWindowAction : AnAction("打开 NBA Score") {
    override fun actionPerformed(e: AnActionEvent) {
        val project: Project? = e.project
        if (project != null) {
            ToolWindowManager.getInstance(project).getToolWindow("NBA Score")?.activate(null)
        }
    }
}

/**
 * 通知动作：为这场比赛生成分享图（完赛通知入口；终场且战报已发布时分享图带全文战报）。
 * 比赛快照取自完赛那一刻，通知停留期间随时可点，比分均为最终值。
 * @param easternDate 比赛所属的美东日期（取战报时反查直播吧 id 用）
 */
class ShareGameImageAction(
    private val game: NBAGame,
    private val easternDate: LocalDate,
    text: String = "📸 生成分享图"
) : AnAction(text) {
    override fun actionPerformed(e: AnActionEvent) {
        // share=分享总入口（与比分卡片同一事件）；share_notify 单独标记通知入口，便于看这个入口有没有人用
        UsageTracker.track("share")
        UsageTracker.track("share_notify")
        FollowScoreWatcher.showSharePreview(e.project, game, easternDate)
    }
}
