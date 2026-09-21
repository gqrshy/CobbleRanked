package com.gashi.cobbleranked.infrastructure.config

import com.gashi.cobbleranked.infrastructure.config.model.*

data class AppConfig(
    val main: MainConfig,
    val battle: BattleConfig,
    val matchmaking: MatchmakingConfig,
    val arenas: ArenaConfig,
    val season: SeasonConfig,
    val rewards: RewardConfig,
    val elo: EloConfig,
    val missions: MissionConfig = MissionConfig.default(),
    val luckPerms: LuckPermsConfig = LuckPermsConfig(),
    val restrictions: RestrictionConfig = RestrictionConfig(),
    val music: MusicSystemConfig = MusicSystemConfig(),
    val api: ApiConfig = ApiConfig(),
    val sounds: SoundConfig = SoundConfig(),
    val cosmetics: CosmeticsConfig = CosmeticsConfig()
)
