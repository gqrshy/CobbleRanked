package com.gashi.cobbleranked.feature.stats.export

import com.gashi.cobbleranked.core.model.stats.PokemonUsageStats
import com.gashi.cobbleranked.core.model.stats.UsageStatistics
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object HtmlTemplates {

    private val json = Json { prettyPrint = false }

    /** Escape HTML special characters to prevent XSS */
    private fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    /** Escape for use in JavaScript string literals */
    private fun escapeJs(text: String): String = text
        .replace("\\", "\\\\")
        .replace("'", "\\'")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    /**
     * CSS styles for the usage stats page
     */
    private val CSS = """
        @import url('https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&display=swap');

        :root {
            --bg-dark: #1a1a1d;
            --bg-card: #25252a;
            --bg-hover: #2f2f35;
            --accent: #f5a623;
            --accent-green: #4cd964;
            --accent-red: #ff6b6b;
            --text-primary: #ffffff;
            --text-secondary: #a0a0a0;
            --text-muted: #666;
            --border: #3a3a40;
        }

        * { margin: 0; padding: 0; box-sizing: border-box; }

        body {
            font-family: 'Inter', system-ui, sans-serif;
            background: var(--bg-dark);
            color: var(--text-primary);
            min-height: 100vh;
        }

        header {
            background: linear-gradient(135deg, #2d2d35 0%, #1a1a1d 100%);
            padding: 1rem 2rem;
            display: flex;
            align-items: center;
            gap: 1rem;
            border-bottom: 1px solid var(--border);
        }

        header h1 { font-size: 1.5rem; font-weight: 700; }
        header h2 { font-size: 0.9rem; color: var(--accent); font-weight: 500; }

        .main { display: flex; min-height: calc(100vh - 70px); }

        /* Sidebar */
        .sidebar {
            width: 260px;
            background: var(--bg-card);
            border-right: 1px solid var(--border);
            display: flex;
            flex-direction: column;
            flex-shrink: 0;
        }

        .sidebar-header { padding: 1rem; border-bottom: 1px solid var(--border); }
        .sidebar-label { font-size: 0.75rem; color: var(--text-secondary); margin-bottom: 0.5rem; text-transform: uppercase; }

        .filter-buttons { display: flex; gap: 0.5rem; flex-wrap: wrap; margin-bottom: 1rem; }
        .filter-btn {
            padding: 0.4rem 0.8rem;
            background: var(--bg-dark);
            border: 1px solid var(--border);
            border-radius: 4px;
            color: var(--text-secondary);
            font-size: 0.8rem;
            cursor: pointer;
            text-decoration: none;
            transition: all 0.2s;
        }
        .filter-btn:hover { background: var(--bg-hover); color: var(--text-primary); }
        .filter-btn.active { background: var(--accent); color: #000; border-color: var(--accent); }

        .pokemon-list {
            flex: 1;
            overflow-y: auto;
            padding: 0.5rem;
        }

        .pokemon-item {
            display: flex;
            justify-content: space-between;
            align-items: center;
            padding: 0.6rem 0.8rem;
            border-radius: 6px;
            cursor: pointer;
            transition: all 0.15s;
            margin-bottom: 2px;
        }
        .pokemon-item:hover { background: var(--bg-hover); }
        .pokemon-item.active { background: var(--accent); color: #000; }
        .pokemon-item.active .pokemon-usage { color: #000; }

        .pokemon-name { font-size: 0.85rem; font-weight: 500; }
        .pokemon-usage { font-size: 0.8rem; color: var(--accent); font-weight: 600; }

        /* Main Content */
        .content { flex: 1; padding: 1.5rem 2rem; overflow-y: auto; }

        .top-row {
            display: flex;
            justify-content: space-between;
            align-items: flex-start;
            margin-bottom: 1.5rem;
            padding-bottom: 1rem;
            border-bottom: 1px solid var(--border);
        }

        .pokemon-header { display: flex; align-items: center; gap: 1rem; }
        .pokemon-header img { width: 80px; height: 80px; image-rendering: pixelated; }
        .pokemon-header h1 { font-size: 1.8rem; font-weight: 700; }
        .type-icons { display: flex; gap: 0.3rem; margin-top: 0.3rem; }
        .type-icon { width: 20px; height: 20px; }

        .top-stats { display: flex; gap: 2rem; }
        .top-stat { text-align: center; }
        .top-stat-label { font-size: 0.75rem; color: var(--text-secondary); margin-bottom: 0.3rem; }
        .top-stat-value { font-size: 1.5rem; font-weight: 700; }
        .top-stat-value.rank { color: var(--accent); }
        .top-stat-value.percent { color: var(--accent-green); }
        .top-stat-value.samples { color: #ff9500; }

        .stats-grid {
            display: grid;
            grid-template-columns: repeat(3, 1fr);
            gap: 1.5rem;
        }

        @media (max-width: 1200px) {
            .stats-grid { grid-template-columns: repeat(2, 1fr); }
        }

        @media (max-width: 800px) {
            .stats-grid { grid-template-columns: 1fr; }
            .sidebar { width: 200px; }
        }

        .stat-section {
            background: var(--bg-card);
            border-radius: 10px;
            padding: 1rem;
            border: 1px solid var(--border);
        }

        .stat-section h3 {
            font-size: 0.9rem;
            color: var(--text-secondary);
            margin-bottom: 1rem;
            padding-bottom: 0.5rem;
            border-bottom: 1px solid var(--border);
        }

        .stat-row {
            display: flex;
            justify-content: space-between;
            align-items: center;
            padding: 0.4rem 0;
            font-size: 0.85rem;
        }

        .stat-row-left { display: flex; align-items: center; gap: 0.5rem; flex: 1; }
        .stat-row-value { color: var(--accent); font-weight: 600; min-width: 50px; text-align: right; }

        /* Base Stats */
        .base-stat { margin-bottom: 0.6rem; }
        .base-stat-row { display: flex; align-items: center; gap: 0.5rem; }
        .base-stat-label { width: 60px; font-size: 0.8rem; color: var(--text-secondary); }
        .base-stat-value { width: 30px; font-size: 0.85rem; font-weight: 600; }
        .base-stat-bar { flex: 1; height: 8px; background: var(--bg-dark); border-radius: 4px; overflow: hidden; }
        .base-stat-fill { height: 100%; border-radius: 4px; transition: width 0.3s; }
        .bar-red { background: #ff6b6b; }
        .bar-orange { background: #ff9500; }
        .bar-yellow { background: #f5a623; }
        .bar-green { background: #4cd964; }
        .bar-cyan { background: #5ac8fa; }
        .bar-blue { background: #007aff; }

        /* Teammate sprites */
        .teammate-sprite { width: 32px; height: 32px; image-rendering: pixelated; }

        /* Scrollbar */
        ::-webkit-scrollbar { width: 8px; }
        ::-webkit-scrollbar-track { background: var(--bg-dark); }
        ::-webkit-scrollbar-thumb { background: var(--border); border-radius: 4px; }
        ::-webkit-scrollbar-thumb:hover { background: #555; }

        /* Leaderboard link */
        .leaderboard-link {
            display: block;
            padding: 0.8rem;
            margin: 0.5rem;
            background: linear-gradient(135deg, #4a3f7a 0%, #2d2d35 100%);
            border-radius: 8px;
            text-align: center;
            color: var(--text-primary);
            text-decoration: none;
            font-weight: 600;
            transition: all 0.2s;
        }
        .leaderboard-link:hover { transform: translateY(-2px); box-shadow: 0 4px 12px rgba(0,0,0,0.3); }
    """.trimIndent()

    /**
     * JavaScript for handling Pokemon selection
     */
    private val JS = """
        let pokemonData = {};
        let currentPokemon = null;

        function escHtml(str) {
            const div = document.createElement('div');
            div.textContent = str;
            return div.innerHTML;
        }

        function initData(data) {
            pokemonData = data;
            if (data.species && data.species.length > 0) {
                selectPokemon(data.species[0].name);
            }
        }

        function selectPokemon(name) {
            currentPokemon = pokemonData.species.find(p => p.name === name);
            if (!currentPokemon) return;

            // Update active state in sidebar
            document.querySelectorAll('.pokemon-item').forEach(el => {
                el.classList.toggle('active', el.dataset.name === name);
            });

            // Update main content
            updateContent();
        }

        function updateContent() {
            const p = currentPokemon;
            if (!p) return;

            const rank = pokemonData.species.findIndex(x => x.name === p.name) + 1;

            document.getElementById('pokemon-sprite').src = getSpriteUrl(p.name);
            document.getElementById('pokemon-name').textContent = p.name;
            document.getElementById('usage-rank').textContent = '#' + rank;
            document.getElementById('usage-percent').textContent = p.usagePercent.toFixed(1) + '%';
            document.getElementById('samples').textContent = p.count.toLocaleString();

            // Update stat sections
            updateStatSection('moves-list', p.moves);
            updateStatSection('items-list', p.items);
            updateStatSection('abilities-list', p.abilities);
            updateStatSection('natures-list', p.natures);
            updateStatSection('spreads-list', p.evSpreads);
            updateTeammates('teammates-list', p.teammates);
        }

        function updateStatSection(id, data) {
            const container = document.getElementById(id);
            if (!container || !data) return;

            container.innerHTML = Object.entries(data).slice(0, 10).map(([name, percent]) =>
                '<div class="stat-row">' +
                    '<div class="stat-row-left"><span>' + escHtml(name) + '</span></div>' +
                    '<span class="stat-row-value">' + percent.toFixed(1) + '%</span>' +
                '</div>'
            ).join('');
        }

        function updateTeammates(id, data) {
            const container = document.getElementById(id);
            if (!container || !data) return;

            container.innerHTML = Object.entries(data).slice(0, 8).map(([name, percent]) =>
                '<div class="stat-row">' +
                    '<div class="stat-row-left">' +
                        '<img src="' + getSpriteUrl(name) + '" class="teammate-sprite" onerror="this.style.display=\'none\'">' +
                        '<span>' + escHtml(name) + '</span>' +
                    '</div>' +
                    '<span class="stat-row-value">' + percent.toFixed(1) + '%</span>' +
                '</div>'
            ).join('');
        }

        function getSpriteUrl(name) {
            const normalized = name.toLowerCase().replace(/ /g, '-').replace(/:/g, '').replace(/\./g, '').replace(/'/g, '');
            return 'https://img.pokemondb.net/sprites/home/normal/' + normalized + '.png';
        }
    """.trimIndent()

    /**
     * Generate the main usage stats page for a specific format and elo tier.
     * All Pokemon data is embedded as JSON for client-side rendering.
     */
    fun usageStatsPage(
        seasonName: String,
        seasonDirName: String,
        format: String,
        eloTier: Int,
        stats: UsageStatistics,
        formats: List<String>,
        eloTiers: List<Int>,
        seasons: List<Pair<Int, String>> = emptyList()
    ): String {
        val statsJson = json.encodeToString(stats)

        val pokemonListHtml = stats.species.mapIndexed { _, pokemon ->
            val safeName = escapeHtml(pokemon.name)
            val jsName = escapeJs(pokemon.name)
            """<div class="pokemon-item" data-name="$safeName" onclick="selectPokemon('$jsName')">
                <span class="pokemon-name">$safeName</span>
                <span class="pokemon-usage">${String.format("%.1f", pokemon.usagePercent)}%</span>
            </div>"""
        }.joinToString("\n")

        val formatButtonsHtml = formats.joinToString("\n") { f ->
            val active = if (f.equals(format, ignoreCase = true)) "active" else ""
            val safeFormat = escapeHtml(f)
            """<a href="../../${f.lowercase()}/$eloTier/index.html" class="filter-btn $active">$safeFormat</a>"""
        }

        val eloButtonsHtml = eloTiers.joinToString("\n") { tier ->
            val active = if (tier == eloTier) "active" else ""
            """<a href="../$tier/index.html" class="filter-btn $active">${tier}+</a>"""
        }

        return """
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>${escapeHtml(format)} Usage Stats - ${escapeHtml(seasonName)} | CobbleRanked</title>
    <style>$CSS</style>
</head>
<body>
    <header>
        <div>
            <h1>CobbleRanked</h1>
            <h2>Ranked Usage</h2>
        </div>
    </header>

    <div class="main">
        <div class="sidebar">
            <div class="sidebar-header">
                <div class="sidebar-label">Format</div>
                <div class="filter-buttons">
                    $formatButtonsHtml
                </div>
                <div class="sidebar-label">Elo Division</div>
                <div class="filter-buttons">
                    $eloButtonsHtml
                </div>
            </div>
            <a href="../../leaderboard_${format.lowercase()}.html" class="leaderboard-link">View Leaderboard</a>
            <div class="pokemon-list">
                $pokemonListHtml
            </div>
        </div>

        <div class="content">
            <div class="top-row">
                <div class="pokemon-header">
                    <img id="pokemon-sprite" src="" alt="" onerror="this.style.display='none'">
                    <div>
                        <h1 id="pokemon-name">Select a Pokemon</h1>
                    </div>
                </div>
                <div class="top-stats">
                    <div class="top-stat">
                        <div class="top-stat-label">Usage Rank</div>
                        <div class="top-stat-value rank" id="usage-rank">-</div>
                    </div>
                    <div class="top-stat">
                        <div class="top-stat-label">Usage Percent</div>
                        <div class="top-stat-value percent" id="usage-percent">-</div>
                    </div>
                    <div class="top-stat">
                        <div class="top-stat-label">Samples</div>
                        <div class="top-stat-value samples" id="samples">-</div>
                    </div>
                </div>
            </div>

            <div class="stats-grid">
                <div class="stat-section">
                    <h3>Moves</h3>
                    <div id="moves-list"></div>
                </div>
                <div class="stat-section">
                    <h3>Items</h3>
                    <div id="items-list"></div>
                </div>
                <div class="stat-section">
                    <h3>Abilities</h3>
                    <div id="abilities-list"></div>
                </div>
                <div class="stat-section">
                    <h3>Natures</h3>
                    <div id="natures-list"></div>
                </div>
                <div class="stat-section">
                    <h3>EV Spreads</h3>
                    <div id="spreads-list"></div>
                </div>
                <div class="stat-section">
                    <h3>Common Teammates</h3>
                    <div id="teammates-list"></div>
                </div>
            </div>

            <div style="text-align: center; margin-top: 2rem; color: var(--text-muted); font-size: 0.8rem;">
                <p>$seasonName - ${stats.totalBattles} teams analyzed</p>
                <p><a href="../../../index.html" style="color: var(--accent);">Back to Home</a></p>
            </div>
        </div>
    </div>

    <script>
    $JS
    const statsData = $statsJson;
    initData(statsData);
    </script>
</body>
</html>
        """.trimIndent()
    }

    /**
     * Generate the index page
     */
    fun indexPage(seasonName: String, seasonDirName: String, formats: List<String>): String {
        val safeSeasonName = escapeHtml(seasonName)
        return """
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>CobbleRanked Usage Statistics - $safeSeasonName</title>
    <style>
        @import url('https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&display=swap');

        * { margin: 0; padding: 0; box-sizing: border-box; }

        body {
            font-family: 'Inter', system-ui, sans-serif;
            background: linear-gradient(135deg, #1a1a1d 0%, #2d2d35 100%);
            color: #fff;
            min-height: 100vh;
            display: flex;
            flex-direction: column;
            align-items: center;
            justify-content: center;
            padding: 2rem;
        }

        h1 { font-size: 3rem; margin-bottom: 0.5rem; }
        h2 { font-size: 1.2rem; color: #f5a623; margin-bottom: 3rem; }

        .section-title { font-size: 1rem; color: #a0a0a0; margin-bottom: 1rem; text-transform: uppercase; }

        .cards { display: flex; gap: 1.5rem; flex-wrap: wrap; justify-content: center; margin-bottom: 3rem; }

        .card {
            background: rgba(37, 37, 42, 0.9);
            border: 1px solid #3a3a40;
            border-radius: 12px;
            padding: 2rem 3rem;
            text-decoration: none;
            color: #fff;
            transition: all 0.3s;
            min-width: 200px;
            text-align: center;
        }
        .card:hover { transform: translateY(-5px); box-shadow: 0 10px 30px rgba(0,0,0,0.3); border-color: #f5a623; }
        .card h3 { font-size: 1.3rem; margin-bottom: 0.5rem; }
        .card p { color: #a0a0a0; font-size: 0.9rem; }

        .footer { color: #666; font-size: 0.85rem; margin-top: 2rem; }
    </style>
</head>
<body>
    <h1>CobbleRanked</h1>
    <h2>$safeSeasonName - Usage Statistics</h2>

    <div class="section-title">Usage Statistics</div>
    <div class="cards">
        ${formats.joinToString("\n") { format ->
            val safeFormat = escapeHtml(format)
            """<a href="$seasonDirName/${format.lowercase()}/1000/index.html" class="card">
                <h3>$safeFormat</h3>
                <p>View usage stats</p>
            </a>"""
        }}
    </div>

    <div class="section-title">Leaderboards</div>
    <div class="cards">
        ${formats.joinToString("\n") { format ->
            val safeFormat = escapeHtml(format)
            """<a href="$seasonDirName/leaderboard_${format.lowercase()}.html" class="card">
                <h3>$safeFormat Rankings</h3>
                <p>View top players</p>
            </a>"""
        }}
    </div>

    <p class="footer">Generated by CobbleRanked</p>
</body>
</html>
    """.trimIndent()
    }

    /**
     * Normalize Pokemon name for file paths and URLs
     */
    fun normalizePokemonName(pokemonName: String): String =
        pokemonName.lowercase()
            .replace(" ", "-")
            .replace(":", "")
            .replace(".", "")
            .replace("'", "")

    /**
     * Data class for leaderboard entry
     */
    data class LeaderboardEntry(
        val rank: Int,
        val uuid: String,
        val playerName: String,
        val elo: Int,
        val tier: String,
        val wins: Int,
        val matches: Int,
        val winRate: Double,
        val bestStreak: Int
    )

    /**
     * HTML template for leaderboard page
     */
    fun leaderboardPage(
        seasonName: String,
        format: String,
        entries: List<LeaderboardEntry>,
        formats: List<String>
    ): String {
        val safeSeasonName = escapeHtml(seasonName)
        val safeFormat = escapeHtml(format)
        val rowsHtml = entries.joinToString("\n") { entry ->
            val rankClass = when (entry.rank) {
                1 -> "gold"
                2 -> "silver"
                3 -> "bronze"
                else -> ""
            }
            val safeName = escapeHtml(entry.playerName)
            val safeTier = escapeHtml(entry.tier)
            """
            <tr class="$rankClass">
                <td class="rank">#${entry.rank}</td>
                <td class="player">
                    <img src="https://mc-heads.net/avatar/$safeName/32" alt="" class="avatar" onerror="this.src='https://mc-heads.net/avatar/MHF_Steve/32'">
                    <span>$safeName</span>
                </td>
                <td class="elo">${entry.elo}</td>
                <td class="tier">$safeTier</td>
                <td class="record">${entry.wins}W ${entry.matches - entry.wins}L</td>
                <td class="winrate">${String.format("%.1f", entry.winRate)}%</td>
                <td class="streak">${entry.bestStreak}</td>
            </tr>
            """
        }

        return """
<!DOCTYPE html>
<html lang="en">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0">
    <title>$safeFormat Leaderboard - $safeSeasonName | CobbleRanked</title>
    <style>
        @import url('https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&display=swap');

        * { margin: 0; padding: 0; box-sizing: border-box; }

        body {
            font-family: 'Inter', system-ui, sans-serif;
            background: #1a1a1d;
            color: #fff;
            min-height: 100vh;
            padding: 2rem;
        }

        header {
            text-align: center;
            margin-bottom: 2rem;
        }
        header h1 { font-size: 2rem; margin-bottom: 0.3rem; }
        header h2 { font-size: 1rem; color: #f5a623; }

        .filters {
            display: flex;
            justify-content: center;
            gap: 0.5rem;
            margin-bottom: 2rem;
            flex-wrap: wrap;
        }
        .filter-btn {
            padding: 0.5rem 1rem;
            background: #25252a;
            border: 1px solid #3a3a40;
            border-radius: 6px;
            color: #a0a0a0;
            text-decoration: none;
            transition: all 0.2s;
        }
        .filter-btn:hover { background: #2f2f35; color: #fff; }
        .filter-btn.active { background: #f5a623; color: #000; border-color: #f5a623; }

        .stats-row {
            display: flex;
            justify-content: center;
            gap: 3rem;
            margin-bottom: 2rem;
        }
        .stat-box { text-align: center; }
        .stat-value { font-size: 2rem; font-weight: 700; color: #f5a623; }
        .stat-label { font-size: 0.8rem; color: #a0a0a0; }

        table {
            width: 100%;
            max-width: 1000px;
            margin: 0 auto;
            border-collapse: collapse;
        }

        th {
            text-align: left;
            padding: 1rem;
            color: #a0a0a0;
            font-size: 0.75rem;
            text-transform: uppercase;
            border-bottom: 1px solid #3a3a40;
        }

        td {
            padding: 0.8rem 1rem;
            border-bottom: 1px solid #25252a;
        }

        tr:hover { background: #25252a; }

        .rank { font-weight: 700; width: 60px; }
        tr.gold .rank { color: #ffd700; }
        tr.silver .rank { color: #c0c0c0; }
        tr.bronze .rank { color: #cd7f32; }

        .player { display: flex; align-items: center; gap: 0.8rem; }
        .avatar { width: 32px; height: 32px; border-radius: 4px; }

        .elo { font-weight: 700; color: #5ac8fa; }
        .tier { color: #a0a0a0; }
        .winrate { color: #4cd964; }
        .streak { color: #ff9500; }

        .footer {
            text-align: center;
            margin-top: 2rem;
            color: #666;
        }
        .footer a { color: #f5a623; }
    </style>
</head>
<body>
    <header>
        <h1>$safeFormat Leaderboard</h1>
        <h2>$safeSeasonName</h2>
    </header>

    <div class="filters">
        ${formats.joinToString("\n") { f ->
            val active = if (f.equals(format, ignoreCase = true)) "active" else ""
            val safeFmt = escapeHtml(f)
            """<a href="leaderboard_${f.lowercase()}.html" class="filter-btn $active">$safeFmt</a>"""
        }}
    </div>

    <div class="stats-row">
        <div class="stat-box">
            <div class="stat-value">${entries.size}</div>
            <div class="stat-label">Ranked Players</div>
        </div>
        <div class="stat-box">
            <div class="stat-value">${entries.sumOf { it.matches }}</div>
            <div class="stat-label">Total Matches</div>
        </div>
        <div class="stat-box">
            <div class="stat-value">${if (entries.isNotEmpty()) entries.first().elo else 0}</div>
            <div class="stat-label">Top Rating</div>
        </div>
    </div>

    <table>
        <thead>
            <tr>
                <th>Rank</th>
                <th>Player</th>
                <th>Rating</th>
                <th>Tier</th>
                <th>Record</th>
                <th>Win Rate</th>
                <th>Best Streak</th>
            </tr>
        </thead>
        <tbody>
            $rowsHtml
        </tbody>
    </table>

    <div class="footer">
        <p><a href="${format.lowercase()}/1000/index.html">View Usage Stats</a> | <a href="../index.html">Back to Home</a></p>
    </div>
</body>
</html>
        """.trimIndent()
    }
}
