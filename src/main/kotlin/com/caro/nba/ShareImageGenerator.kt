package com.caro.nba

import com.caro.nba.model.GameTime
import com.caro.nba.model.NBAGame
import com.caro.nba.model.ShareRecap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import okhttp3.OkHttpClient
import okhttp3.Request
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.Graphics2D
import java.awt.Image
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.ClipboardOwner
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.geom.Ellipse2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * 比分分享图生成器（纯客户端 Swing 2D）
 *
 * 两种卡片：
 * - 基础比分卡（1000×520）：未开赛 / 进行中 / 终场但战报未发布。
 *   顶部日期与品牌条 → 左右两队（圆形 logo，网络加载失败降级为缩写徽章）→ 中央大号比分与状态徽章 → 底部水印与二维码。
 * - 战报卡（1000×高度随内容）：终场且取到战报（[ShareRecap]）时，在比分区下方加一块战报面板——
 *   标题 → 叙述段 → 两队球员数据（每队得分最高者高亮）→ 来源标注。
 *
 * 线程约定：generate 含 logo 网络请求，必须在后台线程调用；结果图经 EDT 展示/复制。
 */
object ShareImageGenerator {

    private const val W = 1000

    /** 基础比分卡高度 */
    private const val BASIC_H = 520

    // ---- 战报卡布局 ----
    private const val PANEL_X = 48
    private const val PANEL_TOP = 420
    private const val PANEL_PAD = 28
    private const val FOOTER_H = 130
    private const val TAG_H = 34

    /** 叙述段合计最多行数（超出以省略号收尾，全文在插件「战报」里看） */
    private const val NARRATIVE_MAX_LINES = 12

    /** 默认底部水印（传播锚点：仓库名），可被设置里的自定义文案替代 */
    private const val DEFAULT_WATERMARK = "NBA Live Score · IDEA 插件   |   github.com/CaroNiu/NBA-Live-Score-IdeaPlugin"

    /** 二维码内容：Marketplace 安装页（扫码直达） */
    private const val QR_CONTENT = "https://plugins.jetbrains.com/plugin/30496"

    /**
     * 分享图主题（色板）
     * @param id 存储标识（settings.shareImageTheme）
     */
    data class ShareTheme(
        val id: String,
        val displayName: String,
        val gradTop: Color,
        val gradBottom: Color
    )

    /** 内置三套主题 */
    val THEMES = listOf(
        ShareTheme("night", "暗夜（默认）", Color(0x0F, 0x20, 0x27), Color(0x2C, 0x53, 0x64)),
        ShareTheme("sunset", "落日", Color(0x35, 0x5C, 0x7D), Color(0xC0, 0x6C, 0x84)),
        ShareTheme("christmas", "圣诞", Color(0x0B, 0x3D, 0x2E), Color(0x7B, 0x11, 0x13))
    )

    /** 按 id 取主题，未知值回退暗夜 */
    fun themeById(id: String): ShareTheme = THEMES.firstOrNull { it.id == id } ?: THEMES.first()

    /**
     * 生成分享图时实际使用的主题：本场是圣诞大战且用户仍用默认主题（night）时自动换成圣诞主题；
     * 用户自选过其他主题则尊重其选择。
     * @param settingsThemeId 设置里保存的主题 id（settings.shareImageTheme）
     */
    fun themeFor(settingsThemeId: String, game: NBAGame): ShareTheme {
        val chosen = themeById(settingsThemeId)
        val christmas = THEMES.first { it.id == "christmas" }
        return if (chosen.id == "night" && GameTime.isChristmasGame(game)) christmas else chosen
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 中文大字用微软雅黑，数字比分用 Arial 加粗；未安装该字体的系统由 JVM 自动回退 */
    private val fontZh = Font("Microsoft YaHei", Font.BOLD, 34)
    private val fontZhSmall = Font("Microsoft YaHei", Font.PLAIN, 22)
    private val fontBrand = Font("Arial", Font.BOLD, 20)
    private val fontScore = Font("Arial", Font.BOLD, 96)
    private val fontBadge = Font("Microsoft YaHei", Font.BOLD, 24)
    private val fontWatermark = Font("Microsoft YaHei", Font.PLAIN, 16)

    // 战报面板字号与行高：按手机上全屏查看的可读性取（正文 24px @1000 宽）
    private const val TITLE_LINE_H = 49
    private const val BODY_LINE_H = 37
    private const val STAT_LABEL_LINE_H = 40
    private const val STAT_LINE_H = 34
    private const val PARAGRAPH_GAP = 10
    private const val TEAM_GAP = 14

    private val fontRecapTitle = Font("Microsoft YaHei", Font.BOLD, 34)
    private val fontRecapBody = Font("Microsoft YaHei", Font.PLAIN, 24)
    private val fontStatLabel = Font("Microsoft YaHei", Font.BOLD, 26)
    private val fontStatStar = Font("Microsoft YaHei", Font.BOLD, 23)
    private val fontStat = Font("Microsoft YaHei", Font.PLAIN, 22)
    private val fontTag = Font("Microsoft YaHei", Font.BOLD, 18)
    private val fontMeta = Font("Microsoft YaHei", Font.PLAIN, 16)

    private val STAR_COLOR = Color(0xFF, 0xD1, 0x66)
    private val BODY_COLOR = Color(255, 255, 255, 236)
    private val STAT_COLOR = Color(255, 255, 255, 218)

    /**
     * 生成分享图（后台线程调用：含 logo 网络加载）
     * @param theme 配色主题（settings.shareImageTheme）
     * @param watermark 自定义水印文案，空则用默认仓库水印
     * @param recap 赛后战报内容（[ShareRecapService.load] 取数）；非空生成带战报的加长卡片，空生成基础比分卡
     */
    fun generate(
        game: NBAGame,
        dateLabel: String,
        theme: ShareTheme = THEMES.first(),
        watermark: String = "",
        recap: ShareRecap? = null
    ): BufferedImage =
        if (recap != null) generateWithRecap(game, dateLabel, theme, watermark, recap)
        else generateBasic(game, dateLabel, theme, watermark)

    /** 基础比分卡（1000×520） */
    private fun generateBasic(game: NBAGame, dateLabel: String, theme: ShareTheme, watermark: String): BufferedImage {
        val img = BufferedImage(W, BASIC_H, BufferedImage.TYPE_INT_ARGB)
        val g = newGraphics(img)
        drawBackground(g, BASIC_H, theme)
        drawHeader(g, dateLabel)
        drawFestiveBadge(g, game)
        drawScore(g, game)
        drawFooter(g, watermark, BASIC_H)
        g.dispose()
        return img
    }

    /** 战报卡：比分区 + 战报面板，高度随战报内容（先排版量高，再落图） */
    private fun generateWithRecap(
        game: NBAGame,
        dateLabel: String,
        theme: ShareTheme,
        watermark: String,
        recap: ShareRecap
    ): BufferedImage {
        val measure = newGraphics(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB))
        val layout = layoutRecap(measure, recap)
        measure.dispose()

        val height = layout.bottom + FOOTER_H
        val img = BufferedImage(W, height, BufferedImage.TYPE_INT_ARGB)
        val g = newGraphics(img)
        drawBackground(g, height, theme)
        drawHeader(g, dateLabel)
        drawFestiveBadge(g, game)
        drawScore(g, game)
        drawRecap(g, layout)
        drawFooter(g, watermark, height)
        g.dispose()
        return img
    }

    private fun newGraphics(img: BufferedImage): Graphics2D =
        img.createGraphics().apply {
            setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        }

    /** 主题渐变背景 */
    private fun drawBackground(g: Graphics2D, height: Int, theme: ShareTheme) {
        g.paint = GradientPaint(0f, 0f, theme.gradTop, W.toFloat(), height.toFloat(), theme.gradBottom)
        g.fillRect(0, 0, W, height)
        g.paint = Color.BLACK
    }

    /** 顶部：日期（左）与品牌（右） */
    private fun drawHeader(g: Graphics2D, dateLabel: String) {
        g.font = fontZhSmall
        g.color = Color(255, 255, 255, 190)
        g.drawString(dateLabel, 48, 70)
        g.font = fontBrand
        g.color = Color(255, 255, 255, 120)
        val brand = "NBA LIVE SCORE"
        g.drawString(brand, W - 48 - g.fontMetrics.stringWidth(brand), 70)
    }

    /**
     * 节日角标（比赛名下方、队徽上方）：圣诞大战画金色描边胶囊「圣诞大战 CHRISTMAS DAY」。
     * 只用文字不用表情符号——Java2D 对表情符号的字体回退不可靠，可能渲染成方框。
     */
    private fun drawFestiveBadge(g: Graphics2D, game: NBAGame) {
        if (!GameTime.isChristmasGame(game)) return
        val font = Font("Microsoft YaHei", Font.BOLD, 18)
        val fm = g.getFontMetrics(font)
        val text = "圣诞大战  CHRISTMAS DAY"
        val w = fm.stringWidth(text) + 44
        val h = 38
        val x = (W - w) / 2
        val y = 94
        g.color = Color(255, 255, 255, 28)
        g.fill(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), 19f, 19f))
        g.color = Color(0xFF, 0xD1, 0x66)
        g.stroke = BasicStroke(1.2f)
        g.draw(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), 19f, 19f))
        g.font = font
        g.drawString(text, x + (w - fm.stringWidth(text)) / 2, y + (h - fm.ascent - fm.descent) / 2 + fm.ascent)
    }

    /** 比分区：左右两队（圆形 logo）+ 中央比分 + 状态徽章；底边约在 y=392 */
    private fun drawScore(g: Graphics2D, game: NBAGame) {
        val cy = 260
        val r = 72
        drawTeam(g, loadLogo(game.awayTeam.logo, r * 2), game.awayTeam.name, 170, cy, r)
        drawTeam(g, loadLogo(game.homeTeam.logo, r * 2), game.homeTeam.name, W - 170, cy, r)

        // 中央比分：未开赛显示 VS
        val scoreText = if (game.status == "scheduled") "VS" else "${game.awayScore} - ${game.homeScore}"
        g.font = fontScore
        g.color = Color.WHITE
        val scoreW = g.fontMetrics.stringWidth(scoreText)
        g.drawString(scoreText, (W - scoreW) / 2, cy + 34)

        // 状态徽章（圆角半透明）
        val badge = when (game.status) {
            "scheduled" -> "未开始 · ${game.getClockDisplay()}"
            "in_progress" -> "${game.getStatusDisplay()} ${game.clock}".trim()
            else -> "终场"
        }
        g.font = fontBadge
        val bw = g.fontMetrics.stringWidth(badge) + 48
        val bh = 52
        g.color = Color(255, 255, 255, 36)
        g.fill(RoundRectangle2D.Float((W - bw) / 2f, (cy + 78).toFloat(), bw.toFloat(), bh.toFloat(), 26f, 26f))
        g.color = Color(255, 255, 255, 230)
        g.drawString(badge, (W - g.fontMetrics.stringWidth(badge)) / 2, cy + 78 + 36)
    }

    /** 底部：水印（自定义文案优先，trim 后为空回退默认；右侧留 QR 位）+ 右下角二维码 */
    private fun drawFooter(g: Graphics2D, watermark: String, height: Int) {
        val wm = watermark.trim().ifEmpty { DEFAULT_WATERMARK }
        g.font = fontWatermark
        g.color = Color(255, 255, 255, 110)
        g.drawString(wm, 48, height - 28)

        drawQrCode(g, QR_CONTENT, W - 118, height - 118, 100)
    }

    // ---------------- 战报卡：排版 ----------------

    /** 排版片段：不可再分的文本单元（汉字单字 / 英数词 / 一名球员的数据）+ 样式 */
    private class Run(val text: String, val font: Font, val color: Color)

    /** 片段在行内的落位（x 为相对行首的偏移） */
    private class Piece(val x: Int, val text: String, val font: Font, val color: Color)

    /** 流式排版的一行 */
    private class FlowLine(val pieces: List<Piece>, val height: Int)

    /** 落到卡片上的一个文本行（top 为行框顶边） */
    private class PlacedLine(val top: Int, val pieces: List<Piece>, val height: Int)

    /** 战报面板的排版结果（全部为卡片绝对坐标） */
    private class RecapLayout(
        val tagTop: Int,
        val meta: String,
        val lines: List<PlacedLine>,
        val dividerY: Int,   // 叙述与数据区之间的分隔线；无数据行时为 -1
        val bottom: Int      // 面板底边
    )

    /** 行首禁则：不能出现在行首的收尾标点 */
    private const val NO_LINE_START = "，。、；：！？）》」』”’%…"

    /** 行尾禁则：不能留在行尾的开头标点 */
    private const val NO_LINE_END = "（《「『“‘"

    /** 标题折行时优先跟在后面的句末标点 */
    private const val SENTENCE_END = "！？。"

    /** 英数词整体保留（比分、日期、百分比不被拆开），其余逐字 */
    private val WORD_TOKEN = Regex("[A-Za-z0-9]+(?:[.%+\\-/'][A-Za-z0-9]+)*")

    private fun tokenize(text: String): List<String> {
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val word = WORD_TOKEN.find(text, i)
            if (word != null && word.range.first == i) {
                tokens += word.value
                i = word.range.last + 1
            } else {
                val cp = text.codePointAt(i)
                val len = Character.charCount(cp)
                tokens += text.substring(i, i + len)
                i += len
            }
        }
        return tokens
    }

    private fun width(g: Graphics2D, font: Font, text: String): Int = g.getFontMetrics(font).stringWidth(text)

    /**
     * 片段流式排版：片段不可拆，贪心填充逐行排布，并处理行首/行尾禁则
     * @param maxLines 最多行数，超出部分丢弃并以「…」收尾
     * @param lineHeight 行高
     * @param minLastLineWidth 大于 0 时启用末行孤字处理（见 [avoidOrphan]），阈值即末行的最小宽度
     */
    private fun flow(
        g: Graphics2D, runs: List<Run>, maxWidth: Int, maxLines: Int, lineHeight: Int,
        minLastLineWidth: Int = 0
    ): List<FlowLine> {
        if (maxLines <= 0 || runs.isEmpty()) return emptyList()
        val rawLines = mutableListOf<MutableList<Piece>>()
        var current = mutableListOf<Piece>()
        var x = 0
        for (run in runs) {
            val w = width(g, run.font, run.text)
            if (x > 0 && x + w > maxWidth) {
                // 下一行以收尾标点开头：上一行末尾片段随之下行
                val carry = mutableListOf<Piece>()
                if (current.isNotEmpty() && run.text.isNotEmpty() && NO_LINE_START.indexOf(run.text.first()) >= 0) {
                    carry += current.removeAt(current.lastIndex)
                }
                // 上一行以开头标点结尾：一并移到下一行
                while (current.isNotEmpty() && isNoLineEnd(current.last().text)) {
                    carry.add(0, current.removeAt(current.lastIndex))
                }
                rawLines += current
                current = mutableListOf()
                x = 0
                carry.forEach {
                    current += Piece(x, it.text, it.font, it.color)
                    x += width(g, it.font, it.text)
                }
            }
            current += Piece(x, run.text, run.font, run.color)
            x += w
        }
        if (current.isNotEmpty()) rawLines += current

        if (rawLines.size > maxLines) {
            val kept = rawLines.take(maxLines).toMutableList()
            val last = kept.last()
            val tail = last.lastOrNull() ?: Piece(0, "", runs.first().font, runs.first().color)
            val ellipsisW = width(g, tail.font, "…")
            while (last.isNotEmpty() &&
                last.last().x + width(g, last.last().font, last.last().text) + ellipsisW > maxWidth
            ) {
                last.removeAt(last.lastIndex)
            }
            val endX = last.lastOrNull()?.let { it.x + width(g, it.font, it.text) } ?: 0
            last += Piece(endX, "…", tail.font, tail.color)
            rawLines.clear()
            rawLines += kept
        } else if (minLastLineWidth > 0 && rawLines.size > 1) {
            avoidOrphan(g, rawLines, minLastLineWidth)
        }
        return rawLines.map { FlowLine(it, lineHeight) }
    }

    /**
     * 避免末行孤字：末行不足 minLastLineWidth 宽（如只剩「打。」）时，从上一行行尾匀片段下来；
     * 匀出的片段不违反行首/行尾禁则（开头标点不留在上一行尾，收尾标点不落到末行首）
     */
    private fun avoidOrphan(g: Graphics2D, rawLines: List<MutableList<Piece>>, minLastLineWidth: Int) {
        val last = rawLines.last()
        val prev = rawLines[rawLines.size - 2]
        fun lastWidth(): Int = last.lastOrNull()?.let { it.x + width(g, it.font, it.text) } ?: 0
        while (prev.size > 6 && lastWidth() < minLastLineWidth) {
            val moved = mutableListOf<Piece>()
            do {
                moved.add(0, prev.removeAt(prev.lastIndex))
            } while (prev.isNotEmpty() &&
                (isNoLineEnd(prev.last().text) || isNoLineStart(moved.first().text))
            )
            last.addAll(0, moved)
            // 重排末行各片段的横向位置
            var x = 0
            val reflowed = last.map { piece ->
                val at = x
                x += width(g, piece.font, piece.text)
                Piece(at, piece.text, piece.font, piece.color)
            }
            last.clear()
            last.addAll(reflowed)
        }
    }

    private fun isNoLineEnd(text: String): Boolean =
        text.length == 1 && NO_LINE_END.indexOf(text[0]) >= 0

    private fun isNoLineStart(text: String): Boolean =
        text.length == 1 && NO_LINE_START.indexOf(text[0]) >= 0

    private fun flowAndPlace(
        g: Graphics2D, lines: MutableList<PlacedLine>, runs: List<Run>,
        maxWidth: Int, maxLines: Int, lineHeight: Int, top: Int, minLastLineWidth: Int = 0
    ): Int {
        var y = top
        flow(g, runs, maxWidth, maxLines, lineHeight, minLastLineWidth).forEach {
            lines += PlacedLine(y, it.pieces, it.height)
            y += it.height
        }
        return y
    }

    /** 战报面板排版：返回各元素的绝对坐标与面板高度 */
    private fun layoutRecap(g: Graphics2D, recap: ShareRecap): RecapLayout {
        val innerW = W - 2 * (PANEL_X + PANEL_PAD)
        val lines = mutableListOf<PlacedLine>()
        var top = PANEL_TOP + PANEL_PAD

        // 标签行：「赛后战报」胶囊（左）+ 来源与时间（右）
        val tagTop = top
        top += TAG_H + 18

        // 标题：最多两行，尽量在空格处断开并让两行长短均衡
        titleLines(g, recap.title, innerW).forEach {
            lines += PlacedLine(top, it.pieces, it.height)
            top += it.height
        }
        top += 16

        // 叙述段：按原文分段，合计超过 NARRATIVE_MAX_LINES 行以省略号收尾
        var budget = NARRATIVE_MAX_LINES
        for (paragraph in recap.paragraphs) {
            if (budget <= 0) break
            val before = lines.size
            top = flowAndPlace(
                g, lines, tokenize(paragraph).map { Run(it, fontRecapBody, BODY_COLOR) },
                innerW, budget, BODY_LINE_H, top, minLastLineWidth = 4 * fontRecapBody.size
            ) + PARAGRAPH_GAP
            budget -= lines.size - before
        }
        top -= PARAGRAPH_GAP

        // 两队球员数据：队名（含战绩）一行 + 球员数据流式排布；每队得分最高者高亮
        var dividerY = -1
        if (recap.teamStats.isNotEmpty()) {
            dividerY = top + 6
            top += 28
            for (team in recap.teamStats) {
                lines += PlacedLine(top, listOf(Piece(0, team.teamLabel, fontStatLabel, Color.WHITE)), STAT_LABEL_LINE_H)
                top += STAT_LABEL_LINE_H
                val star = team.topScorerIndex
                val runs = team.entries.mapIndexed { i, entry ->
                    Run(
                        entry + if (i < team.entries.lastIndex) "、" else "",
                        if (i == star) fontStatStar else fontStat,
                        if (i == star) STAR_COLOR else STAT_COLOR
                    )
                }
                top = flowAndPlace(g, lines, runs, innerW, Int.MAX_VALUE, STAT_LINE_H, top) + TEAM_GAP
            }
            top -= TEAM_GAP - 6
        }

        return RecapLayout(tagTop, metaLabel(recap), lines, dividerY, top + PANEL_PAD)
    }

    /** 把一组片段从行首起排成一行 */
    private fun singleLine(g: Graphics2D, runs: List<Run>, lineHeight: Int): FlowLine {
        val pieces = mutableListOf<Piece>()
        var x = 0
        for (run in runs) {
            pieces += Piece(x, run.text, run.font, run.color)
            x += width(g, run.font, run.text)
        }
        return FlowLine(pieces, lineHeight)
    }

    private fun lineWidth(g: Graphics2D, line: FlowLine): Int =
        line.pieces.lastOrNull()?.let { it.x + width(g, it.font, it.text) } ?: 0

    /**
     * 标题排版：一行放得下就一行；否则两行，并尽量在空格或句末标点（！？。）后断开、让两行长短均衡
     * （贪心折行常把最后几个字挤成孤行，如「…纳兹·里德 / 24+14」）。超过两行以省略号收尾。
     */
    private fun titleLines(g: Graphics2D, title: String, maxWidth: Int): List<FlowLine> {
        val runs = tokenize(title).map { Run(it, fontRecapTitle, Color.WHITE) }
        val greedy = flow(g, runs, maxWidth, 2, TITLE_LINE_H)
        if (greedy.size != 2) return greedy

        var best: List<FlowLine>? = null
        var bestDiff = Int.MAX_VALUE
        for (i in 1 until runs.size) {
            val afterSpace = runs[i].text == " "
            val afterSentenceEnd = runs[i - 1].text.isNotEmpty() &&
                SENTENCE_END.indexOf(runs[i - 1].text.last()) >= 0
            if (!afterSpace && !afterSentenceEnd) continue
            val secondStart = if (afterSpace) i + 1 else i
            if (secondStart >= runs.size) continue
            val first = singleLine(g, runs.subList(0, i), TITLE_LINE_H)
            val second = singleLine(g, runs.subList(secondStart, runs.size), TITLE_LINE_H)
            val w1 = lineWidth(g, first)
            val w2 = lineWidth(g, second)
            if (maxOf(w1, w2) > maxWidth) continue
            val diff = kotlin.math.abs(w1 - w2)
            if (diff < bestDiff) {
                bestDiff = diff
                best = listOf(first, second)
            }
        }
        return best ?: greedy
    }

    /** 面板右上角的来源与时间，如 "直播吧 · 12月8日 13:05" */
    private fun metaLabel(recap: ShareRecap): String {
        val time = Regex("""(\d{4})-(\d{1,2})-(\d{1,2})\s+(\d{1,2}:\d{2})""").find(recap.publishTime)
            ?.let { m -> "${m.groupValues[2].toInt()}月${m.groupValues[3].toInt()}日 ${m.groupValues[4]}" }
        return listOf(recap.source, time).filter { !it.isNullOrEmpty() }.joinToString(" · ")
    }

    // ---------------- 战报卡：绘制 ----------------

    private fun drawRecap(g: Graphics2D, layout: RecapLayout) {
        // 面板衬底
        val panelW = W - 2 * PANEL_X
        val panelH = layout.bottom - PANEL_TOP
        g.color = Color(255, 255, 255, 26)
        g.fill(RoundRectangle2D.Float(PANEL_X.toFloat(), PANEL_TOP.toFloat(), panelW.toFloat(), panelH.toFloat(), 20f, 20f))

        val textX = PANEL_X + PANEL_PAD
        val innerW = panelW - 2 * PANEL_PAD

        // 标签「赛后战报」
        val tagText = "赛后战报"
        val tagW = width(g, fontTag, tagText) + 32
        g.color = Color(255, 255, 255, 52)
        g.fill(RoundRectangle2D.Float(textX.toFloat(), layout.tagTop.toFloat(), tagW.toFloat(), TAG_H.toFloat(), 17f, 17f))
        g.font = fontTag
        g.color = Color.WHITE
        val tagFm = g.fontMetrics
        g.drawString(tagText, textX + 16, layout.tagTop + (TAG_H - tagFm.ascent - tagFm.descent) / 2 + tagFm.ascent)

        // 来源与时间（右）
        g.font = fontMeta
        g.color = Color(255, 255, 255, 150)
        val metaFm = g.fontMetrics
        g.drawString(layout.meta, textX + innerW - metaFm.stringWidth(layout.meta),
            layout.tagTop + (TAG_H - metaFm.ascent - metaFm.descent) / 2 + metaFm.ascent)

        // 正文各行（同一行的片段按最大基线对齐）
        for (line in layout.lines) {
            var ascent = 0
            var descent = 0
            for (piece in line.pieces) {
                val fm = g.getFontMetrics(piece.font)
                ascent = maxOf(ascent, fm.ascent)
                descent = maxOf(descent, fm.descent)
            }
            val baseline = line.top + (line.height - ascent - descent) / 2 + ascent
            for (piece in line.pieces) {
                g.font = piece.font
                g.color = piece.color
                g.drawString(piece.text, textX + piece.x, baseline)
            }
        }

        // 叙述与数据区之间的分隔线
        if (layout.dividerY >= 0) {
            g.color = Color(255, 255, 255, 46)
            g.fillRect(textX, layout.dividerY, innerW, 1)
        }
    }

    // ---------------- 公共绘制 ----------------

    /** 在指定位置绘制白底黑模块二维码（ZXing） */
    private fun drawQrCode(g: Graphics2D, content: String, x: Int, y: Int, size: Int) {
        runCatching {
            val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
            // 白底圆角衬底保证深色背景下可扫
            g.color = Color(255, 255, 255, 235)
            g.fill(RoundRectangle2D.Float((x - 8).toFloat(), (y - 8).toFloat(), (size + 16).toFloat(), (size + 16).toFloat(), 12f, 12f))
            g.color = Color(0x11, 0x11, 0x11)
            val moduleW = size.toFloat() / matrix.width
            val moduleH = size.toFloat() / matrix.height
            for (mx in 0 until matrix.width) {
                for (my in 0 until matrix.height) {
                    if (matrix.get(mx, my)) {
                        g.fillRect(x + (mx * moduleW).toInt(), y + (my * moduleH).toInt(),
                            moduleW.toInt() + 1, moduleH.toInt() + 1)
                    }
                }
            }
        } // 二维码生成失败静默跳过（不影响卡片主体）
    }

    /** 一侧队伍：圆形 logo + 下方居中中文队名 */
    private fun drawTeam(g: Graphics2D, logo: Image?, name: String, cx: Int, cy: Int, r: Int) {
        if (logo != null) {
            val oldClip = g.clip
            g.clip = Ellipse2D.Float((cx - r).toFloat(), (cy - r).toFloat(), (2 * r).toFloat(), (2 * r).toFloat())
            g.drawImage(logo, cx - r, cy - r, 2 * r, 2 * r, null)
            g.clip = oldClip
            // logo 描边圈
            g.color = Color(255, 255, 255, 60)
            g.drawOval(cx - r, cy - r, 2 * r, 2 * r)
        } else {
            g.color = Color(255, 255, 255, 30)
            g.fillOval(cx - r, cy - r, 2 * r, 2 * r)
            g.font = fontZh
            g.color = Color.WHITE
            val abbr = name.take(2)
            val fm = g.fontMetrics
            g.drawString(abbr, cx - fm.stringWidth(abbr) / 2, cy + fm.ascent / 2 - 6)
        }
        // 队名（下方居中）
        g.font = fontZh
        g.color = Color.WHITE
        val nw = g.fontMetrics.stringWidth(name)
        g.drawString(name, cx - nw / 2, cy + r + 52)
    }

    /** 拉取队徽图片（失败返回 null，由缩写徽章兜底） */
    private fun loadLogo(url: String, size: Int): Image? {
        if (url.isEmpty()) return null
        return runCatching {
            client.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                ImageIO.read(resp.body?.byteStream())
                    ?.getScaledInstance(size, size, Image.SCALE_SMOOTH)
            }
        }.getOrNull()
    }

    /** 复制图片到系统剪贴板（EDT 调用） */
    fun copyToClipboard(image: Image) {
        val clipboard = Toolkit.getDefaultToolkit().getSystemClipboard()
        clipboard.setContents(ImageSelection(image), null)
    }

    /** AWT 图片剪贴板载体（微信/QQ/画图均可直接粘贴） */
    private class ImageSelection(private val image: Image) : Transferable, ClipboardOwner {
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
        override fun getTransferData(flavor: DataFlavor): Any {
            if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
            return image
        }
        override fun lostOwnership(clipboard: Clipboard, contents: Transferable) { /* 图片已在剪贴板快照中，无需处理 */ }
    }
}
