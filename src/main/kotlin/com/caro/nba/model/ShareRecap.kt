package com.caro.nba.model

/**
 * 分享图用的赛后战报内容（取自直播吧战报文章）
 *
 * 战报文章结构稳定（2026-12-09 实测 5 场）：标题 → 导语段 → 全场叙述段 →「球员数据 / 双方数据」→ 两队各一行球员数据
 * （形如 `勇士（12-10）：库里47分2板3助、贝西14分10板1助、…`）。分享图据此排成标题 / 叙述 / 数据三块。
 *
 * @param title 文章标题（去掉开头的表情符号）
 * @param paragraphs 叙述段（数据行之前的段落，按原文顺序）
 * @param teamStats 两队球员数据，按客队在前、主队在后排列（与比赛队名对不上时保持原文顺序）
 * @param source 来源站点
 * @param publishTime 发布时间，如 "2026-12-08 13:05:43"
 */
data class ShareRecap(
    val title: String,
    val paragraphs: List<String>,
    val teamStats: List<TeamStat>,
    val source: String,
    val publishTime: String
) {
    /**
     * 一支球队的球员数据行
     * @param teamLabel 队名加战绩，如 "勇士（12-10）"
     * @param entries 球员数据，如 ["库里47分2板3助", "贝西14分10板1助", ...]
     */
    data class TeamStat(
        val teamLabel: String,
        val entries: List<String>
    ) {
        /** 本队得分最高的球员下标（数据里没有「分」的退回首位）——分享图上高亮为本场之星 */
        val topScorerIndex: Int
            get() = entries.indices.maxByOrNull { pointsOf(entries[it]) } ?: 0

        private fun pointsOf(entry: String): Int =
            POINTS.find(entry)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        private companion object {
            val POINTS = Regex("(\\d+)分")
        }
    }

    companion object {
        private val STATS_HEADING = Regex("^(球员数据|双方数据|数据)\\s*[：:]?\\s*$")
        private val TEAM_STAT_LINE = Regex("^(.+?)\\s*[：:]\\s*(.+)$")
        private val LEADING_SYMBOLS = Regex("^[^\\p{IsHan}A-Za-z0-9]+")

        /**
         * 由战报文章解析；没有文字段落（只有配图）时返回 null
         * @param awayTeamName 比赛客队中文名，用于把数据行排成客队在前
         * @param homeTeamName 比赛主队中文名
         */
        fun from(article: NewsArticle, awayTeamName: String = "", homeTeamName: String = ""): ShareRecap? {
            val texts = article.blocks.filter { !it.isImage }.map { it.text.trim() }.filter { it.isNotEmpty() }
            if (texts.isEmpty()) return null

            // 数据区起点：显式的「球员数据/双方数据」小标题，或第一行能解析成球队数据的段落
            val statsStart = texts.indexOfFirst { STATS_HEADING.matches(it) || parseTeamStat(it) != null }
            val narrative = if (statsStart >= 0) texts.subList(0, statsStart) else texts
            val teamStats = if (statsStart >= 0) texts.drop(statsStart).mapNotNull { parseTeamStat(it) } else emptyList()

            return ShareRecap(
                title = article.title.replace(LEADING_SYMBOLS, "").trim().ifEmpty { "赛后战报" },
                paragraphs = narrative,
                teamStats = orderTeamStats(teamStats, awayTeamName, homeTeamName),
                source = "直播吧",
                publishTime = article.publishTime
            )
        }

        /** 解析一行球队数据："队名（战绩）：球员1、球员2、…"；不像球队数据的行返回 null */
        private fun parseTeamStat(line: String): TeamStat? {
            val match = TEAM_STAT_LINE.find(line) ?: return null
            val label = match.groupValues[1].trim()
            val entries = match.groupValues[2].split('、').map { it.trim() }.filter { it.isNotEmpty() }
            // 数据行特征：队名短、多名球员、至少一人带「分」——避免把带冒号的叙述段误当数据行
            val looksLikeStats = label.length <= 16 && entries.size >= 2 && entries.any { it.contains("分") }
            return if (looksLikeStats) TeamStat(label, entries) else null
        }

        /** 数据行排成客队在前、主队在后（与比分区左右顺序一致）；对不上队名的保持原文顺序 */
        private fun orderTeamStats(stats: List<TeamStat>, away: String, home: String): List<TeamStat> {
            if (stats.size < 2) return stats
            fun rank(stat: TeamStat): Int = when {
                away.isNotBlank() && stat.teamLabel.startsWith(away) -> 0
                home.isNotBlank() && stat.teamLabel.startsWith(home) -> 1
                else -> 2
            }
            return stats.sortedBy { rank(it) }  // 稳定排序
        }
    }
}
