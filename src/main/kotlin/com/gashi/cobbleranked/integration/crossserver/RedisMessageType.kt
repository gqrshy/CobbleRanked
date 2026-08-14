package com.gashi.cobbleranked.integration.crossserver

enum class RedisMessageType {
    QUEUE_JOIN,
    QUEUE_LEAVE,
    MATCH_FOUND,
    MATCH_STARTED,
    MATCH_ENDED,
    MATCH_CANCELED,
    PLAYER_READY,
    TRANSFER_REQUEST,
    SERVER_HEARTBEAT,
    BATTLE_RESULT,
    CACHE_INVALIDATE,
    SEASON_ROTATED,
    SEASON_PAUSED,
    SEASON_RESUMED
}
