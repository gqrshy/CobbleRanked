package com.gashi.cobbleranked.core.service

import com.gashi.cobbleranked.core.model.BattleFormat
import com.cobblemon.mod.common.pokemon.Pokemon

sealed class ValidationResult {
    data object Valid : ValidationResult()
    data class Invalid(val reasons: List<String>) : ValidationResult()
}

data class Blacklist(
    val species: Set<String> = emptySet(),
    val abilities: Set<String> = emptySet(),
    val items: Set<String> = emptySet(),
    val moves: Set<String> = emptySet()
)

interface ValidationService {
    fun validateTeam(pokemon: List<Pokemon>, format: BattleFormat, blacklist: Blacklist): ValidationResult
    fun validateTeamSize(pokemonCount: Int, format: BattleFormat): ValidationResult
}

class DefaultValidationService : ValidationService {

    override fun validateTeam(
        pokemon: List<Pokemon>,
        format: BattleFormat,
        blacklist: Blacklist
    ): ValidationResult {
        val errors = mutableListOf<String>()

        pokemon.forEach { mon ->
            val speciesName = mon.species.name
            if (blacklist.species.contains(speciesName)) {
                errors.add("$speciesName is banned in ${format.name}")
            }

            val abilityName = mon.ability.name
            if (blacklist.abilities.contains(abilityName)) {
                errors.add("Ability $abilityName is banned")
            }

            mon.heldItem().let { stack ->
                if (!stack.isEmpty) {
                    val itemId = stack.item.toString()
                    if (blacklist.items.contains(itemId)) {
                        errors.add("Item $itemId is banned")
                    }
                }
            }

            mon.moveSet.getMoves().forEach { move ->
                if (blacklist.moves.contains(move.name)) {
                    errors.add("Move ${move.name} is banned")
                }
            }
        }

        return if (errors.isEmpty()) ValidationResult.Valid else ValidationResult.Invalid(errors)
    }

    override fun validateTeamSize(pokemonCount: Int, format: BattleFormat): ValidationResult {
        val teamSize = format.getEffectiveTeamSize()
        return if (pokemonCount >= teamSize) {
            ValidationResult.Valid
        } else {
            ValidationResult.Invalid(listOf("Not enough Pokemon (need $teamSize, have $pokemonCount)"))
        }
    }
}
