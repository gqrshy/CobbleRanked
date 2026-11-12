package com.gashi.cobbleranked.presentation.fancymenu;

import java.util.ArrayList;
import java.util.List;

/**
 * PokéNav v3 shop of the ranked combat effects (2.2.0, PLAN-TECNICO §9.6 «Lote B5»): what the template screen
 * {@code sc_t3_ranked} and the single review dialog {@code sc_revisa} show for one effect. Pure texts, no Minecraft:
 * {@code RankedExtra} reads the shop and the player and calls these; every check, the voucher and the purchase stay
 * where they were.
 */
final class TiendaV3 {

    static final String PANTALLA = "sc_t3_ranked";
    static final String PREFIJO = "sc_rkc3";
    /** Every button of the new screens sends a subcommand under this word (§6.2). */
    static final String BASE = "/ranked menu t3";
    /** Today's payment command; the confirm button of sc_revisa sends it with the voucher of the quote. */
    static final String PAGAR = "/ranked menu cosmeticos pagar ";
    static final Tienda3.Moneda MONEDA = Tienda3.Moneda.SCC;

    /** Width of the name box of a 3×2 card (design sheet b3), GUI units of the bold font. */
    static final int ANCHO_NOMBRE = 102;

    /**
     * The category chips = the moment the effect plays, in today's tab order (ko, victoria, transformacion, entrada).
     * «Al transformar» does not fit a chip (52 px): the chip is shortened and the line under the chips says it whole.
     */
    static final String[] PESTANAS = {"Al debilitar", "Al ganar", "Al transf.", "Al empezar"};
    /** Today's name of each moment ({@code RankedExtra.nombreTrigger}), lower case, for the line under the chips. */
    static final String[] MOMENTOS = {"al debilitar", "al ganar", "al transformar", "al empezar"};

    private TiendaV3() {}

    /**
     * What the shop knows about one effect for one player, read by RankedExtra with today's functions.
     * {@code saldo} &lt; 0 = unknown (the SCC bridge did not answer). {@code tiene}: bought, or free (price 0), as
     * today's card. {@code abierta}: the SCC bridge is up.
     */
    record Estado(String id, String nombre, String descripcion, int precio, int saldo, boolean tiene, boolean puesto,
                  boolean seVende, boolean abierta, int categoria) {

        boolean sinSaldo() {
            return saldo >= 0 && saldo < precio;
        }

        /** Same rule as today's card state «comprar»: can be bought right now. */
        boolean comprable() {
            return !tiene && !puesto && seVende && abierta && !sinSaldo();
        }
    }

    /**
     * The card: today's states ({@code RankedExtra.tienda}), in today's order, in the fields of the template (§6.3).
     * An owned effect is a green button of its own («Equipar», «Quitar») under {@code t3}: not a purchase, so no quote
     * and no dialog. The line under the price is the start of the effect's description.
     */
    static Tienda3.Tarjeta tarjeta(Estado e) {
        Tienda3.Tarjeta t = new Tienda3.Tarjeta().nombre(e.nombre(), ANCHO_NOMBRE);
        t.lim = e.descripcion() == null || e.descripcion().isBlank() ? null : e.descripcion();
        t.pre = e.precio() <= 0 ? "Gratis" : MONEDA.precio(e.precio());
        if (e.puesto()) {
            t.pre = e.precio() <= 0 ? "Gratis" : "Comprado";
            t.est = Tienda3.Estado.HECHO;
            t.bt = "Quitar";
            t.cmd = BASE + " quitar " + e.categoria();
        } else if (e.tiene()) {
            t.pre = e.precio() <= 0 ? "Gratis" : "Comprado";
            t.est = Tienda3.Estado.HECHO;
            t.bt = "Equipar";
            t.cmd = BASE + " equipar " + e.id();
        } else if (!e.seVende()) {
            t.est = Tienda3.Estado.BLOQ;
            t.bt = "Retirado";
        } else if (!e.abierta()) {
            t.est = Tienda3.Estado.BLOQ;
            t.bt = "No disponible";
        } else if (e.sinSaldo()) {
            t.est = Tienda3.Estado.FALTA;
            t.bt = "Sin SCC";
        } else {
            t.est = Tienda3.Estado.OK;
            t.bt = "Comprar";
            t.cmd = BASE + " comprar " + e.id();
        }
        return t;
    }

    /**
     * The dialog for a quote of today. Where each line of today's dialog ({@code sc_ranked_cosmeticos_confirmar})
     * goes: «Nombre · N SCC» → name, price and total; «Saldo después: N SCC» / «Te faltan N SCC» / «Saldo: no
     * disponible» → balance line; «Se equipa nada más comprarlo» → note. Today the quote is issued without looking at
     * the balance: here a balance KNOWN to be short greys the button and sends no payment command (the caller drops
     * that voucher); an unknown balance keeps the button, as today.
     */
    static Tienda3.Revisa revisa(String nombre, int precio, int saldo, String vale) {
        Tienda3.Revisa r = new Tienda3.Revisa();
        r.titulo = "Revisa tu compra";
        r.nombre = nombre;
        r.precio = MONEDA.precio(precio);
        r.total = r.precio;
        r.saldoOk = !(saldo >= 0 && saldo < precio);
        if (saldo < 0) r.saldo = "Saldo: no disponible";
        else if (r.saldoOk) r.saldo = "Te quedarán " + MONEDA.precio(saldo - precio);
        else r.saldo = "Te faltan " + MONEDA.precio(precio - saldo);
        r.nota = "Se equipa nada más comprarlo";
        r.okTexto = "Comprar";
        r.okCmd = r.saldoOk && vale != null ? PAGAR + vale : null;
        r.noCmd = BASE + " volver";
        return r;
    }

    /** The four chips; {@code abierta} is marked. Each opens its first page. */
    static List<Tienda3.Boton> pestanas(int abierta) {
        List<Tienda3.Boton> l = new ArrayList<>();
        for (int j = 0; j < PESTANAS.length; j++) l.add(new Tienda3.Boton(PESTANAS[j], BASE + " " + j + " 1", j == abierta));
        return l;
    }

    /** Category index of a {@code t3 <cat> <page>} command: anything else is the first one. */
    static int categoria(String texto) {
        int n = Tienda3.numero(texto, 0, 0);
        return n < PESTANAS.length ? n : 0;
    }

    /** «Efectos al transformar · 8 efectos» (drawn in grey under the chips). */
    static String sub(int categoria, int n) {
        int c = categoria >= 0 && categoria < MOMENTOS.length ? categoria : 0;
        return "Efectos " + MOMENTOS[c] + " · " + (n == 1 ? "1 efecto" : Tienda3.num(n) + " efectos");
    }

    /**
     * Which path a result belongs to (rules of lots B1-B2). {@code deV3}: the voucher was quoted with {@code t3} (or,
     * without a voucher, the player's last way in was the v3 list). {@code usaV3}: switch on and the client has the
     * v3 screens. {@code tieneHoy}: the client has today's screens. A client that only has the v3 screens has nowhere
     * else to see a result, so it stays on v3 while v3 is on.
     */
    static boolean v3Ahora(boolean deV3, boolean usaV3, boolean tieneHoy) {
        return (deV3 || !tieneHoy) && usaV3;
    }

    /**
     * Codex r3 #1: {@code ranked menu cosmeticos pagar …} as the client sends it (no leading slash, any case, any
     * spacing). The command mixin does not move the navigation step for it: the payment moves it itself, and only
     * when it answers (a repeated click on a spent voucher is silence and must not drop the pending result).
     */
    static boolean esPago(String comando) {
        if (comando == null) return false;
        String[] t = comando.trim().split("\\s+");
        return t.length >= 4 && t[0].replaceFirst("^/", "").equalsIgnoreCase("ranked") && t[1].equalsIgnoreCase("menu")
            && t[2].equalsIgnoreCase("cosmeticos") && t[3].equalsIgnoreCase("pagar");
    }

    /**
     * {@code /ranked menu …} from a client without today's screens (RankedExtra.soloV3): true when this mod answers it
     * on the v3 path, false when the caller opens the chest as before 2.2.0. {@code a}: the arguments, lower case.
     * {@code usaV3}: switch on and the v3 screens. {@code pantallasV3}: the client has the v3 screens, whatever the
     * switch says. Codex r3 #2: a payment from a client with the v3 screens always reaches the payment check (which
     * stays silent for a spent voucher, or answers), even with no voucher and the switch off: a chest would cover the
     * result on screen. Entry and {@code t3} commands only while v3 is on.
     */
    static boolean atiendeSinHoy(boolean usaV3, boolean pantallasV3, List<String> a) {
        String a0 = a.isEmpty() ? null : a.get(0);
        String a1 = a.size() > 1 ? a.get(1) : null;
        if ("cosmeticos".equals(a0) && "pagar".equals(a1)) return pantallasV3 || usaV3;
        return usaV3 && ("t3".equals(a0) || ("cosmeticos".equals(a0) && a.size() == 1));
    }

    /**
     * Codex r5: whether a publication still goes out when its read ends. {@code mismoPaso}: no step of any kind came
     * in meanwhile (Ranked's own, or any other command of the player: the mixin). {@code mismoPasoPropio}: no newer
     * step of Ranked's own. A list yields to any step (a command of another plugin may have opened its own screen,
     * Codex r2 #4). The notice that answers a payment ({@code pago}) waits on «Comprando…», so it yields only to a
     * newer screen of this shop: a command that ended in silence elsewhere must not leave the dialog hanging.
     */
    static boolean publica(boolean pago, boolean mismoPaso, boolean mismoPasoPropio) {
        return pago ? mismoPasoPropio : mismoPaso;
    }

    /** Notice for a v3 payment refused by permission (Codex r4): nothing was charged, the voucher is left alone. */
    static final List<String> SIN_PERMISO = List.of("No puedes usar esta tienda.", "No se te ha cobrado nada.");

    /**
     * Codex r4: a command that {@link #atiendeSinHoy} let through, from a player without the USE permission (lost
     * between the quote and the payment). True for a payment: sc_revisa is on «Comprando…» and only a window ends it,
     * so it gets {@link #SIN_PERMISO} in sc_aviso and nothing is bought. Any other command: false, the caller answers
     * as before 2.2.0 (chat line, or the chest).
     */
    static boolean avisaSinPermiso(List<String> a) {
        return a.size() > 1 && "cosmeticos".equals(a.get(0)) && "pagar".equals(a.get(1));
    }
}
