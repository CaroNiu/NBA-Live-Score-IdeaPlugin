package com.caro.nba.model

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * 比赛开球时刻解析（各数据源 startTime 语义不一）
 *
 * - ESPN：UTC ISO，如 2026-11-10T00:00Z
 * - 直播吧 / 新浪：北京时间文本 yyyy-MM-dd HH:mm
 * - NBA.com 等：展示文本，解析不了返回 null
 */
object GameTime {
    private val CN_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")
    private val EASTERN_ZONE: ZoneId = ZoneId.of("America/New_York")
    private val CN_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    /** 开球时刻（用户本地时区）；解析不了返回 null */
    fun start(game: NBAGame): ZonedDateTime? {
        val raw = game.startTime
        try {
            return OffsetDateTime.parse(raw).atZoneSameInstant(ZoneId.systemDefault())
        } catch (_: DateTimeParseException) {
        }
        return try {
            LocalDateTime.parse(raw.take(16), CN_FORMAT)
                .atZone(CN_ZONE)
                .withZoneSameInstant(ZoneId.systemDefault())
        } catch (_: DateTimeParseException) {
            null
        }
    }

    /** 本地开球时刻 HH:mm（如 "01:00"）；解析不了返回 null */
    fun localKickoff(game: NBAGame): String? =
        start(game)?.format(DateTimeFormatter.ofPattern("HH:mm"))

    /** 比赛所属的美东日期；解析不了返回 null */
    fun easternDate(game: NBAGame): LocalDate? =
        start(game)?.withZoneSameInstant(EASTERN_ZONE)?.toLocalDate()

    /** 圣诞大战：美东 12 月 25 日的比赛（NBA 赛季固定的全年焦点比赛日） */
    fun isChristmasGame(game: NBAGame): Boolean {
        val date = easternDate(game) ?: return false
        return date.monthValue == 12 && date.dayOfMonth == 25
    }
}
