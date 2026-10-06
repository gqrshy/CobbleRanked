package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.api.battles.model.actor.BattleActor
import com.cobblemon.mod.common.battles.ActiveBattlePokemon
import com.cobblemon.mod.common.battles.DefaultActionResponse
import com.cobblemon.mod.common.battles.PassActionResponse
import com.cobblemon.mod.common.battles.ShowdownActionRequest
import com.cobblemon.mod.common.battles.ShowdownActionResponse
import com.cobblemon.mod.common.battles.ShowdownActionResponseType
import com.cobblemon.mod.common.battles.ShowdownMoveset
import com.cobblemon.mod.common.battles.ShowdownPokemon
import com.cobblemon.mod.common.battles.SwitchActionResponse
import java.util.UUID

/**
 * Builds the choice the server submits for a player who did not answer in time.
 *
 * WHY NOT ALWAYS `default`
 * ------------------------
 * Showdown's `default` is safe for a MOVE request, but for a SWITCH request (the replacement screen
 * after a K.O., U-turn, Eject Button...) it crashes Cobblemon's Showdown fork. `Side.autoChoose()`
 * calls `chooseSwitch()` with no argument, and Cobblemon's own edit of that function reads
 * `slotText.length > 2` on the undefined argument:
 *
 *   sim/side.js:625   if (isNaN(slot) || slot < 0 || slotText.length > 2) {   // TypeError
 *
 * (identical in Cobblemon 1.7.3 and 1.8.1, and in every region's showdown/sim/side.js). The
 * TypeError escapes `BattleStream._write`, is stored with `pushError`, and the next read throws
 * inside the `for await` loop that `showdown/index.js` uses to pump Showdown's output to Cobblemon.
 * That promise has no catch, so the pump dies SILENTLY: from then on nothing Showdown says reaches
 * the server. Both actors sit with request=null and mustChoose=false, the watchdog sees a stall,
 * its own `default` nudges go nowhere, and the match is closed as a draw without ELO. That is the
 * reported "if you take too long to switch after a faint, the ranked bugs and ends in a draw":
 * the forced-switch turn timer (25s) fired and submitted `default`.
 *
 * Reproduced against the deployed Showdown files with a node harness: `>p1 default` on a
 * forceSwitch request kills the pump, `>p1 switch 2` does not.
 *
 * So for any switch request we name the Pokemon explicitly, exactly like the client does, and use
 * `default` only for move requests. Slots are picked from the request's own side list, which is
 * Showdown's order and Showdown's view of who is fainted or on the field.
 */
object SafeAutoChoice {

    /** True when Showdown is asking this actor to send in a replacement (any forced slot). */
    fun isForcedSwitch(request: ShowdownActionRequest?): Boolean =
        request?.forceSwitch?.any { it } == true

    /**
     * One response per active slot of [actor], valid for [request], never relying on Showdown's
     * `default` for a switch. Returns null when no answer could be built (the caller then treats it
     * as a failed auto-select).
     */
    fun build(actor: BattleActor, request: ShowdownActionRequest): List<ShowdownActionResponse>? {
        val slots = actor.activePokemon.size
        if (slots == 0) return null
        if (!isForcedSwitch(request)) {
            return List(slots) { DefaultActionResponse() }
        }

        val side = runCatching { request.side?.pokemon }.getOrNull()
        val picks = if (!side.isNullOrEmpty()) pickSlots(request, side) else null
        val usedUuids = mutableSetOf<UUID>()
        val responses = ArrayList<ShowdownActionResponse>(slots)
        for (index in 0 until slots) {
            if (request.forceSwitch.getOrNull(index) != true) {
                responses += PassActionResponse
                continue
            }
            val active = actor.activePokemon[index]
            if (picks != null) {
                val slot = picks.getOrNull(index)
                if (slot == null) {
                    // Fewer candidates than forced slots: Showdown expects a pass for the rest.
                    responses += PassActionResponse
                    continue
                }
                // Prefer Cobblemon's own switch response (the client's path, validated by
                // Cobblemon); fall back to naming Showdown's slot directly when Cobblemon's check
                // cannot express the case (Revival Blessing on a fainted ally that is still "active").
                val uuid = runCatching { side!![slot].uuid }.getOrNull()
                val viaCobblemon = uuid?.let { SwitchActionResponse(it) }
                    ?.takeIf { runCatching { it.isValid(active, null, true) }.getOrDefault(false) }
                responses += viaCobblemon ?: ShowdownSlotSwitch(slot + 1)
                continue
            }
            // No side list in the request (should not happen): fall back to Cobblemon's party view.
            val onField = actor.getSide().activePokemon.mapNotNull { it.battlePokemon?.uuid }.toSet()
            val fallback = actor.pokemonList
                .filter { it.uuid !in onField && it.uuid !in usedUuids && it.health > 0 }
                .map { SwitchActionResponse(it.uuid) }
                .firstOrNull { runCatching { it.isValid(active, null, true) }.getOrDefault(false) }
            if (fallback != null) {
                usedUuids += fallback.newPokemonId
                responses += fallback
            } else {
                responses += PassActionResponse
            }
        }
        return responses
    }

    /**
     * The raw Showdown line for the same choice, for the watchdog paths that write to the simulator
     * directly. Null when no line can be built for a switch request.
     */
    fun rawLine(showdownId: String, request: ShowdownActionRequest?): String? {
        if (request == null || !isForcedSwitch(request)) return ">$showdownId default"
        val side = runCatching { request.side?.pokemon }.getOrNull()
        if (side.isNullOrEmpty()) return null
        val picks = pickSlots(request, side)
        val parts = request.forceSwitch.mapIndexed { index, forced ->
            val slot = if (forced) picks.getOrNull(index) else null
            if (slot == null) "pass" else "switch ${slot + 1}"
        }
        return ">$showdownId ${parts.joinToString(", ")}"
    }

    /**
     * Showdown slot (0-based index into the request's side list) to send in for each request slot,
     * null where nothing can be sent. Normal replacement: the first healthy Pokemon on the bench.
     * Revival Blessing: the first fainted Pokemon, which may be a fainted ally still on the field
     * (Showdown allows that only for Revival Blessing).
     */
    private fun pickSlots(request: ShowdownActionRequest, side: List<ShowdownPokemon>): List<Int?> {
        val used = mutableSetOf<Int>()
        val activeIndices = side.indices.filter { side[it].active }
        return request.forceSwitch.mapIndexed { index, forced ->
            if (!forced) return@mapIndexed null
            val reviving = activeIndices.getOrNull(index)?.let { side[it].reviving } == true
            val slot = side.indices.firstOrNull { i ->
                i !in used && if (reviving) isFainted(side[i]) else (!side[i].active && !isFainted(side[i]))
            }
            slot?.also { used += it }
        }
    }

    private fun isFainted(pokemon: ShowdownPokemon): Boolean {
        val condition = runCatching { pokemon.condition }.getOrNull() ?: return false
        return condition.endsWith(" fnt") || condition.startsWith("0 ") || condition == "0"
    }

    /**
     * "switch <Showdown slot>" without Cobblemon's party validation. Server-side only: it is
     * never sent to a client, so it needs no network encoding.
     */
    private class ShowdownSlotSwitch(val showdownSlot: Int) : ShowdownActionResponse(ShowdownActionResponseType.SWITCH) {
        override fun isValid(activeBattlePokemon: ActiveBattlePokemon, showdownMoveSet: ShowdownMoveset?, forceSwitch: Boolean) = true
        override fun toShowdownString(activeBattlePokemon: ActiveBattlePokemon, showdownMoveSet: ShowdownMoveset?) = "switch $showdownSlot"
        override fun toString() = "ShowdownSlotSwitch($showdownSlot)"
    }
}
