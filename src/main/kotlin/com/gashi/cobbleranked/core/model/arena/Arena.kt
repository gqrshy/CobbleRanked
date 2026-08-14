package com.gashi.cobbleranked.core.model.arena

import net.minecraft.util.Identifier
import net.minecraft.util.math.BlockPos
import net.minecraft.util.math.Vec3d

data class Arena(
    val name: String,
    val world: Identifier,
    val player1Pos: Position,
    val player2Pos: Position,
    val spectatorPos: Position?,
    val exitPos: Position?,
    val exitWorld: Identifier? = null,
    val fieldEffectCenter: Position? = null,
    val fieldEffectRadius: Int = 8,
    val enabled: Boolean = true,
    val stadiumId: String? = null
)

data class Position(
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Float = 0f,
    val pitch: Float = 0f
) {
    fun toBlockPos(): BlockPos = BlockPos(x.toInt(), y.toInt(), z.toInt())
    fun toVec3d(): Vec3d = Vec3d(x, y, z)
}
