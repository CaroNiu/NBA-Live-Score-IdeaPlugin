package com.caro.nba.service

import com.caro.nba.NBASettingsState
import com.caro.nba.datasource.DataSource
import com.caro.nba.datasource.DataSourceManager
import com.caro.nba.model.NBAStandings

/**
 * NBA 排名数据服务
 *
 * 委托给 DataSourceManager 进行多数据源管理和自动 fallback。
 * 数据源配置从 NBASettingsState 读取。
 */
class StandingsService {

    /**
     * 获取排名数据
     */
    fun getStandings(): Result<NBAStandings> {
        return getStandingsWithSource().first
    }

    /**
     * 获取排名数据（返回实际使用的数据源）
     */
    fun getStandingsWithSource(): Pair<Result<NBAStandings>, DataSource> {
        return try {
            val settings = NBASettingsState.getInstance()
            val primarySource = DataSource.fromId(settings.dataSource)
            val sportsDbKey = settings.sportsDbApiKey.ifBlank { "3" }
            val manager = DataSourceManager(primarySource, settings.ballDontLieApiKey, sportsDbKey)
            manager.getStandings()
        } catch (e: Exception) {
            val failure: Result<NBAStandings> = Result.failure(e)
            return failure to DataSource.ESPN
        }
    }
}
