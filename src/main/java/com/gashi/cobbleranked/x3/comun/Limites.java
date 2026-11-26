package com.gashi.cobbleranked.x3.comun;

/**
 * Per-family limits and deadlines (§5b.1 and §5b.5), written in the family's row of CONTRATO-X3.md. Both sides build
 * the same record, so the mod gives up a visit at the same moment the server falls back to the chest.
 *
 * @param maxPartes       parts of one snapshot (today: 8 Cosméticos, 16 Ruleta and /shop)
 * @param maxParte        characters of one part
 * @param plazoAbrirMs    the mod must confirm the screen opened within this time from the opening order
 * @param plazoFotoMs     the whole snapshot must be confirmed within this time from the opening order (/shop: 5 s)
 * @param rafaga          orders a player may send at once (token bucket size)
 * @param recargaMs       one token comes back every this many ms
 * @param vidaVisitaMs    a visit expires this long after its last snapshot request (/shop: 10 min)
 * @param vidaCotizacionMs a quote expires this long after it was made
 * @param esperaResultadoMs without an answer to a paying order in this time, the mod asks its state (never repeats it)
 */
public record Limites(int maxPartes, int maxParte, long plazoAbrirMs, long plazoFotoMs, int rafaga, long recargaMs,
                      long vidaVisitaMs, long vidaCotizacionMs, long esperaResultadoMs) {
    public Limites {
        // a part may take 4 bytes per char in UTF-8 and a channel message ≤ 1 MiB (Codex r3-10)
        if (maxPartes < 1 || maxPartes > 64 || maxParte < 256 || maxParte > 260_000 || plazoAbrirMs < 500 || plazoFotoMs < plazoAbrirMs || rafaga < 1
                || recargaMs < 1 || vidaVisitaMs < 60_000 /* r9-6: renewals need room */ || vidaCotizacionMs < 1_000 || esperaResultadoMs < 1_000) throw new IllegalArgumentException("limites");
    }

    /** Defaults of CONTRATO-X3.md §5 for a new family. */
    public static Limites porDefecto() {
        return new Limites(16, 100_000, 3_000, 5_000, 10, 200, 10 * 60_000L, 2 * 60_000L, 5_000);
    }

    /** The most characters one snapshot may carry. */
    public long maxCaracteres() {
        return (long) maxPartes * maxParte;
    }
}
