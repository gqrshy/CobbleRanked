package com.gashi.cobbleranked.presentation.fancymenu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** PokéNav v3 shop of the ranked combat effects: the pure texts of {@link TiendaV3} and the strict {@link EnvioV3}. */
class TiendaV3Test {

    private static TiendaV3.Estado e(int precio, int saldo, boolean tiene, boolean puesto, boolean seVende, boolean abierta) {
        return new TiendaV3.Estado("rayo_azul", "Rayo azul", "Un rayo cae sobre el rival", precio, saldo, tiene, puesto,
            seVende, abierta, 2);
    }

    @Test
    void tarjetaComprable() {
        Tienda3.Tarjeta t = TiendaV3.tarjeta(e(300, 1000, false, false, true, true));
        assertEquals(Tienda3.Estado.OK, t.est);
        assertEquals("Comprar", t.bt);
        assertEquals("/ranked menu t3 comprar rayo_azul", t.cmd);
        assertEquals("300 SCC", t.pre);
        assertEquals("Un rayo cae sobre el rival", t.lim);
        assertEquals("Rayo azul", t.n1);
    }

    @Test
    void estadosEnElOrdenDeHoy() {
        // equipped wins over everything, then owned
        Tienda3.Tarjeta puesto = TiendaV3.tarjeta(e(300, 0, true, true, false, false));
        assertEquals(Tienda3.Estado.HECHO, puesto.est);
        assertEquals("Quitar", puesto.bt);
        assertEquals("/ranked menu t3 quitar 2", puesto.cmd);
        assertEquals("Comprado", puesto.pre);
        Tienda3.Tarjeta tiene = TiendaV3.tarjeta(e(300, 0, true, false, false, false));
        assertEquals("Equipar", tiene.bt);
        assertEquals("/ranked menu t3 equipar rayo_azul", tiene.cmd);
        // a free effect is everybody's
        assertEquals("Gratis", TiendaV3.tarjeta(e(0, 0, true, false, true, true)).pre);
        // no longer sold, then the SCC bridge down, then the balance
        Tienda3.Tarjeta retirado = TiendaV3.tarjeta(e(300, 999, false, false, false, false));
        assertEquals(Tienda3.Estado.BLOQ, retirado.est);
        assertEquals("Retirado", retirado.bt);
        assertNull(retirado.cmd);
        Tienda3.Tarjeta cerrada = TiendaV3.tarjeta(e(300, 999, false, false, true, false));
        assertEquals(Tienda3.Estado.BLOQ, cerrada.est);
        assertEquals("No disponible", cerrada.bt);
        assertNull(cerrada.cmd);
        Tienda3.Tarjeta sinSaldo = TiendaV3.tarjeta(e(300, 299, false, false, true, true));
        assertEquals(Tienda3.Estado.FALTA, sinSaldo.est);
        assertEquals("Sin SCC", sinSaldo.bt);
        assertNull(sinSaldo.cmd);
        // an unknown balance does not block, as today («sinsaldo» only with saldo in 0 until price)
        assertEquals(Tienda3.Estado.OK, TiendaV3.tarjeta(e(300, -1, false, false, true, true)).est);
        // no description: no line
        assertNull(TiendaV3.tarjeta(new TiendaV3.Estado("x", "X", " ", 1, 1, false, false, true, true, 0)).lim);
    }

    @Test
    void comprableEsLaReglaDeLaTarjetaDeHoy() {
        assertTrue(e(300, 300, false, false, true, true).comprable());
        assertTrue(e(300, -1, false, false, true, true).comprable());
        assertFalse(e(300, 299, false, false, true, true).comprable());
        assertFalse(e(300, 999, true, false, true, true).comprable());
        assertFalse(e(300, 999, false, true, true, true).comprable());
        assertFalse(e(300, 999, false, false, false, true).comprable());
        assertFalse(e(300, 999, false, false, true, false).comprable());
    }

    @Test
    void revisaRepartoDeLasLineasDeHoy() {
        Tienda3.Revisa r = TiendaV3.revisa("Rayo azul", 300, 1000, "abc234defghj");
        assertEquals("Revisa tu compra", r.titulo);
        assertEquals("Rayo azul", r.nombre);                    // «Rayo azul · 300 SCC»
        assertEquals("300 SCC", r.precio);
        assertEquals("300 SCC", r.total);
        assertEquals("Te quedarán 700 SCC", r.saldo);           // «Saldo después: 700 SCC»
        assertTrue(r.saldoOk);
        assertEquals("Se equipa nada más comprarlo", r.nota);
        assertEquals("/ranked menu cosmeticos pagar abc234defghj", r.okCmd);
        assertEquals("/ranked menu t3 volver", r.noCmd);
    }

    @Test
    void revisaSaldoCortoNoLlevaComandoYSaldoDesconocidoSi() {
        Tienda3.Revisa corto = TiendaV3.revisa("Rayo azul", 300, 100, "vale");
        assertFalse(corto.saldoOk);
        assertEquals("Te faltan 200 SCC", corto.saldo);         // today's second line, same words
        assertNull(corto.okCmd);
        // today a quote with the bridge not answering can still be confirmed: «Saldo: no disponible»
        Tienda3.Revisa sinDato = TiendaV3.revisa("Rayo azul", 300, -1, "vale");
        assertTrue(sinDato.saldoOk);
        assertEquals("Saldo: no disponible", sinDato.saldo);
        assertEquals("/ranked menu cosmeticos pagar vale", sinDato.okCmd);
        // exactly enough
        assertEquals("Te quedarán 0 SCC", TiendaV3.revisa("x", 300, 300, "v").saldo);
    }

    @Test
    void pestanasQueCabenYCategoria() {
        List<Tienda3.Boton> p = TiendaV3.pestanas(2);
        assertEquals(4, p.size());
        assertTrue(p.get(2).marcado());
        assertFalse(p.get(0).marcado());
        assertEquals("/ranked menu t3 3 1", p.get(3).cmd());
        assertEquals(TiendaV3.PESTANAS.length, TiendaV3.MOMENTOS.length);
        // the chips of the template are 52 px wide at 0.8: 55 units of the regular font
        for (String t : TiendaV3.PESTANAS) assertTrue(Tienda3.ancho(t, false) <= 55, t + " " + Tienda3.ancho(t, false));
        assertEquals(3, TiendaV3.categoria("3"));
        assertEquals(0, TiendaV3.categoria("4"));
        assertEquals(0, TiendaV3.categoria("ko"));
        assertEquals(0, TiendaV3.categoria(null));
        assertEquals("Efectos al transformar · 8 efectos", TiendaV3.sub(2, 8));
        assertEquals("Efectos al debilitar · 1 efecto", TiendaV3.sub(0, 1));
        assertEquals("Efectos al debilitar · 0 efectos", TiendaV3.sub(9, 0));
    }

    @Test
    void todoComandoDeListaVaBajoT3YCabe() {
        String largo = "x".repeat(80); // Fm.id: at most 80
        List<String> cmds = new ArrayList<>();
        cmds.add(TiendaV3.tarjeta(new TiendaV3.Estado(largo, "N", "", 1, 9, false, false, true, true, 3)).cmd);
        cmds.add(TiendaV3.tarjeta(new TiendaV3.Estado(largo, "N", "", 1, 9, true, false, true, true, 3)).cmd);
        cmds.add(TiendaV3.tarjeta(new TiendaV3.Estado(largo, "N", "", 1, 9, true, true, true, true, 3)).cmd);
        for (Tienda3.Boton b : TiendaV3.pestanas(0)) cmds.add(b.cmd());
        cmds.add(TiendaV3.revisa("N", 1, 1, "v").noCmd);
        assertEquals(8, cmds.size());
        for (String c : cmds) {
            assertTrue(c.startsWith(TiendaV3.BASE + " "), c);
            assertTrue(c.length() <= Tienda3.CMD_MAX, c);
        }
        // the only command of today a v3 screen sends: the payment, with the voucher
        assertTrue(TiendaV3.revisa("N", 1, 1, "v").okCmd.startsWith("/ranked menu cosmeticos pagar "));
    }

    @Test
    void aDondeVuelveElResultado() {
        assertTrue(TiendaV3.v3Ahora(true, true, true));
        assertFalse(TiendaV3.v3Ahora(false, true, true));   // quoted on today's path
        assertFalse(TiendaV3.v3Ahora(true, false, true));   // v3 turned off meanwhile
        assertTrue(TiendaV3.v3Ahora(false, true, false));   // a client with only the v3 screens
        assertFalse(TiendaV3.v3Ahora(true, false, false));
    }

    // ------------------------------------------------------------------ the real helper (§6.5)

    @Test
    void elAyudanteRealNoTocaLosValores() {
        List<String> cmds = new ArrayList<>();
        Tienda3.Envio en = new EnvioV3(c -> cmds.add(c), new HashMap<>());
        String[] canarios = {"-", "-25 %", "1.500 PokéDólares", "«Comillas» \"dobles\"", "Límite: ñ á é", "Rayo ×16", "dos  espacios"};
        for (String c : canarios) en.ponSiempre("sc_rv_nom", c);
        assertEquals(canarios.length, cmds.size());
        for (int i = 0; i < canarios.length; i++) assertEquals("fmvariable set sc_rv_nom false " + canarios[i], cmds.get(i));
    }

    @Test
    void ponRecuerdaLoEnviadoYPonSiempreNo() {
        List<String> cmds = new ArrayList<>();
        Map<String, String> cache = new HashMap<>();
        Tienda3.Envio en = new EnvioV3(c -> cmds.add(c), cache);
        en.pon("sc_rkc3_k0_n1", "Rayo");
        en.pon("sc_rkc3_k0_n1", "Rayo");
        assertEquals(1, cmds.size());
        assertFalse(en.cambia("sc_rkc3_k0_n1", "Rayo"));
        assertTrue(en.cambia("sc_rkc3_k0_n1", "Otro"));
        en.ponSiempre("sc_rv_nom", "Rayo");
        en.ponSiempre("sc_rv_nom", "Rayo");
        assertEquals(3, cmds.size());
        assertFalse(cache.containsKey("sc_rv_nom"));
    }

    @Test
    void unEnvioQueFallaSeLanzaYNoSeRecuerda() {
        Map<String, String> cache = new HashMap<>();
        Tienda3.Envio falla = new EnvioV3(c -> false, cache);
        assertThrows(IllegalStateException.class, () -> falla.pon("sc_rkc3_k1_n1", "Rayo"));
        assertThrows(IllegalStateException.class, () -> falla.ponSiempre("sc_rv_nom", "Rayo"));
        assertTrue(cache.isEmpty());
        List<String> cmds = new ArrayList<>();
        new EnvioV3(c -> cmds.add(c), cache).pon("sc_rkc3_k1_n1", "Rayo");
        assertEquals(1, cmds.size());
    }

    @Test
    void dialogoEnteroPorElAyudanteReal() {
        List<String> cmds = new ArrayList<>();
        Tienda3.revisa(new EnvioV3(c -> cmds.add(c), new HashMap<>()), TiendaV3.revisa("Rayo azul", 300, 1000, "abc234"));
        assertEquals("fmvariable set sc_rv_listo false 0", cmds.get(0));
        assertEquals("fmvariable set sc_rv_ok_cmd false -", cmds.get(1));
        assertEquals("fmvariable set sc_rv_ok_cmd false /ranked menu cosmeticos pagar abc234", cmds.get(cmds.size() - 3));
        assertFalse(cmds.get(cmds.size() - 2).endsWith(" 0"));
        assertEquals("openguiscreen sc_revisa @s", cmds.get(cmds.size() - 1));
        assertTrue(cmds.contains("fmvariable set sc_rv_tot false 300 SCC"));
    }

    @Test
    void dialogoSinSaldoSeAbreSinComandoDePago() {
        List<String> cmds = new ArrayList<>();
        Tienda3.revisa(new EnvioV3(c -> cmds.add(c), new HashMap<>()), TiendaV3.revisa("Rayo azul", 300, 100, "abc234"));
        for (String c : cmds) assertFalse(c.contains("abc234"), c);
        assertTrue(cmds.contains("fmvariable set sc_rv_saldo false Te faltan 200 SCC"));
        assertEquals("openguiscreen sc_revisa @s", cmds.get(cmds.size() - 1));
    }

    @Test
    void elPagoNoAdelantaLaNavegacionEnElMixin() {
        // Codex r3 #1: the payment command is left to the payment itself (silent repeats drop nothing)
        assertTrue(TiendaV3.esPago("ranked menu cosmeticos pagar abc234"));
        assertTrue(TiendaV3.esPago("/Ranked  MENU cosmeticos PAGAR abc234"));
        assertTrue(TiendaV3.esPago(TiendaV3.PAGAR.trim() + " x"));
        assertFalse(TiendaV3.esPago("ranked menu cosmeticos comprar rayo_azul"));
        assertFalse(TiendaV3.esPago("ranked menu t3 comprar rayo_azul"));
        assertFalse(TiendaV3.esPago("futbol tienda pagar abc234"));
        assertFalse(TiendaV3.esPago("ranked menu cosmeticos"));
        assertFalse(TiendaV3.esPago(""));
        assertFalse(TiendaV3.esPago(null));
    }

    @Test
    void sinPantallasDeHoyElPagoSiempreLlegaAlValidador() {
        // Codex r3 #2: switch off, client with only the v3 screens, spent voucher: the payment check answers, no chest
        List<String> pago = List.of("cosmeticos", "pagar", "abc234");
        assertTrue(TiendaV3.atiendeSinHoy(false, true, pago));
        assertTrue(TiendaV3.atiendeSinHoy(true, true, pago));
        assertTrue(TiendaV3.atiendeSinHoy(false, true, List.of("cosmeticos", "pagar")));
        // a client without the v3 screens gets the chest, as before 2.2.0
        assertFalse(TiendaV3.atiendeSinHoy(false, false, pago));
        // entry and t3 commands only while v3 is on
        assertFalse(TiendaV3.atiendeSinHoy(false, true, List.of("cosmeticos")));
        assertFalse(TiendaV3.atiendeSinHoy(false, true, List.of("t3", "comprar", "rayo_azul")));
        assertTrue(TiendaV3.atiendeSinHoy(true, true, List.of("cosmeticos")));
        assertTrue(TiendaV3.atiendeSinHoy(true, true, List.of("t3")));
        // anything else is never answered here
        assertFalse(TiendaV3.atiendeSinHoy(true, true, List.of("cosmeticos", "comprar", "rayo_azul")));
        assertFalse(TiendaV3.atiendeSinHoy(true, true, List.of("cola", "casual")));
        assertFalse(TiendaV3.atiendeSinHoy(true, true, List.of()));
    }

    @Test
    void pagoSinPermisoRecibeVentanaDeError() {
        // Codex r4: USE lost between the quote and the payment: the payment gets sc_aviso, nothing else changes
        assertTrue(TiendaV3.avisaSinPermiso(List.of("cosmeticos", "pagar", "abc234")));
        assertTrue(TiendaV3.avisaSinPermiso(List.of("cosmeticos", "pagar")));
        assertFalse(TiendaV3.avisaSinPermiso(List.of("cosmeticos")));
        assertFalse(TiendaV3.avisaSinPermiso(List.of("t3", "comprar", "rayo_azul")));
        assertFalse(TiendaV3.avisaSinPermiso(List.of()));
        assertEquals(List.of("No puedes usar esta tienda.", "No se te ha cobrado nada."), TiendaV3.SIN_PERMISO);
    }

    @Test
    void elAvisoDeUnPagoSoloCedeAntePasosDeRanked() {
        // Codex r5: another plugin's silent command came in while the payment's notice was read: it still goes out
        assertTrue(TiendaV3.publica(true, false, true));
        assertTrue(TiendaV3.publica(true, true, true));
        // a newer screen of Ranked itself (list, quote, notice) wins over the old notice
        assertFalse(TiendaV3.publica(true, false, false));
        // lists keep yielding to any command (Codex r2 #4)
        assertFalse(TiendaV3.publica(false, false, true));
        assertTrue(TiendaV3.publica(false, true, true));
        assertFalse(TiendaV3.publica(false, false, false));
    }
}
