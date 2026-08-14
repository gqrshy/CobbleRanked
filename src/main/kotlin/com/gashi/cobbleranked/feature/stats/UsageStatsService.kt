package com.gashi.cobbleranked.feature.stats

import com.gashi.cobbleranked.core.model.stats.BattleRecord
import com.gashi.cobbleranked.core.model.stats.PokemonUsageStats
import com.gashi.cobbleranked.core.model.stats.UsageStatistics
import com.gashi.cobbleranked.core.repository.UsageStatsRepository

class UsageStatsService(
    private val repository: UsageStatsRepository
) {
    suspend fun calculateStatistics(
        seasonName: String,
        format: String,
        minElo: Int,
        maxElo: Int = Int.MAX_VALUE
    ): UsageStatistics {
        val records = repository.findBattleRecords(seasonName, format.uppercase(), minElo, maxElo)
        return aggregateStats(records)
    }

    suspend fun getBattleCount(seasonName: String, format: String, minElo: Int): Int {
        return repository.countBattles(seasonName, format.uppercase(), minElo)
    }

    suspend fun clearSeason(seasonName: String) {
        repository.deleteBySeason(seasonName)
    }

    private fun aggregateStats(records: List<BattleRecord>): UsageStatistics {
        if (records.isEmpty()) {
            return UsageStatistics(totalBattles = 0, totalPokemon = 0, species = emptyList())
        }

        val totalBattles = records.size

        data class PokemonWithWin(val pokemon: com.gashi.cobbleranked.core.model.stats.BattlePokemonSnapshot, val isWinner: Boolean)
        val allPokemonWithWin = records.flatMap { record ->
            record.pokemon.map { PokemonWithWin(it, record.isWinner) }
        }
        val totalPokemon = allPokemonWithWin.size

        val speciesGroups = allPokemonWithWin.groupBy { it.pokemon.species }

        val speciesStats = speciesGroups.map { (species, entries) ->
            val pokemonList = entries.map { it.pokemon }
            val winCount = entries.count { it.isWinner }
            val count = pokemonList.size
            val usagePercent = (count.toDouble() / totalBattles) * 100
            val winRate = if (count > 0) (winCount.toDouble() / count) * 100 else 0.0

            val abilities = pokemonList.groupBy { it.ability }
                .mapValues { (_, list) -> (list.size.toDouble() / count) * 100 }
                .toList()
                .sortedByDescending { it.second }
                .toMap()

            val items = pokemonList.groupBy { it.item }
                .mapValues { (_, list) -> (list.size.toDouble() / count) * 100 }
                .toList()
                .sortedByDescending { it.second }
                .toMap()

            val allMoves = pokemonList.flatMap { it.moves }
            val moves = allMoves.groupBy { it }
                .mapValues { (_, list) -> (list.size.toDouble() / count) * 100 }
                .toList()
                .sortedByDescending { it.second }
                .take(10)
                .toMap()

            val natures = pokemonList.groupBy { it.nature }
                .mapValues { (_, list) -> (list.size.toDouble() / count) * 100 }
                .toList()
                .sortedByDescending { it.second }
                .toMap()

            val evSpreads = pokemonList.groupBy { it.evSpread }
                .mapValues { (_, list) -> (list.size.toDouble() / count) * 100 }
                .toList()
                .sortedByDescending { it.second }
                .take(10)
                .toMap()

            val teammates = calculateTeammates(species, records)

            PokemonUsageStats(
                name = species,
                usagePercent = usagePercent,
                count = count,
                winRate = winRate,
                abilities = abilities,
                items = items,
                moves = moves,
                natures = natures,
                evSpreads = evSpreads,
                teammates = teammates
            )
        }
            .sortedByDescending { it.usagePercent }

        return UsageStatistics(
            totalBattles = totalBattles,
            totalPokemon = totalPokemon,
            species = speciesStats
        )
    }

    private fun calculateTeammates(species: String, records: List<BattleRecord>): Map<String, Double> {
        val battlesWithSpecies = records.filter { record ->
            record.pokemon.any { it.species == species }
        }

        if (battlesWithSpecies.isEmpty()) return emptyMap()

        val teammateCount = mutableMapOf<String, Int>()
        battlesWithSpecies.forEach { record ->
            record.pokemon
                .filter { it.species != species }
                .map { it.species }
                .distinct()
                .forEach { teammate ->
                    teammateCount[teammate] = (teammateCount[teammate] ?: 0) + 1
                }
        }

        return teammateCount
            .mapValues { (_, count) -> (count.toDouble() / battlesWithSpecies.size) * 100 }
            .toList()
            .sortedByDescending { it.second }
            .take(10)
            .toMap()
    }
}
