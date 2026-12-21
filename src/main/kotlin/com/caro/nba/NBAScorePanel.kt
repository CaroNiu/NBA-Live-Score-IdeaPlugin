package com.caro.nba

import com.caro.nba.datasource.DataSource
import com.caro.nba.datasource.DataSourceCommon
import com.caro.nba.model.GameTime
import com.caro.nba.model.NBAGame
import com.caro.nba.model.NBAScoreboard
import com.caro.nba.service.NBADataService
import com.caro.nba.service.GameRef
import com.caro.nba.NBASettingsState
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.ui.JBUI
import kotlinx.coroutines.*
import java.awt.*
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.*
import javax.swing.*

/**
 * NBA 比分面板 - 主 UI（包含比分和排名Tab）
 *
 * @param onPlayByPlayClick 用户请求固定观看某场比赛的文字直播（参数：比赛、状态快照、跨源反查引用），
 *                          由 NBAScoreMainPanel 提供并切到「📺 直播」标签页
 */
class NBAScorePanel(
    private val project: Project,
    private val onPlayByPlayClick: ((game: NBAGame, status: String, ref: GameRef?) -> Unit)? = null
) : JPanel(BorderLayout()) {

    private val service = NBADataService()
    private var refreshJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // 当前选择的日期（用户本地时区显示，但API查询时转换为美东时间）
    private var selectedDate = LocalDate.now()

    // 比分列表实际使用的数据源（gameId 的归属源，供详情/文字转播跨源反查）
    private var currentGamesSource: DataSource = DataSource.fromId(NBASettingsState.getInstance().dataSource)

    // 子面板
    private val gamesPanel = JPanel()
    private var standingsPanel: StandingsPanel? = null

    // UI 组件
    private val dateLabel = JLabel()
    private val prevDayButton = JButton("◀")
    private val nextDayButton = JButton("▶")
    private val todayButton = JButton("今天")
    private val datePickerButton = JButton("📅")
    private val refreshButton = JButton("刷新")
    private val autoRefreshCheckBox = JCheckBox("自动刷新", false)
    private val dataSourceCombo = JComboBox(DataSource.values().map { it.displayName }.toTypedArray())
    private val statusLabel = JLabel("准备就绪")

    // Tab 容器
    private val tabbedPane = JTabbedPane()

    // 防止重复初始化
    private var isDataLoaded = false

    /** 首次打开引导卡（仅 followedTeams 为空且未完成引导的新用户显示；完成引导后由 loadGames 重建列表自然移除） */
    private var onboardingCard: JPanel? = null

    /** 转播渠道标注（直播吧首页：队名对 → 渠道串如 "CCTV5 腾讯视频 全美直播"） */
    @Volatile
    private var channelList: List<com.caro.nba.model.NBABroadcast> = emptyList()

    /** 分享图生成中（卡片上的「分享图」入口与右键菜单共用；防连点叠出多个预览弹窗） */
    @Volatile
    private var shareGenerating = false

    /** 休赛日空列表容器：异步取到明日赛程后把预告卡追加进去；期间列表已重建则丢弃本次结果 */
    private var previewHost: JPanel? = null

    /** 预告卡里的关注星标（队名 -> 星标），切换关注后同步刷新同队的多处星标 */
    private val previewStars = mutableListOf<Pair<String, JLabel>>()

    /** 首启引导卡内正在点选球队：期间即使已关注了球队，刷新列表时也保留引导卡，直到用户点「完成」 */
    private var onboardingSelecting = false

    init {
        setupUI()
        // 延迟加载数据，避免插件打开时卡顿
        SwingUtilities.invokeLater {
            loadGames()
            setupAutoRefresh()
        }
    }

    companion object {
        /**
         * 首启引导卡 30 队点选网格的分区顺序（每行一个分区，5 队）。
         * 队名须在 DataSourceCommon.chineseNameToAbbr 里，否则该格留空。
         */
        private val ONBOARDING_DIVISIONS = listOf(
            listOf("凯尔特人", "篮网", "尼克斯", "76人", "猛龙"),
            listOf("公牛", "骑士", "活塞", "步行者", "雄鹿"),
            listOf("老鹰", "黄蜂", "热火", "魔术", "奇才"),
            listOf("掘金", "森林狼", "雷霆", "开拓者", "爵士"),
            listOf("勇士", "快船", "湖人", "太阳", "国王"),
            listOf("独行侠", "火箭", "灰熊", "马刺", "鹈鹕")
        )

        /**
         * 将本地日期转换为美国东部时间的日期（用于API查询）
         */
        fun toEasternDate(localDate: LocalDate): LocalDate {
            val easternZone = ZoneId.of("America/New_York")
            val localZone = ZoneId.systemDefault()

            // 在本地时区的开始时间
            val localDateTime = localDate.atStartOfDay(localZone)
            // 转换为美东时间
            return localDateTime.withZoneSameInstant(easternZone).toLocalDate()
        }
    }
    
    private fun setupUI() {
        // ===================== Tab 1: 比分 =====================
        val scorePanel = JPanel(BorderLayout())
        
        // 顶部工具栏 - 日期选择
        val datePanel = JPanel(FlowLayout(FlowLayout.CENTER, 5, 2))
        prevDayButton.preferredSize = Dimension(40, 25)
        nextDayButton.preferredSize = Dimension(40, 25)
        todayButton.preferredSize = Dimension(50, 25)
        datePickerButton.preferredSize = Dimension(35, 25)
        
        datePanel.add(prevDayButton)
        datePanel.add(todayButton)
        datePanel.add(dateLabel)
        datePanel.add(datePickerButton)
        datePanel.add(nextDayButton)
        
        // 操作栏
        val actionPanel = JPanel(FlowLayout(FlowLayout.LEFT, 10, 2))
        actionPanel.add(refreshButton)
        actionPanel.add(autoRefreshCheckBox)
        actionPanel.add(Box.createHorizontalStrut(10))
        actionPanel.add(JLabel("数据源:").apply { font = font.deriveFont(Font.PLAIN, 11f) })
        actionPanel.add(dataSourceCombo.apply {
            preferredSize = Dimension(110, 24)
            font = font.deriveFont(Font.PLAIN, 11f)
            toolTipText = "选择数据来源，主源失败时会自动降级到备用源"
        })
        actionPanel.add(Box.createHorizontalStrut(10))
        actionPanel.add(statusLabel)
        
        // 顶部容器
        val topPanel = JPanel(BorderLayout())
        topPanel.add(datePanel, BorderLayout.NORTH)
        topPanel.add(actionPanel, BorderLayout.SOUTH)
        
        // 设置按钮事件
        prevDayButton.addActionListener { changeDate(-1) }
        nextDayButton.addActionListener { changeDate(1) }
        todayButton.addActionListener {
            selectedDate = LocalDate.now()
            updateDateLabel()
            loadGames()
        }
        datePickerButton.addActionListener { showDatePicker() }
        refreshButton.addActionListener { loadGames() }
        autoRefreshCheckBox.addActionListener { setupAutoRefresh() }

        // 数据源切换
        dataSourceCombo.addActionListener {
            val selectedIndex = dataSourceCombo.selectedIndex
            if (selectedIndex >= 0 && selectedIndex < DataSource.values().size) {
                val selectedSource = DataSource.values()[selectedIndex]
                NBASettingsState.getInstance().dataSource = selectedSource.id
                loadGames()  // 重新加载数据
            }
        }
        
        // 初始化数据源选中值
        val currentSource = DataSource.fromId(NBASettingsState.getInstance().dataSource)
        dataSourceCombo.selectedIndex = DataSource.values().indexOf(currentSource).coerceAtLeast(0)

        // 更新日期
        updateDateLabel()
        
        // 比赛列表
        gamesPanel.layout = BoxLayout(gamesPanel, BoxLayout.Y_AXIS)
        gamesPanel.border = JBUI.Borders.empty(10)
        
        val scrollPane = JBScrollPane(gamesPanel)
        scrollPane.preferredSize = Dimension(350, 400)
        
        scorePanel.add(topPanel, BorderLayout.NORTH)
        scorePanel.add(scrollPane, BorderLayout.CENTER)
        
        // ===================== Tab 2: 排名 =====================
        standingsPanel = StandingsPanel(project)
        
        // 添加到 Tab 容器
        tabbedPane.addTab("比分", scorePanel)
        tabbedPane.addTab("排名", standingsPanel)
        
        // 设置 Tab 图标样式
        tabbedPane.font = tabbedPane.font.deriveFont(Font.BOLD, 12f)
        
        add(tabbedPane, BorderLayout.CENTER)
        preferredSize = Dimension(370, 480)
    }
    
    /**
     * 更新日期标签显示
     */
    private fun updateDateLabel() {
        val todayLocal = LocalDate.now()
        val formatter = DateTimeFormatter.ofPattern("MM月dd日 EEEE", Locale.CHINA)
        val dateStr = selectedDate.format(formatter)

        dateLabel.text = if (selectedDate == todayLocal) {
            "今天 ($dateStr)"
        } else if (selectedDate == todayLocal.minusDays(1)) {
            "昨天 ($dateStr)"
        } else if (selectedDate == todayLocal.plusDays(1)) {
            "明天 ($dateStr)"
        } else {
            dateStr
        }
    }
    
    /**
     * 切换日期
     */
    private fun changeDate(delta: Int) {
        selectedDate = selectedDate.plusDays(delta.toLong())
        updateDateLabel()
        loadGames()
    }
    
    /**
     * 显示日期选择器（月历点选）
     */
    private fun showDatePicker() {
        val dialog = JDialog(
            SwingUtilities.getWindowAncestor(this),
            "选择日期",
            java.awt.Dialog.ModalityType.APPLICATION_MODAL
        )
        dialog.defaultCloseOperation = JDialog.DISPOSE_ON_CLOSE
        dialog.contentPane = MonthCalendarPanel(selectedDate) { chosen ->
            dialog.dispose()
            selectedDate = chosen
            updateDateLabel()
            loadGames()
        }
        dialog.pack()
        dialog.setLocationRelativeTo(this)
        dialog.isVisible = true
    }

    /**
     * 月历面板：◀ ▶ 翻月，点击日期直接选中并关闭
     */
    private inner class MonthCalendarPanel(
        initial: LocalDate,
        private val onPick: (LocalDate) -> Unit
    ) : JPanel(BorderLayout()) {

        private var currentMonth: YearMonth = YearMonth.from(initial)
        private val selectedDateInPicker: LocalDate = initial
        private val monthLabel = JLabel("", SwingConstants.CENTER).apply {
            font = font.deriveFont(Font.BOLD, 14f)
        }
        private val gridPanel = JPanel(GridLayout(0, 7, 3, 3))

        init {
            border = JBUI.Borders.empty(12)

            // 顶部：◀ 月份 ▶ + 回到今天
            val header = JPanel(BorderLayout(6, 0)).apply {
                add(JButton("◀").apply {
                    preferredSize = Dimension(45, 28)
                    isFocusable = false
                    addActionListener { currentMonth = currentMonth.minusMonths(1); rebuild() }
                }, BorderLayout.WEST)
                add(monthLabel, BorderLayout.CENTER)
                add(JButton("▶").apply {
                    preferredSize = Dimension(45, 28)
                    isFocusable = false
                    addActionListener { currentMonth = currentMonth.plusMonths(1); rebuild() }
                }, BorderLayout.EAST)
            }

            val todayButton = JButton("回到今天").apply {
                isFocusable = false
                addActionListener { onPick(LocalDate.now()) }
            }

            val north = JPanel(BorderLayout(0, 8))
            north.add(header, BorderLayout.NORTH)
            north.add(todayButton, BorderLayout.SOUTH)

            add(north, BorderLayout.NORTH)
            add(gridPanel, BorderLayout.CENTER)
            rebuild()
        }

        private fun rebuild() {
            monthLabel.text = "${currentMonth.year}年${currentMonth.monthValue}月"
            gridPanel.removeAll()

            // 星期标题行（周一开始）
            for (dow in DayOfWeek.entries) {
                gridPanel.add(JLabel(dow.getDisplayName(TextStyle.NARROW, Locale.CHINA)).apply {
                    horizontalAlignment = SwingConstants.CENTER
                    foreground = JBColor.GRAY
                    font = font.deriveFont(Font.PLAIN, 11f)
                })
            }

            // 首列补位（周一开始对齐）
            val leading = currentMonth.atDay(1).dayOfWeek.value - 1
            repeat(leading) { gridPanel.add(JLabel("")) }

            // 每日按钮
            val today = LocalDate.now()
            for (day in 1..currentMonth.lengthOfMonth()) {
                val date = currentMonth.atDay(day)
                gridPanel.add(JButton(day.toString()).apply {
                    isFocusable = false
                    preferredSize = Dimension(44, 32)
                    margin = Insets(2, 2, 2, 2)
                    if (date == today) {
                        font = font.deriveFont(Font.BOLD, 12f)
                        foreground = JBColor(0x0066CC, 0x4A9EFF)
                    }
                    if (date == selectedDateInPicker) {
                        isOpaque = true
                        background = JBColor(0x0066CC, 0x4A9EFF)
                    }
                    addActionListener { onPick(date) }
                })
            }

            // 尾部补齐整行
            val used = leading + currentMonth.lengthOfMonth()
            repeat((7 - used % 7) % 7) { gridPanel.add(JLabel("")) }

            gridPanel.revalidate()
            gridPanel.repaint()
        }
    }
    
    /**
     * 加载比赛数据
     */
    private fun loadGames() {
        statusLabel.text = "加载中..."
        refreshButton.isEnabled = false
        dataSourceCombo.isEnabled = false

        scope.launch {
            // 将用户选择的本地日期转换为美东日期进行API查询
            val queryDate = toEasternDate(selectedDate)
            DataSourceCommon.debugLog("加载比分: 本地日期=$selectedDate -> 美东查询日期=$queryDate")
            // 并行：比赛数据 + 转播渠道标注（直播吧首页，独立请求互不阻塞）
            val gamesDeferred = async { service.getGamesWithSource(queryDate) }
            val channelsDeferred = async(Dispatchers.IO) {
                runCatching {
                    com.caro.nba.datasource.impl.TencentBroadcastDataSource().homepageChannels().getOrDefault(emptyList())
                }.getOrDefault(emptyList())
            }
            val (result, source) = gamesDeferred.await()
            currentGamesSource = source
            channelList = channelsDeferred.await()

            DataSourceCommon.debugLog(
                result.fold(
                    onSuccess = { "比分结果: ${source.displayName} 返回 ${it.games.size} 场" },
                    onFailure = { "比分结果: 失败 - ${it.message}" }
                )
            )

            ApplicationManager.getApplication().invokeLater {
                refreshButton.isEnabled = true
                dataSourceCombo.isEnabled = true
                result.fold(
                    onSuccess = { scoreboard ->
                        updateGamesPanel(scoreboard)
                        statusLabel.text = "✅ ${source.displayName} · 共 ${scoreboard.games.size} 场"
                    },
                    onFailure = { error ->
                        showError(error.message ?: "加载失败")
                        statusLabel.text = "❌ 加载失败"
                    }
                )
            }
        }
    }
    
    /**
     * 更新比赛列表显示
     */
    private fun updateGamesPanel(scoreboard: NBAScoreboard) {
        gamesPanel.removeAll()

        maybeShowOnboarding()

        if (scoreboard.games.isEmpty()) {
            val emptyPanel = JPanel()
            emptyPanel.layout = BoxLayout(emptyPanel, BoxLayout.Y_AXIS)
            val emptyLabel = JLabel("该日期没有比赛安排 🏀")
            emptyLabel.alignmentX = Component.CENTER_ALIGNMENT
            emptyPanel.add(Box.createVerticalStrut(24))
            emptyPanel.add(emptyLabel)
            gamesPanel.add(emptyPanel)
            // 休赛日：下方追加「明日赛程」预告（明日有比赛才出；明日是圣诞大战时用圣诞样式）
            showTomorrowPreview(emptyPanel)
        } else {
            // 圣诞大战当天：列表顶部横幅（比赛卡片本身不变，点击照常进详情 / 直播）
            if (scoreboard.games.any { GameTime.isChristmasGame(it) }) {
                gamesPanel.add(createChristmasBanner())
                gamesPanel.add(Box.createVerticalStrut(8))
            }
            for (game in scoreboard.games) {
                gamesPanel.add(createGameCard(game))
                gamesPanel.add(Box.createVerticalStrut(8))
            }
        }

        gamesPanel.revalidate()
        gamesPanel.repaint()
    }

    /**
     * 休赛日预告：后台取明日（请求日期 +1）的比赛，有则在空列表下方追加预告卡。
     * 结果回来时列表可能已因切日期 / 自动刷新而重建——以容器是否还在列表里、日期是否未变为准，否则丢弃。
     */
    private fun showTomorrowPreview(host: JPanel) {
        val forDate = selectedDate
        val queryDate = toEasternDate(forDate).plusDays(1)
        previewHost = host
        scope.launch {
            val tomorrow = runCatching { service.getGamesWithSource(queryDate).first.getOrNull()?.games }.getOrNull()
            ApplicationManager.getApplication().invokeLater {
                if (previewHost !== host || host.parent !== gamesPanel || selectedDate != forDate) return@invokeLater
                if (tomorrow.isNullOrEmpty()) return@invokeLater
                host.add(Box.createVerticalStrut(4))
                host.add(createTomorrowPreviewCard(tomorrow, queryDate))
                host.revalidate()
                host.repaint()
            }
        }
    }

    /**
     * 明日赛程预告卡：对阵 + 本地开球时刻，队名前的 ☆ 点击即关注。
     * @param easternDate 明日的美东日期；是 12 月 25 日即圣诞大战，标题用圣诞文案
     */
    private fun createTomorrowPreviewCard(games: List<NBAGame>, easternDate: LocalDate): JPanel {
        val christmas = easternDate.monthValue == 12 && easternDate.dayOfMonth == 25
        val accent = JBColor(0xB4231B, 0xFF8A7A)
        val card = JPanel(BorderLayout(0, 6))
        card.border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(if (christmas) JBColor(0xC9A227, 0xE0B84A) else JBColor.border(), 1),
            JBUI.Borders.empty(10, 12)
        )
        card.background = UIManager.getColor("Panel.background") ?: JBColor.PanelBackground
        card.maximumSize = Dimension(Int.MAX_VALUE, 76 + games.size * 24)
        card.alignmentX = Component.CENTER_ALIGNMENT

        card.add(JLabel(if (christmas) "🎄 圣诞大战 · 明日开打" else "📅 明日赛程").apply {
            font = font.deriveFont(Font.BOLD, 13f)
            foreground = if (christmas) accent else JBColor.foreground()
        }, BorderLayout.NORTH)

        previewStars.clear()
        val rows = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        games.sortedBy { GameTime.start(it)?.toInstant() ?: java.time.Instant.MAX }.forEach { game ->
            val awayName = DataSourceCommon.normalizeChineseTeamName(game.awayTeam.name)
            val homeName = DataSourceCommon.normalizeChineseTeamName(game.homeTeam.name)
            rows.add(JPanel(FlowLayout(FlowLayout.LEFT, 6, 1)).apply {
                isOpaque = false
                add(JLabel(GameTime.localKickoff(game) ?: "--:--").apply {
                    font = font.deriveFont(Font.BOLD, 12f)
                    foreground = if (christmas) accent else JBColor.GRAY
                    preferredSize = Dimension(46, preferredSize.height)
                })
                add(followStar(awayName))
                add(JLabel(awayName).apply { font = font.deriveFont(Font.BOLD, 12f) })
                add(JLabel("@").apply { foreground = JBColor.GRAY })
                add(followStar(homeName))
                add(JLabel(homeName).apply { font = font.deriveFont(Font.BOLD, 12f) })
            })
        }
        card.add(rows, BorderLayout.CENTER)
        card.add(JLabel("点 ☆ 关注球队：状态栏比分、开赛与完赛自动提醒").apply {
            font = font.deriveFont(10f)
            foreground = JBColor.GRAY
        }, BorderLayout.SOUTH)
        return card
    }

    /** 关注星标：☆ 未关注 / ★ 已关注，点击即切换并即时生效（同一张卡里同队的星标同步刷新） */
    private fun followStar(teamName: String): JLabel {
        val star = JLabel().apply {
            font = font.deriveFont(Font.PLAIN, 14f)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
        renderFollowStar(star, teamName)
        star.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent?) {
                e?.consume()
                val followed = NBASettingsState.getInstance().followedTeams.toMutableList()
                if (!followed.remove(teamName)) followed.add(teamName)
                NBASettingsState.getInstance().followedTeams = followed
                com.caro.nba.service.FollowScoreWatcher.onSettingsChanged()
                previewStars.filter { it.first == teamName }.forEach { renderFollowStar(it.second, teamName) }
            }
        })
        previewStars += teamName to star
        return star
    }

    private fun renderFollowStar(star: JLabel, teamName: String) {
        val followed = teamName in NBASettingsState.getInstance().followedTeams
        star.text = if (followed) "★" else "☆"
        star.foreground = if (followed) JBColor(0xE0A100, 0xFFC94D) else JBColor.GRAY
        star.toolTipText = if (followed) "取消关注 $teamName" else "关注 $teamName"
    }

    /** 圣诞大战当天的列表顶部横幅（深绿底金字，明暗主题同一套颜色） */
    private fun createChristmasBanner(): JPanel = JPanel(FlowLayout(FlowLayout.CENTER, 8, 6)).apply {
        background = JBColor(0x0B3D2E, 0x0B3D2E)
        maximumSize = Dimension(Int.MAX_VALUE, 40)
        alignmentX = Component.CENTER_ALIGNMENT
        add(JLabel("🎄 圣诞大战 · 点比赛卡片看详情、文字直播与弹幕").apply {
            font = font.deriveFont(Font.BOLD, 12f)
            foreground = JBColor(0xFFD166, 0xFFD166)
        })
    }

    /**
     * 首次打开引导：未完成引导且未关注球队时，在比赛列表顶部显示欢迎卡（价值介绍 + 30 队点选网格）。
     * 老用户（已关注球队）升级后零打扰。点选球队即时生效，卡片保留到用户点「完成 / 稍后再说」。
     */
    private fun maybeShowOnboarding() {
        val settings = NBASettingsState.getInstance()
        // 卡内正在点选时不受「已关注」影响，避免点选到一半被自动刷新冲掉
        if (settings.onboardingDone || (settings.followedTeams.isNotEmpty() && !onboardingSelecting)) {
            onboardingCard = null
            onboardingSelecting = false
            return
        }
        // 已建过的卡在列表重建（自动刷新 / 切日期回来）时原样放回，保留点选状态
        val card = onboardingCard ?: createOnboardingCard().also { onboardingCard = it }
        gamesPanel.add(card)
        gamesPanel.add(Box.createVerticalStrut(8))
    }

    /**
     * 构建欢迎引导卡：价值介绍 + 30 队点选网格（每行一个分区，5 队）+ [稍后再说] / [完成]
     */
    private fun createOnboardingCard(): JPanel {
        val settings = NBASettingsState.getInstance()
        val card = JPanel(BorderLayout(0, 8))
        card.border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(JBColor(0x0066CC, 0x4A9EFF), 1),
            JBUI.Borders.empty(10)
        )
        card.background = UIManager.getColor("Panel.background") ?: JBColor.PanelBackground
        card.maximumSize = Dimension(Int.MAX_VALUE, 300)
        card.alignmentX = Component.CENTER_ALIGNMENT

        val text = JLabel(
            """
            <html><body style='width:260px'>
            <b>👋 欢迎使用 NBA Live Score！</b><br>
            点选你的主队（可多选），即刻获得：状态栏常驻比分、
            开赛 / 关键分 / 完赛提醒、每日赛程与战报推送
            </body></html>
            """.trimIndent()
        )
        text.font = text.font.deriveFont(12f)
        card.add(text, BorderLayout.NORTH)

        // 分区顺序固定；队名以公共映射为准，映射里没有的用空位占位以保持每行 5 格对齐。
        // 间距与边距压到最小，保证 300px 宽的工具窗口里 4 字队名（凯尔特人）也放得下
        val knownTeams = DataSourceCommon.chineseNameToAbbr.keys
        val grid = JPanel(java.awt.GridLayout(0, 5, 3, 3)).apply { isOpaque = false }
        for (division in ONBOARDING_DIVISIONS) {
            val names = division.filter { it in knownTeams }
            for (name in names) {
                grid.add(JToggleButton(name).apply {
                    font = font.deriveFont(Font.PLAIN, 11f)
                    margin = JBUI.insets(1, 1, 1, 1)
                    isFocusable = false
                    isSelected = name in settings.followedTeams
                    toolTipText = if (isSelected) "取消关注 $name" else "关注 $name"
                    addActionListener { onOnboardingTeamToggled(this, name) }
                })
            }
            repeat(5 - names.size) { grid.add(JLabel()) }
        }
        card.add(grid, BorderLayout.CENTER)

        val btnRow = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { isOpaque = false }
        btnRow.add(JButton("稍后再说").apply {
            addActionListener { completeOnboarding() }
        })
        btnRow.add(JButton("✓ 完成").apply {
            addActionListener { completeOnboarding() }
        })
        card.add(btnRow, BorderLayout.SOUTH)
        return card
    }

    /** 引导卡里点选球队：即时写入关注列表并生效；引导卡保留到用户点「完成 / 稍后再说」 */
    private fun onOnboardingTeamToggled(button: JToggleButton, teamName: String) {
        onboardingSelecting = true
        val settings = NBASettingsState.getInstance()
        val followed = settings.followedTeams.toMutableList()
        if (button.isSelected) {
            if (teamName !in followed) followed.add(teamName)
        } else {
            followed.remove(teamName)
        }
        settings.followedTeams = followed
        com.caro.nba.service.FollowScoreWatcher.onSettingsChanged()
        button.toolTipText = if (button.isSelected) "取消关注 $teamName" else "关注 $teamName"
    }

    /** 完成引导：置标记并清引用；引导卡的移除由随后的 loadGames 重建列表完成 */
    private fun completeOnboarding() {
        NBASettingsState.getInstance().onboardingDone = true
        onboardingSelecting = false
        onboardingCard = null
        loadGames()
    }

    /**
     * 创建比赛卡片
     */
    private fun createGameCard(game: NBAGame): JPanel {
        val card = JPanel()
        card.layout = BorderLayout(5, 5)
        card.border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(JBColor.border(), 1),
            JBUI.Borders.empty(8)
        )
        card.background = UIManager.getColor("Panel.background") ?: JBColor.PanelBackground
        card.maximumSize = Dimension(Int.MAX_VALUE, 100)
        card.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        
        // 左键点击打开详情页面；右键弹出菜单（生成分享图，与卡片上「📸 分享图」入口等价）
        card.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent?) {
                if (e != null && javax.swing.SwingUtilities.isRightMouseButton(e)) {
                    showShareMenu(card, game)
                } else {
                    showGameDetail(game)
                }
            }
        })
        
        // 左侧：比赛状态
        val statusPanel = JPanel()
        statusPanel.layout = BoxLayout(statusPanel, BoxLayout.Y_AXIS)
        statusPanel.isOpaque = false
        
        val statusLabel = JLabel(game.getStatusDisplay()).apply {
            font = font.deriveFont(Font.BOLD, 13f)
            alignmentX = Component.CENTER_ALIGNMENT
            foreground = when (game.status) {
                "in_progress" -> JBColor(0x0066CC, 0x4A9EFF)
                "finished" -> JBColor.GRAY
                else -> JBColor(0x333333, 0xCCCCCC)
            }
        }
        
        val timeLabel = JLabel(game.getClockDisplay()).apply {
            font = font.deriveFont(11f)
            foreground = JBColor.GRAY
            alignmentX = Component.CENTER_ALIGNMENT
        }
        
        statusPanel.add(statusLabel)
        statusPanel.add(Box.createVerticalStrut(2))
        statusPanel.add(timeLabel)
        
        // 右侧：队伍和比分
        val scorePanel = JPanel(GridBagLayout())
        scorePanel.isOpaque = false
        val gbc = GridBagConstraints()
        gbc.fill = GridBagConstraints.HORIZONTAL
        gbc.insets = Insets(2, 5, 2, 5)
        
        // 客队名称（可点击查看球队赛程）
        gbc.gridx = 0; gbc.gridy = 0
        gbc.weightx = 1.0
        scorePanel.add(JLabel(game.awayTeam.name).apply {
            font = font.deriveFont(Font.BOLD, 12f)
            setupTeamNameClick(this, game.awayTeam.abbreviation, game.awayTeam.id, game.awayTeam.name)
        }, gbc)
        
        // VS
        gbc.gridx = 1
        gbc.weightx = 0.0
        scorePanel.add(JLabel("vs").apply {
            foreground = JBColor.GRAY
            font = font.deriveFont(10f)
        }, gbc)
        
        // 主队名称（可点击查看球队赛程）
        gbc.gridx = 2
        gbc.weightx = 1.0
        scorePanel.add(JLabel(game.homeTeam.name).apply {
            font = font.deriveFont(Font.BOLD, 12f)
            setupTeamNameClick(this, game.homeTeam.abbreviation, game.homeTeam.id, game.homeTeam.name)
        }, gbc)
        
        // 客队比分
        gbc.gridx = 0; gbc.gridy = 1
        val awayScoreLabel = JLabel(if (game.status == "scheduled") "-" else game.awayScore.toString()).apply {
            font = font.deriveFont(Font.BOLD, 22f)
            horizontalAlignment = SwingConstants.CENTER
            foreground = if (game.awayScore > game.homeScore && game.status != "scheduled") {
                JBColor(0x0066CC, 0x4A9EFF)
            } else {
                JBColor.BLACK
            }
        }
        scorePanel.add(awayScoreLabel, gbc)
        
        // 中间空白
        gbc.gridx = 1
        scorePanel.add(Box.createHorizontalStrut(20), gbc)
        
        // 主队比分
        gbc.gridx = 2
        val homeScoreLabel = JLabel(if (game.status == "scheduled") "-" else game.homeScore.toString()).apply {
            font = font.deriveFont(Font.BOLD, 22f)
            horizontalAlignment = SwingConstants.CENTER
            foreground = if (game.homeScore > game.awayScore && game.status != "scheduled") {
                JBColor(0x0066CC, 0x4A9EFF)
            } else {
                JBColor.BLACK
            }
        }
        scorePanel.add(homeScoreLabel, gbc)
        
        // 底部操作条：左「📺 直播」（固定到直播标签页实时观看），右「点击查看详情」
        val detailHint = JLabel("点击查看详情 ›").apply {
            font = font.deriveFont(10f)
            foreground = JBColor.GRAY
            horizontalAlignment = SwingConstants.RIGHT
        }

        val liveLink = JLabel("📺 直播").apply {
            font = font.deriveFont(Font.BOLD, 10f)
            foreground = JBColor(0x0066CC, 0x4A9EFF)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent?) {
                    // 消费事件，避免冒泡触发卡片整体的「查看详情」
                    e?.consume()
                    onPlayByPlayClick?.invoke(game, game.status, buildGameRef(game))
                }
            })
        }

        // 「📸 分享图」：与「📺 直播」同排的可见入口（此前只有卡片右键菜单，不易发现）；终场比赛的分享图带战报
        val shareLink = JLabel(if (game.status == "finished") "📸 战报分享图" else "📸 分享图").apply {
            font = font.deriveFont(Font.BOLD, 10f)
            foreground = JBColor(0x0066CC, 0x4A9EFF)
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            toolTipText = if (game.status == "finished") {
                "生成带战报的分享图，自动复制到剪贴板"
            } else {
                "生成比分分享图，自动复制到剪贴板"
            }
            addMouseListener(object : java.awt.event.MouseAdapter() {
                override fun mouseClicked(e: java.awt.event.MouseEvent?) {
                    // 消费事件，避免冒泡触发卡片整体的「查看详情」
                    e?.consume()
                    UsageTracker.track("share")
                    showSharePreview(game)
                }
            })
        }

        val southPanel = JPanel(BorderLayout()).apply {
            isOpaque = false
            // 左侧操作组：直播 + 分享图
            add(JPanel(BorderLayout(10, 0)).apply {
                isOpaque = false
                add(liveLink, BorderLayout.WEST)
                add(shareLink, BorderLayout.CENTER)
            }, BorderLayout.WEST)
            add(detailHint, BorderLayout.EAST)
            // 中间：转播渠道标注（直播吧首页 "CCTV5 腾讯视频 全美直播"），无则不占位
            val channelText = channelList.firstOrNull { it.matches(game.awayTeam.name, game.homeTeam.name) }?.channelText
            if (!channelText.isNullOrBlank()) {
                add(JLabel("📡 $channelText").apply {
                    font = font.deriveFont(10f)
                    foreground = JBColor.GRAY
                    horizontalAlignment = SwingConstants.CENTER
                    // 工具窗口较窄时这里会被挤成省略号（底栏左侧多了分享入口后更容易出现），悬停可看全文
                    toolTipText = "📡 $channelText"
                }, BorderLayout.CENTER)
            }
        }

        card.add(statusPanel, BorderLayout.WEST)
        card.add(scorePanel, BorderLayout.CENTER)
        card.add(southPanel, BorderLayout.SOUTH)
        
        return card
    }
    
    /** 比赛卡片右键菜单：生成分享图 */
    private fun showShareMenu(card: JPanel, game: NBAGame) {
        val menu = javax.swing.JPopupMenu()
        menu.add(javax.swing.JMenuItem("📸 生成分享图").apply {
            addActionListener {
                UsageTracker.track("share")
                showSharePreview(game)
            }
        })
        menu.show(card, 20, 20)
    }

    /** 队名 label 可点击 → 球队信息弹窗（consume 阻止冒泡到卡片的「查看详情」） */
    private fun setupTeamNameClick(label: JLabel, abbr: String, teamId: String, teamCnName: String) {
        if (abbr.isBlank()) return
        label.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        label.toolTipText = "点击查看该队近况、赛程、阵容与伤病"
        label.addMouseListener(object : java.awt.event.MouseAdapter() {
            override fun mouseClicked(e: java.awt.event.MouseEvent?) {
                e?.consume()
                showTeamSchedule(abbr, teamId, teamCnName)
            }
        })
    }

    /** 球队信息弹窗（ESPN 赛程 + 直播吧阵容/伤病，后台协程拉取后 EDT 展示） */
    private fun showTeamSchedule(abbr: String, teamId: String, teamCnName: String) {
        UsageTracker.track("teamschedule")
        scope.launch {
            val service = com.caro.nba.service.LeagueLeadersService()
            val result = service.teamSchedule(abbr)
            // 阵容/伤病走直播吧 teamId 体系：比分条目 id 缺失时按中文队名反查静态映射兜底
            val resolvedId = teamId.ifBlank {
                com.caro.nba.datasource.impl.Zhibo8LeaderDataSource.TEAM_ID_BY_CN_NAME[teamCnName] ?: ""
            }
            val info = resolvedId.takeIf { it.isNotBlank() }?.let { service.teamInfo(it).getOrNull() }
            ApplicationManager.getApplication().invokeLater {
                result.fold(
                    onSuccess = { TeamScheduleDialog(project, it, info).show() },
                    onFailure = { showError("赛程加载失败：ESPN 暂不可达，请稍后重试") }
                )
            }
        }
    }

    /**
     * 生成分享图并在预览对话框展示（同时复制到剪贴板）。
     * 线程模型与面板一致：logo 网络加载在协程（Default），生成结果经 invokeLater 回 EDT 弹窗。
     */
    private fun showSharePreview(game: NBAGame) {
        if (shareGenerating) return  // 连点/双击不叠出多个预览弹窗
        shareGenerating = true
        scope.launch {
            val dateLabel = selectedDate.format(java.time.format.DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA))
            val settings = NBASettingsState.getInstance()
            // 终场后带上赛后战报（直播吧战报文章）；未发布 / 未开赛为 null → 基础比分卡
            val recap = com.caro.nba.service.ShareRecapService.load(game, toEasternDate(selectedDate))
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
                    showError("分享图生成失败（队徽网络加载异常），请稍后重试")
                    return@invokeLater
                }
                ShareImageGenerator.copyToClipboard(image)
                ShareImageDialog(project, image, ShareImageDialog.noteFor(game, recap)).show()
            }
        }
    }

    /**
     * 构建跨源反查引用：各数据源 gameId 不通用，
     * 附上「归属源+美东日期+队名缩写」供详情/文字转播跨源定位同一场比赛
     */
    private fun buildGameRef(game: NBAGame): GameRef? {
        return if (game.homeTeam.abbreviation.isNotBlank() && game.awayTeam.abbreviation.isNotBlank()) {
            GameRef(
                toEasternDate(selectedDate),
                game.homeTeam.abbreviation,
                game.awayTeam.abbreviation,
                currentGamesSource
            )
        } else {
            null
        }
    }

    /**
     * 显示比赛详情
     */
    private fun showGameDetail(game: NBAGame) {
        val dialog = GameDetailDialog(
            project,
            game.gameId,
            game.homeTeam.name,
            game.awayTeam.name,
            game.homeTeam.id,
            game.awayTeam.id,
            buildGameRef(game),
            game.status,
            onOpenPlayByPlay = { status ->
                // 详情内点「文字转播」：关闭详情，固定到直播标签页实时观看
                onPlayByPlayClick?.invoke(game, status, buildGameRef(game))
            }
        )
        dialog.show()
    }
    
    /**
     * 显示错误信息
     */
    private fun showError(message: String) {
        gamesPanel.removeAll()
        val errorLabel = JLabel("❌ $message")
        errorLabel.foreground = JBColor.RED
        errorLabel.alignmentX = Component.CENTER_ALIGNMENT
        gamesPanel.add(errorLabel)
        gamesPanel.revalidate()
        gamesPanel.repaint()
    }
    
    /**
     * 设置自动刷新
     */
    private fun setupAutoRefresh() {
        refreshJob?.cancel()
        
        if (autoRefreshCheckBox.isSelected) {
            refreshJob = scope.launch {
                while (isActive) {
                    delay(60_000) // 60秒刷新一次
                    loadGames()
                }
            }
        }
    }
    
    fun dispose() {
        refreshJob?.cancel()
        scope.cancel()
        standingsPanel?.dispose()
    }
}
