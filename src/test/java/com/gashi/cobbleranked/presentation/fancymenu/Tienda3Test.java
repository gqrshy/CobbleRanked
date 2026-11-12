package com.gashi.cobbleranked.presentation.fancymenu;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** Runs in plantillas-java/ (prueba.sh) and in every plugin that copies Tienda3. */
class Tienda3Test {

    /** Records what was written, in order; can fail on the k-th write (1-based) to cut a publication. */
    static class Doble implements Tienda3.Envio {
        final Map<String, String> vars = new LinkedHashMap<>();
        final List<String> escrituras = new ArrayList<>();
        final List<String> abiertas = new ArrayList<>();
        int fallaEn = -1;
        boolean fallaSiempreDesde;
        int n;

        @Override
        public void pon(String var, String valor) {
            ponSiempre(var, valor);
        }

        @Override
        public void ponSiempre(String var, String valor) {
            n++;
            if (n == fallaEn || (fallaSiempreDesde && fallaEn > 0 && n >= fallaEn)) throw new IllegalStateException("corte " + n);
            assertTrue(valor != null && !valor.isEmpty(), var + " salió vacío");
            escrituras.add(var);
            vars.put(var, valor);
        }

        @Override
        public void abre(String pantalla) {
            abiertas.add(pantalla);
        }
    }

    // ------------------------------------------------------------------ pages

    @Test
    void interruptorApagadoSalvoQueElFicheroLoDiga() throws Exception {
        assertTrue(Tienda3.Interruptor.lee(List.of("otra: 1", "tienda3:", "  activa: true")));
        assertTrue(Tienda3.Interruptor.lee(List.of("tienda3:", "  # nota", "  otra: x", "  activa: true  # solo Pruebas")));
        assertFalse(Tienda3.Interruptor.lee(List.of("tienda3:", "  activa: false")));
        assertFalse(Tienda3.Interruptor.lee(List.of("tienda3:", "  activa: verdadero")));
        assertFalse(Tienda3.Interruptor.lee(List.of("activa: true")));
        assertFalse(Tienda3.Interruptor.lee(List.of("otra:", "  activa: true", "tienda3:", "  x: 1")));
        assertFalse(Tienda3.Interruptor.lee(List.of("tienda3:", "otra:", "  activa: true")));
        assertFalse(Tienda3.Interruptor.lee(List.of("#tienda3:", "#  activa: true")));
        assertFalse(Tienda3.Interruptor.lee(List.of()));
        java.io.File f = java.io.File.createTempFile("tienda3", ".yml");
        try {
            assertTrue(f.delete());
            assertFalse(new Tienda3.Interruptor(f).activa(), "sin fichero = apagado");
            java.nio.file.Files.writeString(f.toPath(), "tienda3:\n  activa: true\n");
            assertTrue(new Tienda3.Interruptor(f).activa());
        } finally {
            f.delete();
        }
    }

    @Test
    void monedaUnNombrePorMoneda() {
        assertEquals("1.250 puntos de raid", Tienda3.Moneda.RAID.precio(1250));
        assertEquals("1.250 pts", Tienda3.Moneda.RAID.precio(1250, 40));
        assertEquals("12.500 ₽", Tienda3.Moneda.POKEDOLARES.precio(12500, 40));
        assertEquals("12.500 PokéDólares", Tienda3.Moneda.POKEDOLARES.precio(12500, 400));
        assertEquals("840 BP", Tienda3.Moneda.BP.precio(840, 10));
        for (Tienda3.Moneda m : Tienda3.Moneda.values()) assertFalse(m.nombre.toLowerCase().contains("dólares") && !m.nombre.equals("PokéDólares"));
    }

    @Test
    void paginaBordes() {
        assertEquals(new Tienda3.Pagina(1, 1, 0, 0), Tienda3.pagina(0, 6, 1));
        assertEquals(new Tienda3.Pagina(1, 1, 0, 6), Tienda3.pagina(6, 6, 1));
        assertEquals(new Tienda3.Pagina(2, 2, 6, 7), Tienda3.pagina(7, 6, 2));
        assertEquals(new Tienda3.Pagina(2, 2, 6, 7), Tienda3.pagina(7, 6, 99));
        assertEquals(new Tienda3.Pagina(1, 2, 0, 6), Tienda3.pagina(7, 6, 0));
        assertEquals(new Tienda3.Pagina(1, 2, 0, 6), Tienda3.pagina(7, 6, -3));
        assertEquals(new Tienda3.Pagina(4, 4, 18, 20), Tienda3.pagina(20, 6, 4));
        assertEquals(new Tienda3.Pagina(1, 1, 0, 0), Tienda3.pagina(-5, 0, 1));
    }

    @Test
    void paginaBase0YBase1() {
        Tienda3.Pagina p = Tienda3.pagina(20, 6, 3);
        assertEquals(3, p.pagina());
        assertEquals(2, p.base0());
        assertEquals(12, p.desde());
        assertEquals(18, p.hasta());
    }

    @Test
    void numeroRaroEsUno() {
        assertEquals(1, Tienda3.numero(null));
        assertEquals(1, Tienda3.numero(""));
        assertEquals(1, Tienda3.numero("abc"));
        assertEquals(1, Tienda3.numero("-2"));
        assertEquals(1, Tienda3.numero("0"));
        assertEquals(1, Tienda3.numero("2.5"));
        assertEquals(1, Tienda3.numero("99999999999999"));
        assertEquals(7, Tienda3.numero(" 7 "));
        assertEquals(0, Tienda3.numero("x", 0, 0));
        assertEquals(3, Tienda3.numero("3", 0, 0));
    }

    @Test
    void ventanaDeCategorias() {
        assertEquals(0, Tienda3.ventana(8, 8, 5));
        assertEquals(0, Tienda3.ventana(3, 8, 2));
        assertEquals(11, Tienda3.ventana(19, 8, 99));
        assertEquals(0, Tienda3.ventana(19, 8, -1));
        assertEquals(4, Tienda3.ventana(19, 8, 4));
        // the open category is always inside the window
        for (int abierta = 0; abierta < 19; abierta++)
            for (int desde = 0; desde < 19; desde++) {
                int d = Tienda3.ventanaCon(19, 8, desde, abierta);
                assertTrue(d >= 0 && d + 8 <= 19, "ventana fuera de la lista");
                assertTrue(abierta >= d && abierta < d + 8, "categoría " + abierta + " fuera de la ventana " + d);
            }
        // every category can be reached from the first window by moving the window
        boolean[] vista = new boolean[19];
        for (int desde = 0; desde <= 19; desde += 8) {
            int d = Tienda3.ventana(19, 8, desde);
            for (int j = d; j < d + 8; j++) vista[j] = true;
        }
        for (boolean b : vista) assertTrue(b);
    }

    // ------------------------------------------------------------------ texts

    @Test
    void limpiaQuitaLoQueRompe() {
        assertEquals("Master Ball", Tienda3.limpia("§6Master &lBall"));
        assertEquals("Llave", Tienda3.limpia("&#ffaa00Llave"));
        assertEquals("a b c", Tienda3.limpia("a\nb\tc"));
        assertEquals("a b", Tienda3.limpia("  a    b  "));
        assertEquals("ab", Tienda3.limpia("a{b}\\"));
        assertEquals("-25 %", Tienda3.limpia("-25 %"));
        assertEquals("1.500 PokéDólares", Tienda3.limpia("1.500 PokéDólares"));
        assertEquals("Caramelos ×16", Tienda3.limpia("Caramelos ×16"));
        assertEquals("di 'hola'", Tienda3.limpia("di \"hola\""));
    }

    @Test
    void nadaSaleVacioNiComoGuionSuelto() {
        assertEquals("-", Tienda3.limpia(null));
        assertEquals("-", Tienda3.limpia(""));
        assertEquals("-", Tienda3.limpia("   "));
        assertEquals("-", Tienda3.limpia("§a"));
        assertEquals("–", Tienda3.limpia("-"));
        assertEquals("–", Tienda3.limpia(" - "));
        assertEquals("-3", Tienda3.limpia("-3"));
    }

    @Test
    void limpiaRecorta() {
        String t = Tienda3.limpia("x".repeat(500), 20);
        assertEquals(20, t.length());
        assertTrue(t.endsWith("…"));
    }

    @Test
    void cmdValido() {
        assertEquals("/raid menu t3 comprar llave", Tienda3.cmd("/raid menu t3 comprar llave"));
        assertEquals("-", Tienda3.cmd(null));
        assertEquals("-", Tienda3.cmd(""));
        assertEquals("-", Tienda3.cmd("-"));
        assertEquals("-", Tienda3.cmd("/a\nb"));
        assertEquals("-", Tienda3.cmd("/a {b}"));
        assertEquals("-", Tienda3.cmd("/" + "x".repeat(Tienda3.CMD_MAX)));
        assertEquals(Tienda3.CMD_MAX, Tienda3.cmd("/" + "x".repeat(Tienda3.CMD_MAX - 1)).length());
    }

    @Test
    void dosLineasPorPalabras() {
        assertEquals(List.of("Master Ball", "-"), List.of(Tienda3.dosLineas("Master Ball", 102, true)));
        String[] l = Tienda3.dosLineas("Llave de Legendarios Mes", 102, true);
        assertEquals("Llave de", l[0].substring(0, 8));
        assertNotEquals("-", l[1]);
        assertTrue(Tienda3.ancho(l[0], true) <= 102);
        assertTrue(Tienda3.ancho(l[1], true) <= 102);
        // every word survives when it fits in two lines
        assertEquals("Llave de Legendarios Mes", l[0] + " " + l[1]);
        // a single word wider than the box is cut, not lost
        String[] una = Tienda3.dosLineas("Supercalifragilisticoespialidoso", 60, true);
        assertTrue(una[0].endsWith("…"));
        assertTrue(Tienda3.ancho(una[0], true) <= 60);
        assertEquals("-", una[1]);
        // three lines of text: the second is cut with an ellipsis
        String[] largo = Tienda3.dosLineas("Uno dos tres cuatro cinco seis siete ocho nueve diez once", 60, false);
        assertTrue(largo[1].endsWith("…"));
        assertTrue(Tienda3.ancho(largo[1], false) <= 60);
        assertEquals(List.of("-", "-"), List.of(Tienda3.dosLineas(null, 100, true)));
    }

    @Test
    void numEspanol() {
        assertEquals("0", Tienda3.num(0));
        assertEquals("999", Tienda3.num(999));
        assertEquals("1.000", Tienda3.num(1000));
        assertEquals("1.234.567", Tienda3.num(1234567));
        assertEquals("-1.500", Tienda3.num(-1500));
    }

    // ------------------------------------------------------------------ list

    private static Tienda3.Tarjeta tarjeta(String nombre) {
        Tienda3.Tarjeta t = new Tienda3.Tarjeta().nombre(nombre, 102);
        t.obj = "minecraft:stone";
        t.pre = "100 puntos raid";
        t.bt = "Comprar";
        t.cmd = "/raid menu t3 comprar " + nombre.toLowerCase().replace(' ', '_');
        return t;
    }

    @Test
    void listaEscribeTodasLasCasillas() {
        for (Tienda3.Variante v : Tienda3.Variante.values()) {
            Doble d = new Doble();
            Tienda3.lista(d, "sc_xx3", v, new Tienda3.Cabecera(), List.of(tarjeta("Uno"), tarjeta("Dos")));
            for (int k = 0; k < v.porPagina; k++) {
                assertEquals(k < 2 ? "1" : "0", d.vars.get("sc_xx3_k" + k + "_hay"), v + " casilla " + k);
                assertTrue(d.vars.containsKey("sc_xx3_k" + k + "_cmd"));
            }
            assertFalse(d.vars.containsKey("sc_xx3_k" + v.porPagina + "_hay"));
            // empty slots can never send anything
            assertEquals("-", d.vars.get("sc_xx3_k" + (v.porPagina - 1) + "_cmd"));
            assertEquals("-", d.vars.get("sc_xx3_k" + (v.porPagina - 1) + "_ver_cmd"));
            for (int j = 0; j < Tienda3.PESTANAS; j++) assertEquals("-", d.vars.get("sc_xx3_p" + j + "_cmd"));
            assertEquals("1/1", d.vars.get("sc_xx3_pag"));
            assertEquals("-", d.vars.get("sc_xx3_ant_cmd"));
            assertTrue(d.abiertas.isEmpty(), "lista no abre la pantalla");
        }
    }

    @Test
    void listaMismoConjuntoDeVariablesConCualquierContenido() {
        Doble a = new Doble(), b = new Doble();
        Tienda3.Cabecera c = new Tienda3.Cabecera();
        c.sub = "20 productos";
        c.pestanas.add(new Tienda3.Boton("Todos", "/x t3 0 1", true));
        c.propios.add(new Tienda3.Boton("Historial", "/x historial"));
        List<Tienda3.Tarjeta> seis = new ArrayList<>();
        for (int i = 0; i < 6; i++) seis.add(tarjeta("Producto " + i));
        Tienda3.lista(a, "sc_xx3", Tienda3.Variante.REJILLA, c, seis);
        Tienda3.lista(b, "sc_xx3", Tienda3.Variante.REJILLA, new Tienda3.Cabecera(), seis);
        assertEquals(a.vars.keySet(), b.vars.keySet());
        assertEquals("1", a.vars.get("sc_xx3_p0_on"));
        assertEquals("Historial", a.vars.get("sc_xx3_x0_t"));
    }

    @Test
    void listaLimpiaTextosYComandos() {
        Doble d = new Doble();
        Tienda3.Tarjeta t = tarjeta("Uno");
        t.lim = "§cMáx. 3\npor semana";
        t.dto = "-20 %";
        t.cmd = "/x {malo}";
        t.est = null;
        Tienda3.lista(d, "sc_xx3", Tienda3.Variante.REJILLA, new Tienda3.Cabecera(), List.of(t));
        assertEquals("Máx. 3 por semana", d.vars.get("sc_xx3_k0_lim"));
        assertEquals("-20 %", d.vars.get("sc_xx3_k0_dto"));
        assertEquals("-", d.vars.get("sc_xx3_k0_cmd"));
        assertEquals("bloq", d.vars.get("sc_xx3_k0_est"));
        assertEquals("-", d.vars.get("sc_xx3_k0_ant"));
    }

    @Test
    void variantesConSusCampos() {
        Doble f = new Doble();
        Tienda3.Tarjeta t = tarjeta("MT");
        t.pre2 = "5.000 PokéDólares";
        t.cmd2 = "/mts t3 comprar 1 dinero";
        Tienda3.lista(f, "sc_mt3", Tienda3.Variante.FILAS, new Tienda3.Cabecera(), List.of(t));
        assertEquals("5.000 PokéDólares", f.vars.get("sc_mt3_k0_pre2"));
        assertEquals("/mts t3 comprar 1 dinero", f.vars.get("sc_mt3_k0_cmd2"));
        assertEquals("-", f.vars.get("sc_mt3_k5_cmd2"));

        Doble c = new Doble();
        Tienda3.Tarjeta j = tarjeta("Canje");
        j.da = "12 Fragmentos";
        j.tienes = "Tienes 7 de 12";
        j.pct = "58";
        j.recibe = "Megapiedra A";
        j.modo = "Al azar";
        Tienda3.lista(c, "sc_he3", Tienda3.Variante.CANJE, new Tienda3.Cabecera(), List.of(j));
        assertEquals("58", c.vars.get("sc_he3_k0_pct"));
        assertEquals("Al azar", c.vars.get("sc_he3_k0_modo"));
        assertFalse(c.vars.containsKey("sc_he3_k0_pre2"));

        Doble g = new Doble();
        Tienda3.Cabecera cab = new Tienda3.Cabecera();
        cab.grupos.add(new Tienda3.Boton("Criaturas", "/shop t3 cat 0 0", true));
        Tienda3.lista(g, "sc_sh3", Tienda3.Variante.DENSA, cab, List.of());
        assertEquals("Criaturas", g.vars.get("sc_sh3_g0_t"));
        assertEquals("0", g.vars.get("sc_sh3_k11_hay"));
    }

    // ------------------------------------------------------------------ dialog

    private static Tienda3.Revisa revisa(boolean conCantidad, boolean pagable) {
        Tienda3.Revisa r = new Tienda3.Revisa();
        r.obj = "minecraft:tripwire_hook";
        r.nombre = conCantidad ? "Llave Evento ×16" : "Llave Evento";
        r.precio = "336 puntos raid";
        r.descuento = "Oferta: -20 %";
        r.total = "336 puntos raid";
        r.saldo = pagable ? "Te quedarán 2.064 puntos raid" : "Te faltan 160 puntos raid";
        r.saldoOk = pagable;
        r.okCmd = pagable ? "/raid menu pagar 1a2b3c" : null;
        r.noCmd = "/raid menu t3 volver";
        if (conCantidad) {
            r.cantidad = new Tienda3.Cantidad();
            r.cantidad.actual = "16";
            r.cantidad.botones.add(new Tienda3.Boton("x1", "/raid menu t3 comprar llave 1"));
            r.cantidad.botones.add(new Tienda3.Boton("x16", "/raid menu t3 comprar llave 16", true));
        }
        return r;
    }

    @Test
    void revisaCerradoDatosAbierto() {
        Doble d = new Doble();
        Tienda3.revisa(d, revisa(true, true));
        assertEquals("sc_rv_listo", d.escrituras.get(0));
        assertEquals("sc_rv_ok_cmd", d.escrituras.get(1));
        int n = d.escrituras.size();
        assertEquals("sc_rv_ok_cmd", d.escrituras.get(n - 2));
        assertEquals("sc_rv_listo", d.escrituras.get(n - 1));
        assertEquals("/raid menu pagar 1a2b3c", d.vars.get("sc_rv_ok_cmd"));
        assertNotEquals("0", d.vars.get("sc_rv_listo"));
        assertTrue(Long.parseLong(d.vars.get("sc_rv_listo")) >= 1);
        assertEquals("0", d.vars.get("sc_rv_pulsado"));
        assertEquals("1", d.vars.get("sc_rv_ok_on"));
        assertEquals("1", d.vars.get("sc_rv_q"));
        assertEquals("1", d.vars.get("sc_rv_q1_on"));
        assertEquals("-", d.vars.get("sc_rv_q4_cmd"));
        assertEquals(List.of("sc_revisa"), d.abiertas);
    }

    @Test
    void revisaSiempreElMismoConjuntoEnElMismoOrden() {
        Doble a = new Doble(), b = new Doble(), c = new Doble();
        Tienda3.revisa(a, revisa(true, true));
        Tienda3.revisa(b, revisa(false, false));
        Tienda3.revisa(c, new Tienda3.Revisa());
        assertEquals(a.escrituras, b.escrituras);
        assertEquals(a.escrituras, c.escrituras);
        assertEquals(Tienda3.RV_DATOS.length + 4, a.escrituras.size());
        // unused ones travel as «-»
        assertEquals("-", b.vars.get("sc_rv_q_n"));
        assertEquals("-", b.vars.get("sc_rv_qm_cmd"));
        assertEquals("0", b.vars.get("sc_rv_q"));
    }

    @Test
    void revisaSinPoderPagarNoLlevaVale() {
        Doble d = new Doble();
        Tienda3.revisa(d, revisa(false, false));
        assertEquals("-", d.vars.get("sc_rv_ok_cmd"));
        assertEquals("0", d.vars.get("sc_rv_ok_on"));
        assertEquals("0", d.vars.get("sc_rv_saldo_ok"));
        assertNotEquals("0", d.vars.get("sc_rv_listo"));
    }

    @Test
    void publicacionesDistintas() {
        Doble a = new Doble(), b = new Doble();
        Tienda3.revisa(a, revisa(false, true));
        Tienda3.revisa(b, revisa(false, true));
        assertNotEquals(a.vars.get("sc_rv_listo"), b.vars.get("sc_rv_listo"));
    }

    /** P14: cut the publication after every write; what stays written is a closed dialog unless all of it arrived. */
    @Test
    void publicacionInterrumpidaDejaElDialogoCerrado() {
        int total = Tienda3.RV_DATOS.length + 4;
        for (int k = 1; k <= total; k++) {
            Doble d = new Doble();
            // a complete dialog of another shop is on the client
            d.vars.put("sc_rv_listo", "77");
            d.vars.put("sc_rv_ok_cmd", "/otra pagar viejo");
            d.fallaEn = k;
            assertThrows(IllegalStateException.class, () -> Tienda3.revisa(d, revisa(true, true)), "corte " + k);
            assertEquals("0", d.vars.get("sc_rv_listo"), "corte en la escritura " + k);
            assertEquals("-", d.vars.get("sc_rv_ok_cmd"), "corte en la escritura " + k);
            assertTrue(d.abiertas.isEmpty(), "no se abre un diálogo a medias");
        }
        // the link dies for good (player gone): never an open dialog with another shop's command
        for (int k = 1; k <= total; k++) {
            Doble d = new Doble();
            d.vars.put("sc_rv_listo", "77");
            d.vars.put("sc_rv_ok_cmd", "/otra pagar viejo");
            d.fallaEn = k;
            d.fallaSiempreDesde = true;
            assertThrows(IllegalStateException.class, () -> Tienda3.revisa(d, revisa(true, true)));
            boolean intacto = d.vars.get("sc_rv_listo").equals("77") && d.vars.get("sc_rv_ok_cmd").equals("/otra pagar viejo")
                && k == 1;
            boolean cerrado = d.vars.get("sc_rv_listo").equals("0");
            assertTrue(intacto || cerrado, "corte definitivo en " + k + ": " + d.vars.get("sc_rv_listo"));
            if (cerrado && k > 2) assertEquals("-", k <= total - 1 ? d.vars.get("sc_rv_ok_cmd") : "-");
            assertTrue(d.abiertas.isEmpty());
        }
    }

    // ------------------------------------------------------------------ spent vouchers

    @Test
    void gastados() {
        long[] ahora = {1_000_000L};
        Tienda3.Gastados g = new Tienda3.Gastados(() -> ahora[0]);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        assertFalse(g.repetido(a, "v1"));
        g.gasta(a, "v1");
        assertTrue(g.repetido(a, "v1"));
        assertFalse(g.repetido(b, "v1"), "el vale de otro jugador no es un repetido");
        assertFalse(g.repetido(a, "v2"));
        assertFalse(g.repetido(a, null));
        assertFalse(g.repetido(a, ""));
        ahora[0] += Tienda3.Gastados.MS - 1;
        assertTrue(g.repetido(a, "v1"));
        ahora[0] += 1;
        assertFalse(g.repetido(a, "v1"), "a los 10 s deja de callar");
        // several in a row are all remembered
        g.gasta(a, "v3");
        g.gasta(a, "v4");
        assertTrue(g.repetido(a, "v3"));
        assertTrue(g.repetido(a, "v4"));
        g.olvida(a);
        assertFalse(g.repetido(a, "v4"));
    }

    @Test
    void gastadosGuardaTodosLosDeLosDiezSegundos() {
        long[] ahora = {1_000_000L};
        Tienda3.Gastados g = new Tienda3.Gastados(() -> ahora[0]);
        UUID a = UUID.randomUUID();
        for (int i = 1; i <= 12; i++) {
            g.gasta(a, "v" + i);
            ahora[0] += 100;
        }
        for (int i = 1; i <= 12; i++) assertTrue(g.repetido(a, "v" + i), "v" + i + " sigue recordado dentro de los 10 s");
        ahora[0] += Tienda3.Gastados.MS;
        g.gasta(a, "v13");
        assertFalse(g.repetido(a, "v1"));
        assertTrue(g.repetido(a, "v13"));
    }

    /** Remembers what it sent, like the plugins' helpers: an unchanged value is not written again. */
    static final class ConCache extends Doble {
        @Override
        public void pon(String var, String valor) {
            if (valor.equals(vars.get(var))) return;
            ponSiempre(var, valor);
        }

        @Override
        public boolean cambia(String var, String valor) {
            return !valor.equals(vars.get(var));
        }
    }

    private static Tienda3.Tarjeta tarjetaDe(String nombre, String cmd) {
        Tienda3.Tarjeta t = new Tienda3.Tarjeta();
        t.obj = "minecraft:stone";
        t.n1 = nombre;
        t.pre = "10 puntos raid";
        t.est = Tienda3.Estado.OK;
        t.bt = "Comprar";
        t.cmd = cmd;
        return t;
    }

    @Test
    void tarjetaOcultaMientrasCambiaDeProducto() {
        ConCache e = new ConCache();
        Tienda3.Cabecera c = new Tienda3.Cabecera();
        c.pagina = Tienda3.pagina(12, 6, 1);
        List<Tienda3.Tarjeta> uno = List.of(tarjetaDe("Uno", "/raid menu t3 comprar uno"), tarjetaDe("Dos", "/raid menu t3 comprar dos"));
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, uno);
        assertEquals("1", e.vars.get("sc_x3_k0_hay"));
        // a one-line name: the unused second line travels as «-», never as a visible dash (seen in the client 11-11)
        Tienda3.Tarjeta corta = tarjetaDe("Uno", "/raid menu t3 comprar uno");
        String[] dos = Tienda3.dosLineas("Llave", 102, true);
        corta.n1 = dos[0];
        corta.n2 = dos[1];
        Doble d = new Doble();
        Tienda3.lista(d, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(corta));
        assertEquals("-", d.vars.get("sc_x3_k0_n2"));
        Tienda3.Tarjeta larga = tarjetaDe("Uno", "/raid menu t3 comprar uno");
        larga.lim = "Raid al 100 % o inactiva en esta región";
        d = new Doble();
        Tienda3.lista(d, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(larga));
        assertTrue(d.vars.get("sc_x3_k0_lim").endsWith("…"), d.vars.get("sc_x3_k0_lim"));
        assertTrue(Tienda3.ancho(d.vars.get("sc_x3_k0_lim"), false) <= 100);
        // same page again: nothing of the cards travels, no card blinks
        e.escrituras.clear();
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, uno);
        assertTrue(e.escrituras.isEmpty(), "repintar lo mismo no escribe nada: " + e.escrituras);
        // card 0 changes product, card 1 stays: only card 0 is hidden, from before its first value to after its last
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(tarjetaDe("Tres", "/raid menu t3 comprar tres"), uno.get(1)));
        List<String> k0 = new ArrayList<>();
        for (String v : e.escrituras) {
            assertFalse(v.startsWith("sc_x3_k1_"), "la tarjeta 1 no cambia: " + v);
            if (v.startsWith("sc_x3_k0_")) k0.add(v);
        }
        assertEquals("sc_x3_k0_hay", k0.get(0));
        assertEquals("sc_x3_k0_hay", k0.get(k0.size() - 1));
        assertTrue(k0.indexOf("sc_x3_k0_n1") > 0 && k0.indexOf("sc_x3_k0_cmd") > 0);
        assertEquals("1", e.vars.get("sc_x3_k0_hay"));
        assertEquals("/raid menu t3 comprar tres", e.vars.get("sc_x3_k0_cmd"));
    }

    /** Like the plugins' helpers after Codex round 2: a failed write throws and is not remembered. */
    static final class ConCacheQueFalla extends Doble {
        String falla; // variable whose next write fails (once)

        @Override
        public void pon(String var, String valor) {
            if (valor.equals(vars.get(var))) return;
            if (var.equals(falla)) {
                falla = null;
                vars.remove(var);
                throw new IllegalStateException("no sale " + var);
            }
            ponSiempre(var, valor);
        }

        @Override
        public boolean cambia(String var, String valor) {
            return !valor.equals(vars.get(var));
        }
    }

    @Test
    void tarjetaQueNoSaleEnteraQuedaOculta() {
        ConCacheQueFalla e = new ConCacheQueFalla();
        Tienda3.Cabecera c = new Tienda3.Cabecera();
        c.pagina = Tienda3.pagina(12, 6, 1);
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(tarjetaDe("Uno", "/raid menu t3 comprar uno")));
        assertEquals("1", e.vars.get("sc_x3_k0_hay"));
        // product changes and the command does not go out: the card stays hidden, never «Dos» over the command of «Uno»
        e.falla = "sc_x3_k0_cmd";
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(tarjetaDe("Dos", "/raid menu t3 comprar dos")));
        assertEquals("0", e.vars.get("sc_x3_k0_hay"));
        // the next repaint of the same page sends what is missing and shows it
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(tarjetaDe("Dos", "/raid menu t3 comprar dos")));
        assertEquals("1", e.vars.get("sc_x3_k0_hay"));
        assertEquals("/raid menu t3 comprar dos", e.vars.get("sc_x3_k0_cmd"));
        assertEquals("Dos", e.vars.get("sc_x3_k0_n1"));
        // the write that shows the card fails: the client keeps it hidden and the next repaint shows it
        e.falla = "sc_x3_k0_hay";
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(tarjetaDe("Tres", "/raid menu t3 comprar tres")));
        assertFalse("1".equals(e.vars.get("sc_x3_k0_hay")));
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(tarjetaDe("Tres", "/raid menu t3 comprar tres")));
        assertEquals("1", e.vars.get("sc_x3_k0_hay"));
        // a header write that fails does not stop the cards
        e.falla = "sc_x3_sub";
        c.sub = "otra cosa";
        Tienda3.lista(e, "sc_x3", Tienda3.Variante.REJILLA, c, List.of(tarjetaDe("Cuatro", "/raid menu t3 comprar cuatro")));
        assertEquals("Cuatro", e.vars.get("sc_x3_k0_n1"));
        assertEquals("1", e.vars.get("sc_x3_k0_hay"));
    }
}
