package com.gashi.cobbleranked.presentation.fancymenu;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * PokéNav v3 shop template, server side (PLAN-TECNICO.md §6 and §8). What every shop adapter shares and nothing that
 * touches money: the per-player switch, page maths, text cleaning, the variable contract of the list screens
 * ({@code sc_t3_<shop>}) and the atomic publication of the single review dialog ({@code sc_revisa}).
 * <p>
 * No dependencies (neither Bukkit nor Fabric): the plugin hands in an {@link Envio} built on the helper it already
 * uses to send FancyMenu variables. Quoting, vouchers, charging and delivery stay in each plugin, untouched.
 * <p>
 * Same copy in every plugin that has a v3 shop, next to {@code PantallasVersion} (template:
 * E:/RESOURCE-MC/menus-fancymenu/plantillas-java/Tienda3.java; {@code plantillas-al-dia.js} fails when a copy differs).
 */
public final class Tienda3 {

    /** The only way «no value» travels: FancyMenu cannot be sent an empty value (§6.3). */
    public static final String VACIO = "-";
    /** Longest command a client may send (vanilla chat-command limit). */
    public static final int CMD_MAX = 256;

    public static final String REVISA = "sc_revisa";
    public static final String AVISO = "sc_aviso";

    private Tienda3() {}

    /** How the plugin sends: its own helper of today behind three calls. */
    public interface Envio {
        /**
         * Sets a variable of the plugin's own prefix; the helper may skip a value it already sent. When the write does
         * not go out it should THROW (any RuntimeException) and must not remember the value as sent: {@link #lista}
         * then leaves that card hidden instead of showing it with values of two products.
         */
        void pon(String var, String valor);

        /**
         * Sets a variable no matter what was sent before (shared names: {@code sc_rv_*}). It must THROW (any
         * RuntimeException) when the write did not go out: {@link #revisa} closes the dialog on it. A helper that
         * swallows the failure would leave the old product on screen with the new payment command.
         */
        void ponSiempre(String var, String valor);

        /**
         * False only when the helper knows the client already has exactly this value in this variable (its cache of
         * sent values). {@link #lista} hides a card while its product changes; a helper without a cache says true.
         */
        default boolean cambia(String var, String valor) {
            return true;
        }

        void abre(String pantalla);
    }

    // ------------------------------------------------------------------ switch

    /**
     * {@code usaV3}: the plugin's {@code tienda3.activa} and a client whose screen set has every screen named (the
     * shop's own, {@code sc_revisa} and {@code sc_aviso}). It never depends on the mod or on {@code nav3.activa}.
     */
    public static boolean usa(boolean activa, Collection<String> etiquetas, String... pantallas) {
        return activa && pantallas != null && pantallas.length > 0 && PantallasVersion.ok(etiquetas, pantallas);
    }

    /**
     * The switch {@code tienda3.activa} read straight from a YAML file, so it can be turned on and off without a
     * restart or a reload command: the file is looked at again when its date changes (at most once a second).
     * Off unless the file says exactly
     * <pre>
     * tienda3:
     *   activa: true
     * </pre>
     * A missing or unreadable file is off. The plugin passes its own config file, or a file of its own when its
     * config is rewritten by the plugin itself.
     */
    public static final class Interruptor {
        private final java.io.File fichero;
        private volatile boolean activa;
        private volatile long mtime = Long.MIN_VALUE, mirado;

        public Interruptor(java.io.File fichero) {
            this.fichero = fichero;
        }

        public boolean activa() {
            long ahora = System.currentTimeMillis();
            if (ahora - mirado < 1000 && mtime != Long.MIN_VALUE) return activa;
            mirado = ahora;
            long m = fichero.isFile() ? fichero.lastModified() : -1;
            if (m == mtime) return activa;
            boolean a = false;
            if (m >= 0) {
                try {
                    a = lee(java.nio.file.Files.readAllLines(fichero.toPath(), java.nio.charset.StandardCharsets.UTF_8));
                } catch (Exception x) {
                    a = false;
                }
            }
            activa = a;
            mtime = m;
            return a;
        }

        static boolean lee(List<String> lineas) {
            boolean dentro = false;
            for (String cruda : lineas) {
                String l = cruda.replace("\t", "    ");
                int almohadilla = l.indexOf('#');
                if (almohadilla >= 0) l = l.substring(0, almohadilla);
                if (l.trim().isEmpty()) continue;
                boolean raiz = !Character.isWhitespace(l.charAt(0));
                if (raiz) {
                    dentro = l.trim().equals("tienda3:");
                    continue;
                }
                if (dentro && l.trim().matches("activa:\\s*(true|'true'|\"true\")")) return true;
                if (dentro && l.trim().startsWith("activa:")) return false;
            }
            return false;
        }
    }

    // ------------------------------------------------------------------ pages

    /** A page of a list. {@code pagina} is base 1; {@code desde} (inclusive) and {@code hasta} (exclusive) index the list. */
    public record Pagina(int pagina, int paginas, int desde, int hasta) {
        /** The page in the plugin's own base 0. */
        public int base0() {
            return pagina - 1;
        }
    }

    /** Clamped page: no products = one empty page; a page out of range goes to the nearest one. */
    public static Pagina pagina(int total, int porPagina, int pedida) {
        int por = Math.max(1, porPagina);
        int n = Math.max(0, total);
        int paginas = Math.max(1, (n + por - 1) / por);
        int pag = Math.min(paginas, Math.max(1, pedida));
        int desde = Math.min(n, (pag - 1) * por);
        return new Pagina(pag, paginas, desde, Math.min(n, desde + por));
    }

    /** Page number typed in a {@code t3} command (base 1): anything that is not a positive number is page 1. */
    public static int numero(String texto) {
        return numero(texto, 1, 1);
    }

    /** Integer argument of a command: unreadable = {@code porDefecto}; never below {@code minimo}. */
    public static int numero(String texto, int porDefecto, int minimo) {
        if (texto == null) return Math.max(minimo, porDefecto);
        String t = texto.trim();
        if (t.isEmpty() || t.length() > 9) return Math.max(minimo, porDefecto);
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c < '0' || c > '9') return Math.max(minimo, porDefecto);
        }
        return Math.max(minimo, Integer.parseInt(t));
    }

    /**
     * First index of the window of {@code visibles} category tabs over {@code total} categories, starting at
     * {@code desde} (base 0), clamped so the window is always full when there are enough categories.
     */
    public static int ventana(int total, int visibles, int desde) {
        int v = Math.max(1, visibles);
        if (total <= v) return 0;
        return Math.min(total - v, Math.max(0, desde));
    }

    /** {@link #ventana} moved, when needed, so that category {@code abierta} is inside it. */
    public static int ventanaCon(int total, int visibles, int desde, int abierta) {
        int v = Math.max(1, visibles);
        int d = ventana(total, v, desde);
        if (abierta < 0 || abierta >= total) return d;
        if (abierta < d) return ventana(total, v, abierta);
        if (abierta >= d + v) return ventana(total, v, abierta - v + 1);
        return d;
    }

    // ------------------------------------------------------------------ texts

    /**
     * Text as it may travel in a variable: colour codes and the characters FancyMenu would interpret removed, no line
     * breaks, single spaces, cut to {@code max} characters. Never empty and never a lone hyphen: «no value» is
     * {@link #VACIO} and a real text that is just «-» becomes «–».
     */
    public static String limpia(String s, int max) {
        if (s == null) return VACIO;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c == '§' || c == '&') && i + 1 < s.length() && esCodigoColor(s.charAt(i + 1))) {
                if (Character.toLowerCase(s.charAt(i + 1)) == '#' && i + 7 < s.length()) i += 6; // &#rrggbb
                i++;
                continue;
            }
            if (c == '\n' || c == '\r' || c == '\t') {
                b.append(' ');
                continue;
            }
            if (c < 0x20 || c == 0x7F || c == '§' || c == '&' || c == '{' || c == '}' || c == '\\') continue;
            if (c == '"') {
                b.append('\'');
                continue;
            }
            b.append(c);
        }
        String t = b.toString().replaceAll(" {2,}", " ").trim();
        if (max > 0 && t.length() > max) t = t.substring(0, Math.max(1, max - 1)).trim() + "…";
        if (t.isEmpty()) return VACIO;
        if (t.equals(VACIO)) return "–";
        return t;
    }

    public static String limpia(String s) {
        return limpia(s, 120);
    }

    private static boolean esCodigoColor(char c) {
        char l = Character.toLowerCase(c);
        return (l >= '0' && l <= '9') || (l >= 'a' && l <= 'f') || (l >= 'k' && l <= 'o') || l == 'r' || l == 'x' || l == '#';
    }

    /**
     * A command for a button: no leading slash is added or removed (the plugin writes it as the screens send it),
     * {@link #VACIO} when there is none, when it does not fit in {@link #CMD_MAX} or when it could not be one line.
     */
    public static String cmd(String comando) {
        if (comando == null) return VACIO;
        String c = comando.trim();
        if (c.isEmpty() || c.equals(VACIO) || c.length() > CMD_MAX) return VACIO;
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            if (ch < 0x20 || ch == 0x7F || ch == '§' || ch == '{' || ch == '}' || ch == '\\' || ch == '"') return VACIO;
        }
        return c;
    }

    /**
     * Name in two lines, split by words, for a box {@code ancho} GUI units wide. A word wider than the box is cut
     * with «…»; what does not fit in the second line is cut the same way. The second line is {@link #VACIO} when unused.
     */
    public static String[] dosLineas(String nombre, int ancho, boolean negrita) {
        String t = limpia(nombre, 0);
        if (t.equals(VACIO)) return new String[] {VACIO, VACIO};
        if (ancho(t, negrita) <= ancho) return new String[] {t, VACIO};
        String[] palabras = t.split(" ");
        StringBuilder a = new StringBuilder();
        int i = 0;
        for (; i < palabras.length; i++) {
            String prueba = a.length() == 0 ? palabras[i] : a + " " + palabras[i];
            if (ancho(prueba, negrita) > ancho) break;
            a.setLength(0);
            a.append(prueba);
        }
        if (a.length() == 0) return new String[] {corta(t, ancho, negrita), VACIO}; // first word alone is too wide
        StringBuilder b = new StringBuilder();
        for (; i < palabras.length; i++) {
            if (b.length() > 0) b.append(' ');
            b.append(palabras[i]);
        }
        return new String[] {a.toString(), b.length() == 0 ? VACIO : corta(b.toString(), ancho, negrita)};
    }

    /** Cuts to {@code ancho} GUI units of the Minecraft font, with «…» when it does not fit. */
    public static String corta(String t, int ancho, boolean negrita) {
        if (ancho(t, negrita) <= ancho) return t;
        int lim = ancho - ancho("…", negrita);
        StringBuilder b = new StringBuilder();
        int w = 0;
        for (int i = 0; i < t.length(); i++) {
            int cw = ancho(t.charAt(i)) + (negrita ? 1 : 0);
            if (w + cw > lim) break;
            b.append(t.charAt(i));
            w += cw;
        }
        String r = b.toString().trim();
        return r.isEmpty() ? "…" : r + "…";
    }

    /** Width in GUI units of the default Minecraft font (advance with its 1-unit gap; bold adds 1 per character). */
    public static int ancho(String t, boolean negrita) {
        int w = 0;
        for (int i = 0; i < t.length(); i++) w += ancho(t.charAt(i)) + (negrita ? 1 : 0);
        return w;
    }

    private static int ancho(char c) {
        switch (c) {
            case 'i': case '.': case ',': case ':': case ';': case '!': case '|': case '\'': case '¡': case 'í':
                return 2;
            case 'l': case '`':
                return 3;
            case 'I': case 't': case '[': case ']': case ' ':
                return 4;
            case 'f': case 'k': case '<': case '>': case '(': case ')': case '"': case '*': case '·':
                return 5;
            case '@': case '~':
                return 7;
            default:
                return 6;
        }
    }

    /** 1234567 → «1.234.567» (Spanish grouping, always). */
    public static String num(long n) {
        String s = String.valueOf(Math.abs(n));
        StringBuilder b = new StringBuilder();
        int k = 0;
        for (int i = s.length() - 1; i >= 0; i--) {
            b.append(s.charAt(i));
            if (++k % 3 == 0 && i > 0) b.append('.');
        }
        if (n < 0) b.append('-');
        return b.reverse().toString();
    }

    // ------------------------------------------------------------------ currencies (§9.7)

    /**
     * One name per currency, in one place. {@code nombre} is the label («Puntos de raid»), {@code trasNumero} how it
     * reads after an amount («336 puntos de raid») and {@code corto} what goes where the long form does not fit.
     */
    public enum Moneda {
        POKEDOLARES("PokéDólares", "PokéDólares", "₽"),
        SCC("SCC", "SCC", "SCC"),
        TOKENS("Tokens", "tokens", "tokens"),
        RAID("Puntos de raid", "puntos de raid", "pts"),
        CACERIA("Puntos de cacería", "puntos de cacería", "pts"),
        COMMUNITY("Puntos community", "puntos community", "pts"),
        BP("BP", "BP", "BP"),
        POLVO("Polvo de Mina", "de Polvo de Mina", "Polvo"),
        SELLOS("Sellos", "Sellos", "Sellos"),
        PREMIO("Puntos de premio", "puntos de premio", "pts"),
        FIDELIDAD("Monedas de fidelidad", "monedas de fidelidad", "monedas"),
        TIRADAS("Tiradas de ruleta", "tiradas de ruleta", "tiradas"),
        ENERGIA("Energía", "de energía", "energía"),
        CELULAS("Células Zygarde", "células Zygarde", "células");

        public final String nombre, trasNumero, corto;

        Moneda(String nombre, String trasNumero, String corto) {
            this.nombre = nombre;
            this.trasNumero = trasNumero;
            this.corto = corto;
        }

        /** «1.250 puntos de raid». */
        public String precio(long n) {
            return num(n) + " " + trasNumero;
        }

        /** The long form when it fits in {@code ancho} GUI units of the regular font, the short one otherwise. */
        public String precio(long n, int ancho) {
            String largo = precio(n);
            return Tienda3.ancho(largo, false) <= ancho ? largo : num(n) + " " + corto;
        }
    }

    // ------------------------------------------------------------------ view

    /** What a player is looking at in one shop. Lives in the plugin's memory; dropped when the player leaves. */
    public static final class Vista {
        public int categoria;
        /** Base 1. */
        public int pagina = 1;
        public boolean filtro;
        public String orden = VACIO;
        /** First category of the tab window (base 0). */
        public int desde;

        public Vista copia() {
            Vista v = new Vista();
            v.categoria = categoria;
            v.pagina = pagina;
            v.filtro = filtro;
            v.orden = orden;
            v.desde = desde;
            return v;
        }
    }

    // ------------------------------------------------------------------ list contract (§6.3)

    public enum Variante {
        REJILLA(6, 100), DENSA(12, 0), FILAS(6, 0), CANJE(4, 0);

        public final int porPagina;
        /**
         * GUI units a text line of the card has in this variant (0 = not cut by width). The client does not clip a
         * text that comes in a variable: a longer line runs out of the card (seen in the client 11-11, Raids' limit line).
         */
        public final int anchoTexto;

        Variante(int porPagina, int anchoTexto) {
            this.porPagina = porPagina;
            this.anchoTexto = anchoTexto;
        }
    }

    /** Button states of a card. The value that travels is the lower-case name. */
    public enum Estado {
        OK, FALTA, HECHO, AGOT, ESPERA, PROX, BLOQ, ELEGIR;

        public String valor() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** One product. Unset texts travel as {@link #VACIO}; every text goes through {@link #limpia}. */
    public static final class Tarjeta {
        /** {@code o} game item, {@code p} Pokémon in 3D, {@code i} set piece. */
        public String tipo = "o";
        public String obj, nbt, mod;
        /** Size class of the 3D model ({@code TamanoModelo.clase}); 0 = full size. */
        public int modTam;
        public String n1, n2;
        public String pre, ant, dto;
        /** {@code filas} only: second price and its command. */
        public String pre2, cmd2;
        public String lim;
        public Estado est = Estado.OK;
        public String bt;
        /** Carries the product KEY, never a voucher. Null or «-» = inert button. */
        public String cmd;
        public String verCmd;
        /** {@code canje} only. */
        public String da, tienes, pct, recibe, modo;

        public Tarjeta nombre(String nombre, int ancho) {
            String[] l = dosLineas(nombre, ancho, true);
            n1 = l[0];
            n2 = l[1];
            return this;
        }
    }

    /** A tab or an own button: text, command, marked. */
    public record Boton(String texto, String cmd, boolean marcado) {
        public Boton(String texto, String cmd) {
            this(texto, cmd, false);
        }
    }

    /** Everything of the list that is not a card. */
    public static final class Cabecera {
        public String sub, saldo, saldo2;
        /** From {@link Tienda3#pagina}; the commands of the arrows («-» = hidden) come from the plugin. */
        public Pagina pagina = new Pagina(1, 1, 0, 0);
        public String antCmd, sigCmd;
        /** Category tabs: the window of at most 8 the adapter chose. */
        public List<Boton> pestanas = new ArrayList<>();
        /** {@code densa} only: category groups (at most 4). */
        public List<Boton> grupos = new ArrayList<>();
        /** Arrows of the tab window, «-» = hidden. */
        public String pestanasAntesCmd, pestanasDespuesCmd;
        /** MTs: the baked band of fixed types marks this one. */
        public String tab;
        public boolean filtro;
        public String filtroCmd;
        public String ordenTexto, ordenCmd;
        /** At most 2 own buttons (Raids «Historial», nocturna «Renovar»…). */
        public List<Boton> propios = new ArrayList<>();
    }

    public static final int PESTANAS = 8, GRUPOS = 4, PROPIOS = 2;

    /**
     * Writes the whole contract of §6.3 for one page: header, every tab slot, every card slot (empty ones included).
     * It does not open the screen: the adapter does, after this returns.
     */
    public static void lista(Envio e, String prefijo, Variante variante, Cabecera c, List<Tarjeta> tarjetas) {
        String p = prefijo + "_";
        // header: a write that fails is skipped (a stale value there is at worst a navigation button of a moment ago)
        final Envio real = e;
        e = tolerante(real);
        e.pon(p + "sub", limpia(c.sub));
        e.pon(p + "saldo", limpia(c.saldo, 40));
        e.pon(p + "saldo2", limpia(c.saldo2, 40));
        e.pon(p + "pag", c.pagina.pagina() + "/" + c.pagina.paginas());
        e.pon(p + "ant_cmd", cmd(c.antCmd));
        e.pon(p + "sig_cmd", cmd(c.sigCmd));
        for (int j = 0; j < PESTANAS; j++) boton(e, p + "p" + j, j < c.pestanas.size() ? c.pestanas.get(j) : null, true);
        if (variante == Variante.DENSA)
            for (int j = 0; j < GRUPOS; j++) boton(e, p + "g" + j, j < c.grupos.size() ? c.grupos.get(j) : null, true);
        e.pon(p + "pa_cmd", cmd(c.pestanasAntesCmd));
        e.pon(p + "ps_cmd", cmd(c.pestanasDespuesCmd));
        e.pon(p + "tab", limpia(c.tab, 40));
        e.pon(p + "f_on", c.filtro ? "1" : "0");
        e.pon(p + "f_cmd", cmd(c.filtroCmd));
        e.pon(p + "o_t", limpia(c.ordenTexto, 40));
        e.pon(p + "o_cmd", cmd(c.ordenCmd));
        for (int j = 0; j < PROPIOS; j++) boton(e, p + "x" + j, j < c.propios.size() ? c.propios.get(j) : null, false);
        e = real;
        for (int k = 0; k < variante.porPagina; k++) {
            String v = p + "k" + k + "_";
            // a card is written whole or stays hidden: if one of its writes fails, it is hidden (or left hidden) and the
            // next repaint sends it again (the helper does not remember a value that did not go out)
            try {
                Tarjeta t = tarjetas != null && k < tarjetas.size() ? tarjetas.get(k) : null;
                if (t == null) {
                    e.pon(v + "hay", "0");
                    // an empty slot can never send anything, whatever the client kept from another page
                    e.pon(v + "cmd", VACIO);
                    e.pon(v + "ver_cmd", VACIO);
                    if (variante == Variante.FILAS) e.pon(v + "cmd2", VACIO);
                    continue;
                }
                // a card whose product changes is hidden while its values travel, so the client never has the new name
                // over the old command (or the reverse) on a card that can be clicked
                boolean otra = e.cambia(v + "cmd", cmd(t.cmd)) || e.cambia(v + "ver_cmd", cmd(t.verCmd))
                    || e.cambia(v + "n1", limpia(t.n1, 60)) || e.cambia(v + "pre", limpia(t.pre, 40))
                    || (variante == Variante.FILAS && (e.cambia(v + "cmd2", cmd(t.cmd2)) || e.cambia(v + "pre2", limpia(t.pre2, 40))));
                e.pon(v + "hay", otra ? "0" : "1");
                String tipo = "p".equals(t.tipo) || "i".equals(t.tipo) ? t.tipo : "o";
                e.pon(v + "tipo", tipo);
                e.pon(v + "obj", dato(t.obj));
                e.pon(v + "nbt", dato(t.nbt));
                e.pon(v + "mod", dato(t.mod));
                e.pon(v + "mod_tam", String.valueOf(Math.max(0, t.modTam)));
                e.pon(v + "n1", limpia(t.n1, 60));
                // dosLineas gives «-» for an unused second line: it must travel as «-» (limpia would turn it into a visible dash)
                e.pon(v + "n2", t.n2 == null || t.n2.equals(VACIO) ? VACIO : limpia(t.n2, 60));
                e.pon(v + "pre", limpia(t.pre, 40));
                e.pon(v + "ant", limpia(t.ant, 24));
                e.pon(v + "dto", limpia(t.dto, 12));
                if (variante == Variante.FILAS) {
                    e.pon(v + "pre2", limpia(t.pre2, 40));
                    e.pon(v + "cmd2", cmd(t.cmd2));
                }
                String lim = limpia(t.lim, 60);
                e.pon(v + "lim", variante.anchoTexto > 0 && !lim.equals(VACIO) ? corta(lim, variante.anchoTexto, false) : lim);
                e.pon(v + "est", (t.est == null ? Estado.BLOQ : t.est).valor());
                e.pon(v + "bt", limpia(t.bt, 40));
                e.pon(v + "cmd", cmd(t.cmd));
                e.pon(v + "ver_cmd", cmd(t.verCmd));
                if (variante == Variante.CANJE) {
                    e.pon(v + "da", limpia(t.da, 60));
                    e.pon(v + "tienes", limpia(t.tienes, 40));
                    e.pon(v + "pct", String.valueOf(numero(t.pct, 0, 0) > 100 ? 100 : numero(t.pct, 0, 0)));
                    e.pon(v + "recibe", limpia(t.recibe, 60));
                    e.pon(v + "modo", limpia(t.modo, 24));
                }
                if (otra) e.pon(v + "hay", "1");
            } catch (RuntimeException x) {
                try {
                    e.pon(v + "hay", "0");
                } catch (RuntimeException ignored) {
                    // nothing reaches this client now; the card was hidden by its first write or never changed
                }
            }
        }
    }

    /** The same helper, skipping a write that fails instead of throwing. */
    private static Envio tolerante(Envio e) {
        return new Envio() {
            @Override
            public void pon(String var, String valor) {
                try {
                    e.pon(var, valor);
                } catch (RuntimeException ignored) {
                    // skipped
                }
            }

            @Override
            public void ponSiempre(String var, String valor) {
                try {
                    e.ponSiempre(var, valor);
                } catch (RuntimeException ignored) {
                    // skipped
                }
            }

            @Override
            public void abre(String pantalla) {
                e.abre(pantalla);
            }

            @Override
            public boolean cambia(String var, String valor) {
                return e.cambia(var, valor);
            }
        };
    }

    private static void boton(Envio e, String var, Boton b, boolean conMarca) {
        e.pon(var + "_t", b == null ? VACIO : limpia(b.texto(), 24));
        e.pon(var + "_cmd", b == null ? VACIO : cmd(b.cmd()));
        if (conMarca) e.pon(var + "_on", b != null && b.marcado() ? "1" : "0");
    }

    /** Item ids, component strings and model strings: the plugin's own format, only never empty. */
    private static String dato(String s) {
        if (s == null) return VACIO;
        String t = s.trim();
        return t.isEmpty() ? VACIO : t;
    }

    // ------------------------------------------------------------------ review dialog (§8)

    /** Everything {@code sc_revisa} shows. Every line arrives written; the screen computes nothing. */
    public static final class Revisa {
        /** «Revisa tu compra» · «Revisa tu canje» · «Revisa tu venta». */
        public String titulo = "Revisa tu compra";
        /** Red style: what the player gives is gone for good. */
        public boolean peligro;
        public String tipo = "o";
        public String obj, nbt, mod, ico;
        /** Size class of the 3D model; 0 = full size. */
        public int modTam;
        /** Already with «×16» when there is a quantity. */
        public String nombre;
        /** Quantity row: null = hidden. */
        public Cantidad cantidad;
        public String precio, descuento, total;
        /** «Te quedarán 840 BP» / «Te faltan 160 BP». */
        public String saldo;
        public boolean saldoOk = true;
        public String tope, nota, paga;
        public String okTexto = "Comprar";
        /**
         * The plugin's payment command of today WITH its single-use voucher. Null = cannot pay: the button is grey
         * and no command travels.
         */
        public String okCmd;
        /** {@code <base> t3 volver}. */
        public String noCmd;
    }

    /** The quantity row of the dialog: up to 5 buttons (text, re-quote command, marked) and − / +. */
    public static final class Cantidad {
        public String actual = "1";
        public List<Boton> botones = new ArrayList<>();
        public String menosCmd, masCmd;
    }

    public static final int BOTONES_CANTIDAD = 5;

    /**
     * Publication numbers: never 0, different every time and, starting from the clock, different between the copies
     * of this class that live in other plugins of the same server.
     */
    private static final AtomicLong PUBLICACION = new AtomicLong(System.currentTimeMillis() % 1_000_000_000L);

    private static String publicacion() {
        long n = PUBLICACION.incrementAndGet() % 1_000_000_000L;
        return String.valueOf(n <= 0 ? 1 : n);
    }

    /** The {@code sc_rv_*} variables in the fixed order they are written, first and last two excluded. */
    static final String[] RV_DATOS = {
        "sc_rv_pulsado", "sc_rv_tit", "sc_rv_estilo", "sc_rv_tipo", "sc_rv_obj", "sc_rv_nbt", "sc_rv_mod", "sc_rv_mod_tam", "sc_rv_ico",
        "sc_rv_nom", "sc_rv_q", "sc_rv_q_n",
        "sc_rv_q0_t", "sc_rv_q0_cmd", "sc_rv_q0_on", "sc_rv_q1_t", "sc_rv_q1_cmd", "sc_rv_q1_on",
        "sc_rv_q2_t", "sc_rv_q2_cmd", "sc_rv_q2_on", "sc_rv_q3_t", "sc_rv_q3_cmd", "sc_rv_q3_on",
        "sc_rv_q4_t", "sc_rv_q4_cmd", "sc_rv_q4_on", "sc_rv_qm_cmd", "sc_rv_qp_cmd",
        "sc_rv_pre", "sc_rv_dto", "sc_rv_tot", "sc_rv_saldo", "sc_rv_saldo_ok",
        "sc_rv_tope", "sc_rv_nota", "sc_rv_paga", "sc_rv_ok_t", "sc_rv_ok_on", "sc_rv_no_cmd",
    };

    /**
     * Publishes the dialog closed → data → open and then opens {@code sc_revisa} (§8.1). First {@code sc_rv_listo = 0}
     * and {@code sc_rv_ok_cmd = -}; then every other {@code sc_rv_*}, always the same set in the same order, unused
     * ones as «-»; then the payment command; last {@code sc_rv_listo = <publication number>}. With {@code listo = 0}
     * the screen shows «Cargando…» and every button but «Cancelar» is inert, so a mixed dialog is never on screen.
     * <p>
     * Call it on the main thread, in one go, with everything already computed. If a write fails the dialog is closed
     * again ({@code listo = 0}, no payment command) before the failure is rethrown, and the screen is not opened.
     */
    public static void revisa(Envio e, Revisa r) {
        try {
            e.ponSiempre("sc_rv_listo", "0");
            e.ponSiempre("sc_rv_ok_cmd", VACIO);
            String[] valores = valores(r);
            for (int i = 0; i < RV_DATOS.length; i++) e.ponSiempre(RV_DATOS[i], valores[i]);
            e.ponSiempre("sc_rv_ok_cmd", cmd(r.okCmd));
            e.ponSiempre("sc_rv_listo", publicacion());
        } catch (RuntimeException x) {
            try {
                e.ponSiempre("sc_rv_listo", "0");
                e.ponSiempre("sc_rv_ok_cmd", VACIO);
            } catch (RuntimeException ignored) {
                // nothing else can be done from here: whatever was on screen before stays whole or closed
            }
            throw x;
        }
        e.abre(REVISA);
    }

    private static String[] valores(Revisa r) {
        String[] v = new String[RV_DATOS.length];
        int i = 0;
        boolean pagable = !cmd(r.okCmd).equals(VACIO);
        Cantidad q = r.cantidad;
        v[i++] = "0";
        v[i++] = limpia(r.titulo, 40);
        v[i++] = r.peligro ? "peligro" : "normal";
        v[i++] = "p".equals(r.tipo) || "i".equals(r.tipo) ? r.tipo : "o";
        v[i++] = dato(r.obj);
        v[i++] = dato(r.nbt);
        v[i++] = dato(r.mod);
        v[i++] = String.valueOf(Math.max(0, r.modTam));
        v[i++] = dato(r.ico);
        v[i++] = limpia(r.nombre, 80);
        v[i++] = q == null ? "0" : "1";
        v[i++] = q == null ? VACIO : limpia(q.actual, 12);
        for (int j = 0; j < BOTONES_CANTIDAD; j++) {
            Boton b = q != null && j < q.botones.size() ? q.botones.get(j) : null;
            v[i++] = b == null ? VACIO : limpia(b.texto(), 12);
            v[i++] = b == null ? VACIO : cmd(b.cmd());
            v[i++] = b != null && b.marcado() ? "1" : "0";
        }
        v[i++] = q == null ? VACIO : cmd(q.menosCmd);
        v[i++] = q == null ? VACIO : cmd(q.masCmd);
        v[i++] = limpia(r.precio, 60);
        v[i++] = limpia(r.descuento, 60);
        v[i++] = limpia(r.total, 60);
        v[i++] = limpia(r.saldo, 60);
        v[i++] = r.saldoOk ? "1" : "0";
        v[i++] = limpia(r.tope, 80);
        v[i++] = limpia(r.nota, 80);
        v[i++] = limpia(r.paga, 60);
        v[i++] = limpia(r.okTexto, 24);
        v[i++] = pagable ? "1" : "0";
        v[i++] = cmd(r.noCmd);
        return v;
    }

    // ------------------------------------------------------------------ spent vouchers (§8.3)

    /**
     * Remembers for 10 s the vouchers each player has just spent, so a second click on «Comprar» is answered with
     * silence instead of an error window on top of the «comprado» one. Every voucher spent in
     * those 10 s is kept (each one cost a valid quote, so the list cannot be flooded): dropping the oldest early would
     * let its repeated click reach the plugin's check and burn the quote now on screen. It goes IN FRONT of the plugin's own voucher
     * check and never replaces it: it never lets a payment through, it only keeps quiet.
     */
    public static final class Gastados {
        public static final long MS = 10_000L;

        private record Gasto(String vale, long cuando) {}

        private final Map<UUID, List<Gasto>> gastos = new ConcurrentHashMap<>();
        private final java.util.function.LongSupplier reloj;

        public Gastados() {
            this(System::currentTimeMillis);
        }

        Gastados(java.util.function.LongSupplier reloj) {
            this.reloj = reloj;
        }

        /** Call when the plugin consumes a voucher (whatever happens next with that purchase). */
        public void gasta(UUID jugador, String vale) {
            if (jugador == null || vale == null || vale.isEmpty()) return;
            long ahora = reloj.getAsLong();
            gastos.compute(jugador, (k, l) -> {
                List<Gasto> n = new ArrayList<>();
                if (l != null) for (Gasto g : l) if (ahora - g.cuando() < MS && !g.vale().equals(vale)) n.add(g);
                n.add(new Gasto(vale, ahora));
                return n;
            });
        }

        /** True when this is a voucher THIS player spent in the last 10 s: the answer is silence. */
        public boolean repetido(UUID jugador, String vale) {
            if (jugador == null || vale == null || vale.isEmpty()) return false;
            List<Gasto> l = gastos.get(jugador);
            if (l == null) return false;
            long ahora = reloj.getAsLong();
            for (Gasto g : l) if (g.vale().equals(vale) && ahora - g.cuando() < MS) return true;
            return false;
        }

        /** On quit. */
        public void olvida(UUID jugador) {
            if (jugador != null) gastos.remove(jugador);
        }
    }
}
