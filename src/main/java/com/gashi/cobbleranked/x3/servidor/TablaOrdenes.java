package com.gashi.cobbleranked.x3.servidor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * §5b.2: every order a published mod can still send for a family gets an answer, the chest or a notice, never a
 * FancyMenu screen that no longer exists. One table per family, written with its stage («orden antigua → qué responde
 * ahora»); {@link #comprueba} fails when a known order has no row, so a migration cannot forget one.
 */
public final class TablaOrdenes {
    public enum Tipo { COFRE, AVISO }

    public record Respuesta(Tipo tipo, String dato) {}

    private final Map<Pattern, Respuesta> filas = new LinkedHashMap<>();

    /** {@code patron}: the whole old order (without slash) as a regex, e.g. {@code shop menu t3 fm}. */
    public TablaOrdenes fila(String patron, Tipo tipo, String dato) {
        if (tipo == null || dato == null || dato.isBlank()) throw new IllegalArgumentException("fila sin tipo o dato: " + patron); // r10-3
        filas.put(Pattern.compile(patron), new Respuesta(tipo, dato));
        return this;
    }

    /** The answer for an old order, or null when the table does not know it. */
    public Respuesta responde(String orden) {
        if (orden == null) return null;
        for (Map.Entry<Pattern, Respuesta> f : filas.entrySet()) if (f.getKey().matcher(orden).matches()) return f.getValue();
        return null;
    }

    /** Throws listing every order of {@code conocidas} (the sends of each published mod) without an answer. */
    public void comprueba(List<String> conocidas) {
        List<String> faltan = new ArrayList<>();
        for (String o : conocidas) if (responde(o) == null) faltan.add(o);
        if (!faltan.isEmpty()) throw new IllegalStateException("órdenes antiguas sin respuesta: " + faltan);
    }
}
