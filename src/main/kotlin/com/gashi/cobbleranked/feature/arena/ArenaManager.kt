package com.gashi.cobbleranked.feature.arena

import com.gashi.cobbleranked.core.model.arena.Arena
import com.gashi.cobbleranked.core.model.arena.Position
import com.gashi.cobbleranked.infrastructure.config.ConfigLoader
import com.gashi.cobbleranked.infrastructure.config.model.ArenaConfig
import com.gashi.cobbleranked.infrastructure.config.model.ArenaData
import com.gashi.cobbleranked.infrastructure.config.model.ArenaSelectionMode
import com.gashi.cobbleranked.infrastructure.config.model.PositionData
import net.minecraft.util.Identifier
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class ArenaManager(private var config: ArenaConfig, private val configPath: Path) {
    private val arenaStates = ConcurrentHashMap<String, ArenaState>()
    private val selectionMode = config.selectionMode
    private val lock = ReentrantLock()

    init {
        loadArenasFromConfig()
    }

    private fun loadArenasFromConfig() {
        arenaStates.clear()
        config.arenas.forEach { data ->
            val arena = Arena(
                name = data.name,
                world = Identifier.tryParse(data.world) ?: Identifier.of("minecraft", "overworld"),
                player1Pos = data.player1Position.toPosition(),
                player2Pos = data.player2Position.toPosition(),
                spectatorPos = data.spectatorPosition?.toPosition(),
                exitPos = data.exitPosition?.toPosition(),
                exitWorld = data.exitWorld?.let { Identifier.tryParse(it) },
                fieldEffectCenter = data.fieldEffectCenter?.toPosition(),
                fieldEffectRadius = data.fieldEffectRadius,
                enabled = data.enabled,
                stadiumId = data.stadiumId
            )
            arenaStates[arena.name] = ArenaState(arena, inUse = false)
        }
    }

    fun acquireArena(): Arena? = lock.withLock {
        val available = arenaStates.values.filter { !it.inUse && it.arena.enabled }
        val selected = when (selectionMode) {
            ArenaSelectionMode.RANDOM -> available.randomOrNull()
            ArenaSelectionMode.SEQUENTIAL -> available.firstOrNull()
        }
        selected?.let {
            it.inUse = true
            it.arena
        }
    }

    fun setInUse(arenaName: String, inUse: Boolean) = lock.withLock {
        arenaStates[arenaName]?.inUse = inUse
    }

    fun isInUse(arenaName: String): Boolean = lock.withLock {
        arenaStates[arenaName]?.inUse ?: false
    }

    fun getAllArenas(): List<Arena> = arenaStates.values.map { it.arena }

    fun getArena(name: String): Arena? = arenaStates[name]?.arena

    fun setArenaPosition(
        arenaName: String,
        positionName: String,
        position: Position,
        world: String
    ) = lock.withLock {
        val existingData = config.arenas.find { it.name == arenaName }
        val posData = PositionData(position.x, position.y, position.z, position.yaw, position.pitch)

        val newData = if (existingData != null) {
            when (positionName) {
                "pos1" -> existingData.copy(player1Position = posData, world = world)
                "pos2" -> existingData.copy(player2Position = posData)
                "exit" -> existingData.copy(exitPosition = posData, exitWorld = world)
                "spectator" -> existingData.copy(spectatorPosition = posData)
                "center" -> existingData.copy(fieldEffectCenter = posData)
                else -> existingData
            }
        } else {
            ArenaData(
                name = arenaName,
                world = world,
                player1Position = if (positionName == "pos1") posData else PositionData(0.0, 100.0, 0.0),
                player2Position = if (positionName == "pos2") posData else PositionData(0.0, 100.0, 10.0),
                exitPosition = if (positionName == "exit") posData else null,
                exitWorld = if (positionName == "exit") world else null,
                spectatorPosition = if (positionName == "spectator") posData else null,
                fieldEffectCenter = if (positionName == "center") posData else null,
                enabled = true
            )
        }

        val updatedArenas = config.arenas.filter { it.name != arenaName } + newData
        config = config.copy(arenas = updatedArenas)
        saveConfig()

        val arena = Arena(
            name = newData.name,
            world = Identifier.tryParse(newData.world) ?: Identifier.of("minecraft", "overworld"),
            player1Pos = newData.player1Position.toPosition(),
            player2Pos = newData.player2Position.toPosition(),
            spectatorPos = newData.spectatorPosition?.toPosition(),
            exitPos = newData.exitPosition?.toPosition(),
            exitWorld = newData.exitWorld?.let { Identifier.tryParse(it) },
            fieldEffectCenter = newData.fieldEffectCenter?.toPosition(),
            fieldEffectRadius = newData.fieldEffectRadius,
            enabled = newData.enabled,
            stadiumId = newData.stadiumId
        )
        val wasInUse = arenaStates[arenaName]?.inUse ?: false
        arenaStates[arenaName] = ArenaState(arena, wasInUse)
    }

    fun setFieldEffectCenter(arenaName: String, center: Position, radius: Int) = lock.withLock {
        val existingData = config.arenas.find { it.name == arenaName } ?: return@withLock false
        val centerData = PositionData(center.x, center.y, center.z, center.yaw, center.pitch)

        val updatedData = existingData.copy(fieldEffectCenter = centerData, fieldEffectRadius = radius)
        val updatedArenas = config.arenas.filter { it.name != arenaName } + updatedData
        config = config.copy(arenas = updatedArenas)
        saveConfig()

        val arena = arenaStates[arenaName]?.arena?.copy(
            fieldEffectCenter = center,
            fieldEffectRadius = radius
        ) ?: return@withLock false
        val wasInUse = arenaStates[arenaName]?.inUse ?: false
        arenaStates[arenaName] = ArenaState(arena, wasInUse)
        true
    }

    fun setArenaEnabled(arenaName: String, enabled: Boolean): Boolean = lock.withLock {
        val existingData = config.arenas.find { it.name == arenaName } ?: return@withLock false

        val updatedData = existingData.copy(enabled = enabled)
        val updatedArenas = config.arenas.filter { it.name != arenaName } + updatedData
        config = config.copy(arenas = updatedArenas)
        saveConfig()

        val currentState = arenaStates[arenaName] ?: return@withLock false
        val updatedArena = currentState.arena.copy(enabled = enabled)
        arenaStates[arenaName] = ArenaState(updatedArena, currentState.inUse)
        true
    }

    fun resetAllArenas(): Int = lock.withLock {
        var count = 0
        arenaStates.values.forEach { state ->
            if (state.inUse) {
                state.inUse = false
                count++
            }
        }
        count
    }

    fun getStatistics(): ArenaStatistics {
        val all = arenaStates.values.toList()
        return ArenaStatistics(
            total = all.size,
            available = all.count { !it.inUse && it.arena.enabled },
            inUse = all.count { it.inUse },
            disabled = all.count { !it.arena.enabled }
        )
    }

    private fun saveConfig() {
        ConfigLoader.save(configPath, ArenaConfig.serializer(), config)
    }

    fun reloadFromDisk() {
        val reloaded = ConfigLoader.reload(configPath, ArenaConfig.serializer()) ?: return
        config = reloaded
        lock.withLock {
            val inUseNames = arenaStates.filter { it.value.inUse }.keys.toSet()
            loadArenasFromConfig()
            inUseNames.forEach { name -> arenaStates[name]?.let { it.inUse = true } }
        }
    }

    private data class ArenaState(val arena: Arena, var inUse: Boolean)

    data class ArenaStatistics(
        val total: Int,
        val available: Int,
        val inUse: Int,
        val disabled: Int
    )
}

private fun com.gashi.cobbleranked.infrastructure.config.model.PositionData.toPosition() =
    Position(x, y, z, yaw, pitch)

private fun Position.toPositionData() =
    PositionData(x, y, z, yaw, pitch)
