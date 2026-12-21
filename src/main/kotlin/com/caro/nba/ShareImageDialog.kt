package com.caro.nba

import com.caro.nba.model.NBAGame
import com.caro.nba.model.ShareRecap
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBLabel
import java.awt.BorderLayout
import java.awt.Image
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * 分享图预览对话框：展示生成的比分卡片，并提示图片已复制到剪贴板。
 *
 * @param note 底部提示文案（可含 `<br>` 换行），默认见 [noteFor]
 */
class ShareImageDialog(project: Project?, private val image: Image, private val note: String = BASE_NOTE) : DialogWrapper(project) {

    init {
        title = "分享图已生成"
        setOKButtonText("完成")
        init()
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(0, 10))
        // 等比缩放到预览尺寸（原始 1000 宽按宽 480；带战报的加长卡按高 600 限制，小屏也能一屏看全）
        val srcW = image.getWidth(null).coerceAtLeast(1)
        val srcH = image.getHeight(null).coerceAtLeast(1)
        var previewW = 480
        var previewH = srcH * previewW / srcW
        if (previewH > MAX_PREVIEW_H) {
            previewH = MAX_PREVIEW_H
            previewW = srcW * previewH / srcH
        }
        val icon = JBLabel(javax.swing.ImageIcon(image.getScaledInstance(previewW, previewH, Image.SCALE_SMOOTH)))
        icon.horizontalAlignment = javax.swing.SwingConstants.CENTER
        panel.add(icon, BorderLayout.CENTER)
        val noteLabel = JBLabel("<html><div style='text-align: center;'>$note</div></html>").apply {
            horizontalAlignment = javax.swing.SwingConstants.CENTER
        }
        val south = JPanel().apply { layout = javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS) }
        south.add(noteLabel)
        // 评分入口：分享成功是用户最有好感的时刻。没点过且最多出现 3 次（出现即计数）
        if (RatingNudge.takeShareDialogSlot(NBASettingsState.getInstance())) {
            south.add(javax.swing.Box.createVerticalStrut(4))
            south.add(javax.swing.JLabel("觉得好用？去 Marketplace 评分 ⭐", javax.swing.SwingConstants.CENTER).apply {
                foreground = com.intellij.ui.JBColor(0x0066CC, 0x4A9EFF)
                cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                toolTipText = MarketplaceLinks.REVIEWS_URL
                addMouseListener(object : java.awt.event.MouseAdapter() {
                    override fun mouseClicked(e: java.awt.event.MouseEvent?) {
                        RatingNudge.markClicked(NBASettingsState.getInstance())
                        com.intellij.ide.BrowserUtil.browse(MarketplaceLinks.REVIEWS_URL)
                    }
                })
            })
        }
        panel.add(south, BorderLayout.SOUTH)
        return panel
    }

    companion object {
        private const val BASE_NOTE = "已复制到剪贴板，可直接粘贴到微信 / QQ / 微博"

        /** 加长卡片（战报卡）的预览高度上限 */
        private const val MAX_PREVIEW_H = 600

        /** 预览弹窗底部提示：终场但战报尚未发布时，说明当前生成的是不含战报的比分卡 */
        fun noteFor(game: NBAGame, recap: ShareRecap?): String =
            if (game.status == "finished" && recap == null) {
                "$BASE_NOTE<br>该场战报尚未发布，当前为终场比分卡；战报发布后重新生成即可带上战报"
            } else {
                BASE_NOTE
            }
    }
}
