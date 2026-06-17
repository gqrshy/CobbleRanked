package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class MatchmakingConfig(
    val recentOpponentAvoidance: RecentOpponentAvoidanceConfig = RecentOpponentAvoidanceConfig(),
    val queueAnnouncements: QueueAnnouncementConfig = QueueAnnouncementConfig()
)

/**
 * Chat broadcast that alerts online players when someone is waiting in the ranked queue, so
 * opponents can join and reduce wait time. Disabled by default.
 */
@Serializable
data class QueueAnnouncementConfig(
    val enabled: Boolean = false,
    // Announce immediately when a player becomes the only one waiting in a ranked format.
    val announceOnJoin: Boolean = true,
    // Re-announce every N minutes while someone is still waiting alone (0 = no reminder). This
    // value also acts as the anti-spam cooldown per format.
    val reminderIntervalMinutes: Int = 2,
    // For the periodic reminder, only announce once the oldest waiter has waited this long
    // (avoids announcing matches that pair up within seconds).
    val minWaitSeconds: Int = 15,
    // Make the message clickable to run `command` (e.g. open the ranked menu).
    val clickable: Boolean = true,
    val command: String = "/ranked"
)

@Serializable
data class RecentOpponentAvoidanceConfig(
    val enabled: Boolean = true,
    val avoidCount: Int = 3,
    val expirationSeconds: Int = 300,
    val relaxAfterSeconds: Int = 120,
    val minimumQueueSize: Int = 4
)
