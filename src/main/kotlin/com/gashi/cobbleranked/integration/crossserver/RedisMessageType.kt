package com.gashi.cobbleranked.integration.crossserver

/**
 * Types of messages sent through Redis pub/sub
 */
enum class RedisMessageType {
    /** Player joined matchmaking queue */
    QUEUE_JOIN,

    /** Player left matchmaking queue */
    QUEUE_LEAVE,

    /** Match found between players */
    MATCH_FOUND,

    /** Match started (players transferred) */
    MATCH_STARTED,

    /** Match ended */
    MATCH_ENDED,

    /** Match canceled (player disconnected) */
    MATCH_CANCELED,

    /** Player clicked ready */
    PLAYER_READY,

    /** Transfer player to another server */
    TRANSFER_REQUEST,

    /** Server heartbeat */
    SERVER_HEARTBEAT,

    /** Battle result ready */
    BATTLE_RESULT,

    /** Cache invalidation */
    CACHE_INVALIDATE,

    /** Season rotated */
    SEASON_ROTATED,

    /** Season paused by admin */
    SEASON_PAUSED,

    /** Season resumed by admin */
    SEASON_RESUMED
}
