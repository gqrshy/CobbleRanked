package com.gashi.cobbleranked.integration.permission

object Permissions {
    private const val BASE = "cobbleranked"

    object Admin {
        private const val PREFIX = "$BASE.admin"

        const val ARENA_CREATE = "$PREFIX.arena.create"
        const val ARENA_DELETE = "$PREFIX.arena.delete"
        const val ARENA_EDIT = "$PREFIX.arena.edit"
        const val ARENA_LIST = "$PREFIX.arena.list"
        const val ARENA_TELEPORT = "$PREFIX.arena.teleport"

        const val CONFIG_RELOAD = "$PREFIX.config.reload"
        const val CONFIG_VIEW = "$PREFIX.config.view"

        const val PLAYER_RESET = "$PREFIX.player.reset"
        const val PLAYER_SET_ELO = "$PREFIX.player.setelo"
        const val PLAYER_VIEW_OTHERS = "$PREFIX.player.viewothers"
        const val PLAYER_MANAGE = "$PREFIX.player.manage"

        const val QUEUE_CLEAR = "$PREFIX.queue.clear"
        const val QUEUE_KICK = "$PREFIX.queue.kick"
        const val QUEUE_VIEW = "$PREFIX.queue.view"

        const val SEASON_START = "$PREFIX.season.start"
        const val SEASON_END = "$PREFIX.season.end"
        const val SEASON_VIEW = "$PREFIX.season.view"
        const val SEASON_MANAGE = "$PREFIX.season.manage"

        const val USAGE_MANAGE = "$PREFIX.usage.manage"
        const val LEADERBOARD_EXPORT = "$PREFIX.leaderboard.export"
        const val PLACEHOLDER_MANAGE = "$PREFIX.placeholder.manage"
        const val MIGRATION = "$PREFIX.migration"
        const val API_MANAGE = "$PREFIX.api.manage"

        const val FORCEEND = "$PREFIX.forceend"

        const val DEBUG = "$PREFIX.debug"
    }

    object Player {
        private const val PREFIX = "$BASE.player"

        const val USE = "$PREFIX.use"
        const val CASUAL_USE = "$PREFIX.casual.use"
        const val QUEUE_JOIN = "$PREFIX.queue.join"
        const val QUEUE_LEAVE = "$PREFIX.queue.leave"

        const val STATS_VIEW = "$PREFIX.stats.view"
        const val LEADERBOARD_VIEW = "$PREFIX.leaderboard.view"
        const val HISTORY_VIEW = "$PREFIX.history.view"
        const val HISTORY_VIEW_OTHERS = "$PREFIX.history.viewothers"

        const val FORMAT_SINGLES = "$PREFIX.format.singles"
        const val FORMAT_DOUBLES = "$PREFIX.format.doubles"
        const val FORMAT_TRIPLES = "$PREFIX.format.triples"

        const val BYPASS_COOLDOWN = "$PREFIX.bypass.cooldown"
        const val BYPASS_QUEUE_LIMIT = "$PREFIX.bypass.queuelimit"
    }

    object Rank {
        private const val PREFIX = "$BASE.rank"

        fun forRank(rankKey: String): String = "$PREFIX.$rankKey"
        fun titleForRank(rankKey: String): String = "$PREFIX.title.$rankKey"
    }
}
