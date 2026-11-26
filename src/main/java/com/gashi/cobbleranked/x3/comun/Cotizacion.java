package com.gashi.cobbleranked.x3.comun;

import java.util.List;
import java.util.UUID;

/**
 * A quote (§5b.6): what the player is shown and accepts, bound to player, family, visit, product, content fingerprint,
 * quantity, currency and exact price, with a one-use voucher. The mod echoes {@link #sello()} when it pays, so the
 * server charges only the very quote that was on screen; the plugin's own checks run again at pay time on top.
 * Message {@code cot}: {@code <conn>.<visit>.<request>|<voucher>|<product>|<fingerprint>|<quantity>|<currency>|<price>|<seal>};
 * {@code request} = the hex8 id the mod put in its {@code cotiza}: a late quote of an older request is dropped (r1-9).
 */
public record Cotizacion(UUID jugador, String familia, String visita, String producto, String huella, int cantidad,
                         String moneda, String precio, String vale, long caduca) {
    public Cotizacion {
        if (jugador == null || !X3.es(X3.FAMILIA, familia) || !X3.es(X3.HEX8, visita) || !X3.es(X3.PRODUCTO, producto)
                || !X3.es(X3.HEX16, huella) || cantidad < 1 || cantidad > 999_999 || !X3.es(X3.MONEDA, moneda)
                || !X3.es(X3.DECIMAL, precio) || !X3.es(X3.HEX16, vale)) throw new IllegalArgumentException("cotizacion");
    }

    /** sha8 of every field that is charged: a quote with any other field has another seal. */
    public String sello() {
        return X3.sha8(String.join("|", familia, jugador.toString(), visita, producto, huella, String.valueOf(cantidad), moneda, precio, vale,
                String.valueOf(caduca))); // the deadline is sealed too (r10-4)
    }

    public String mensaje(String conexion, String peticion) {
        return conexion + "." + visita + "." + peticion + "|" + vale + "|" + producto + "|" + huella + "|" + cantidad + "|" + moneda + "|" + precio + "|" + sello();
    }

    /** What the mod knows of a quote it received (it does not know the deadline). */
    public record Vista(String visita, String vale, String producto, String huella, int cantidad, String moneda, String precio, String sello) {}

    /** The {@code cot} message for this connection, visit and request, validated field by field, or null. */
    public static Vista lee(String valor, String conexion, String visita, String peticion) {
        List<String> c = X3.campos(valor, '|', 8);
        if (c == null || c.size() != 8 || !c.get(0).equals(conexion + "." + visita + "." + peticion)) return null;
        if (!X3.es(X3.HEX16, c.get(1)) || !X3.es(X3.PRODUCTO, c.get(2)) || !X3.es(X3.HEX16, c.get(3)) || !X3.es(X3.ENTERO, c.get(4))
                || !X3.es(X3.MONEDA, c.get(5)) || !X3.es(X3.DECIMAL, c.get(6)) || !X3.es(X3.HEX8, c.get(7))) return null;
        int n = Integer.parseInt(c.get(4));
        if (n < 1 || n > 999_999) return null;
        return new Vista(visita, c.get(1), c.get(2), c.get(3), n, c.get(5), c.get(6), c.get(7));
    }
}
