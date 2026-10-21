package com.gashi.cobbleranked.presentation.fancymenu;

import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * «¿Cómo lo consigo?» of the shared reward sheet sc_ficha (Felix 20-10, JUGADOR-NUEVO D9). Copy of
 * E:/RESOURCE-MC/menus-fancymenu/plantillas-java/MetaPremio.java: change it THERE and copy it to every plugin that fills
 * sc_ficha (list in familias/GUIA.md, «Ver lo que vas a conseguir»).
 *
 * <p>Contract: every tile of sc_ficha also sends {@code sc_fi<k>_meta} = {@link #de(String, String, String)} of that
 * tile, ALWAYS (the variable is shared by 18 plugins: a tile that skipped it would keep the goal of another plugin's
 * sheet). The value is the id of a goal page of familias/como.js ({@code sc_como_<id>}) or «-» = no goal, and then the
 * tile shows no «?» button. Read only: it only picks which help page a button opens.
 */
public final class MetaPremio {
    private MetaPremio() {}

    /** The 15 goal ids of familias/como.js (METAS), plus «-». */
    public static final Set<String> METAS = Set.of("competitivo", "menta", "pulsera", "mega_a", "mega_s", "legendario",
            "shiny", "ditto", "skin", "cosmetico", "peluche", "ruleta", "casa", "fly", "huecos");

    /** Megastones of the S list (herreria canje.yml «S» + «excluidas»), full item id with «-» (lucarionite-z is A). */
    private static final Set<String> MEGA_S = Set.of("charizardite-x", "charizardite-y", "diancite", "latiasite", "latiosite",
            "lucarionite", "gardevoirite", "salamencite", "mewtwonite-x", "mewtwonite-y", "greninjite", "swampertite", "lopunnite");

    /** Legendary, mythical and ultra beast species (Cobblemon ids, no dashes or spaces). */
    private static final Set<String> LEGENDARIOS = Set.of("articuno", "zapdos", "moltres", "mewtwo", "mew", "raikou",
            "entei", "suicune", "lugia", "hooh", "celebi", "regirock", "regice", "registeel", "latias", "latios", "kyogre",
            "groudon", "rayquaza", "jirachi", "deoxys", "uxie", "mesprit", "azelf", "dialga", "palkia", "heatran",
            "regigigas", "giratina", "cresselia", "phione", "manaphy", "darkrai", "shaymin", "arceus", "victini", "cobalion",
            "terrakion", "virizion", "tornadus", "thundurus", "reshiram", "zekrom", "landorus", "kyurem", "keldeo",
            "meloetta", "genesect", "xerneas", "yveltal", "zygarde", "diancie", "hoopa", "volcanion", "typenull", "silvally",
            "tapukoko", "tapulele", "tapubulu", "tapufini", "cosmog", "cosmoem", "solgaleo", "lunala", "nihilego",
            "buzzwole", "pheromosa", "xurkitree", "celesteela", "kartana", "guzzlord", "necrozma", "magearna", "marshadow",
            "poipole", "naganadel", "stakataka", "blacephalon", "zeraora", "meltan", "melmetal", "zacian", "zamazenta",
            "eternatus", "kubfu", "urshifu", "zarude", "regieleki", "regidrago", "glastrier", "spectrier", "calyrex",
            "enamorus", "wochien", "chienpao", "tinglu", "chiyu", "koraidon", "miraidon", "walkingwake", "ironleaves",
            "okidogi", "munkidori", "fezandipiti", "ogerpon", "terapagos", "pecharunt", "gougingfire", "ragingbolt",
            "ironboulder", "ironcrown",
            // paradox Pokémon (they are in the network's legendary pools)
            "greattusk", "screamtail", "brutebonnet", "fluttermane", "slitherwing", "sandyshocks", "roaringmoon", "irontreads",
            "ironbundle", "ironhands", "ironjugulis", "ironmoth", "ironthorns", "ironvaliant");

    private static final Pattern ESPECIE = Pattern.compile("species:\"(?:cobblemon:)?([a-z0-9_\\-]+)\"");
    private static final Pattern ASPECTOS = Pattern.compile("aspects:\\[([^\\]]*)\\]");
    private static final Pattern MEGAPIEDRA = Pattern.compile("^genesisforms:([a-z]+ite(?:[-_][xyz])?)$");

    /**
     * Goal of one reward tile: {@code key} the item id drawn ({@code cobblemon:pokemon_model} for a 3D Pokémon),
     * {@code nbt} its components («[]» or empty when none), {@code nombre} the name the player reads (colour codes
     * allowed). Returns a goal id of {@link #METAS} or «-». Never throws.
     */
    public static String de(String key, String nbt, String nombre) {
        try {
            return clasifica(key == null ? "" : key.toLowerCase(Locale.ROOT).trim(), nbt == null ? "" : nbt.toLowerCase(Locale.ROOT),
                    limpia(nombre));
        } catch (RuntimeException e) {
            return "-";
        }
    }

    private static String clasifica(String key, String nbt, String n) {
        // 1. the item itself: the most reliable signal
        if (key.endsWith("_mint")) return "menta";
        if (key.endsWith("mega_bracelet") || key.endsWith("mega_ring")) return "pulsera";
        Matcher mp = MEGAPIEDRA.matcher(key);
        if (mp.matches()) return MEGA_S.contains(mp.group(1).replace('_', '-')) ? "mega_s" : "mega_a";
        if (key.equals("cobblemon:pokemon_model")) {
            Matcher e = ESPECIE.matcher(nbt);
            String sp = e.find() ? e.group(1).replace("-", "").replace("_", "") : "";
            Matcher a = ASPECTOS.matcher(nbt);
            String asp = a.find() ? a.group(1) : "";
            if (asp.contains("\"shiny\"") || n.contains("shiny")) return "shiny";
            // a Pokémon with a look (skin, e.g. «chiyu coral» of the season crate) = how to get skins, even a legendary one
            if (!asp.replaceAll("\"(male|female)\"|,|\\s", "").isEmpty() || n.contains("skin")) return "skin";
            if (LEGENDARIOS.contains(sp)) return "legendario";
            if (sp.equals("ditto")) return "ditto";
            return "-";
        }
        // 2. the name the player reads (keys, vouchers, money-free rewards)
        if (n.contains("menta")) return "menta";
        if (n.contains("pulsera mega") || n.contains("megapulsera")) return "pulsera";
        if (n.contains("megapiedra")) return n.matches(".*\\b(s|lista s|categoria s|del mes)\\b.*") || n.contains("llave") ? "mega_s" : "mega_a";
        if (n.contains("legendari")) return "legendario";
        if (n.contains("llave pokemon") || n.contains("llave de pokemon") || n.contains("llaves pokemon") || n.contains("shiny")) return "shiny";
        if (n.contains("ditto")) return "ditto";
        if (n.contains("temporada") || n.contains("skin")) return "skin";
        if (n.contains("cosmetico")) return "cosmetico";
        if (n.contains("peluche") || n.contains("mueble")) return "peluche";
        if (n.contains("ruleta") || n.contains("tirada")) return "ruleta";
        if (n.contains("bloques de terreno") || n.contains("bloques de claim") || n.contains("bloques de proteccion")
                || n.contains("claimblocks") || n.contains("claim blocks")) return "casa";
        if (n.contains("/fly") || n.contains("vuelo")) return "fly";
        if (n.contains("hueco") && n.contains("crianza")) return "huecos";
        if (n.contains("pokebuilder") || n.matches(".*\\btokens?\\b.*") || n.contains("competitivo")) return "competitivo";
        return "-";
    }

    /** Lower case, no accents, no colour codes (§x / &x), single spaces. */
    static String limpia(String s) {
        if (s == null) return "";
        String t = s.replaceAll("(?i)[§&][0-9a-fk-orx]", "");
        t = Normalizer.normalize(t, Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }
}
