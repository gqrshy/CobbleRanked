package com.gashi.cobbleranked.presentation.fancymenu;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * Screen-set version check (Felix 16-10). A client WITH FancyMenu but with the screens of an older launcher must get
 * the chest menu instead of a screen it lacks (or an old copy whose buttons this plugin no longer understands).
 * <p>
 * Every full build of menus-fancymenu (genera.js) numbers the screen set and writes, for each screen, the version in
 * which it last changed: {@code config/sc-menus/pantallas-version.txt} on every server («version N», then
 * «screen_id N»). On join SCMenus asks the client and tags the player {@code sc_pantallas_<N>} with the number it
 * answers (old launchers never answer: no tag = version 0). Call {@link #ok} wherever the plugin decides «FancyMenu
 * screen or chest menu», with the ids of the screens it is about to use: an exact id, or a prefix ending in '_'
 * ({@code "sc_bingo_"} = every screen of the family).
 * <p>
 * Bukkit: {@code PantallasVersion.ok(player.getScoreboardTags(), "sc_bingo_")}. Fabric (Mojang names):
 * {@code PantallasVersion.ok(player.getTags(), ...)}; Yarn: {@code player.getCommandTags()}.
 * No table on this server = no check at all (every FancyMenu client passes). A screen the table does not list = never (the
 * client cannot have it). The file is re-read when it changes. Same copy in every plugin that opens FancyMenu screens
 * (template: E:/RESOURCE-MC/menus-fancymenu/plantillas-java/PantallasVersion.java).
 */
public final class PantallasVersion {
    public static final String ETIQUETA = "sc_pantallas_";
    private static final File FICHERO = new File("config/sc-menus/pantallas-version.txt");

    private static volatile Map<String, Integer> tabla = null; // null = no table on this server
    private static volatile long leidoMtime = -1, mirado = 0;

    private PantallasVersion() {}

    /** True when the client's screen set has every screen named (exact ids, or prefixes ending in '_'). */
    public static boolean ok(Collection<String> etiquetas, String... pantallas) {
        return version(etiquetas) >= necesaria(pantallas);
    }

    /** Version the client reported this session (from the player's tags); 0 = it never answered. */
    public static int version(Collection<String> etiquetas) {
        int v = 0;
        if (etiquetas == null) return 0;
        for (String t : etiquetas) {
            if (t == null || !t.startsWith(ETIQUETA)) continue;
            try {
                v = Math.max(v, Integer.parseInt(t.substring(ETIQUETA.length())));
            } catch (NumberFormatException ignored) {
                // not ours
            }
        }
        return v;
    }

    /** Highest version the named screens need; Integer.MAX_VALUE when one of them is not in the set at all. */
    public static int necesaria(String... pantallas) {
        Map<String, Integer> t = tabla();
        if (t == null) return 0; // no table on this server yet: nothing is gated
        int max = 1;
        for (String p : pantallas) {
            if (p == null || p.isEmpty()) continue;
            boolean prefijo = p.endsWith("_"), visto = false;
            if (prefijo) {
                for (Map.Entry<String, Integer> e : t.entrySet()) {
                    if (e.getKey().startsWith(p)) {
                        visto = true;
                        max = Math.max(max, e.getValue());
                    }
                }
            } else {
                Integer v = t.get(p);
                if (v != null) {
                    visto = true;
                    max = Math.max(max, v);
                }
            }
            if (!visto) return Integer.MAX_VALUE;
        }
        return max;
    }

    private static Map<String, Integer> tabla() {
        long ahora = System.currentTimeMillis();
        if (ahora - mirado < 5_000) return tabla;
        mirado = ahora;
        long mt = FICHERO.isFile() ? FICHERO.lastModified() : 0;
        if (mt == leidoMtime) return tabla;
        Map<String, Integer> t = null;
        try {
            if (mt > 0) {
                t = new HashMap<>();
                for (String l : Files.readAllLines(FICHERO.toPath(), StandardCharsets.UTF_8)) {
                    if (l.isBlank() || l.startsWith("#")) continue;
                    String[] p = l.trim().split("\\s+");
                    if (p.length != 2 || p[0].equals("version")) continue;
                    try {
                        t.put(p[0], Integer.parseInt(p[1]));
                    } catch (NumberFormatException ignored) {
                        // bad line: skipped
                    }
                }
            }
        } catch (Exception e) {
            return tabla; // half-written file: keep the previous table, retry later
        }
        tabla = t;
        leidoMtime = mt;
        return t;
    }
}
