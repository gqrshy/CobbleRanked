package com.gashi.cobbleranked.x3.adaptador;

import com.gashi.cobbleranked.x3.comun.Cotizacion;
import com.gashi.cobbleranked.x3.comun.Limites;
import com.gashi.cobbleranked.x3.comun.X3;
import com.gashi.cobbleranked.x3.servidor.RegistroEnMemoria;
import com.gashi.cobbleranked.x3.servidor.ServidorX3;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * What every plugin of tanda T1 puts between its own code and {@link ServidorX3} (PLAN-T1 §3 and §3a.2). x3 only
 * carries the screens: the snapshot of a family is the plugin's variables of today (name → value) plus the results of
 * the last actions of the visit; an action is the plugin's own command of today with a last argument
 * {@code x3:<connection>.<visit>.<attempt>}, admitted only against that very visit while it is the player's live one,
 * and answered once, into that same visit or, when it is gone, by chat. No purchase goes through here: {@code cotiza}, {@code compra} and {@code estado} never reach
 * the library. Main thread only. No Bukkit classes: the platform binding is {@code X3Bukkit}.
 */
public final class AdaptadorX3 {

    /** The server platform, as little as the adapter needs. */
    public interface Plataforma {
        /** One {@code sc:x3} message to this player; may throw when it cannot be sent (counted as lost). */
        void envia(UUID jugador, byte[] mensaje);

        /** True when the player has an inventory of any plugin open right now. */
        boolean inventarioAbierto(UUID jugador);

        /** A chat line (nothing when the player is not online). */
        void avisa(UUID jugador, String texto);

        /**
         * (cierre faseB4-12 #4, faseB4-15, faseB4-16) THE checked send of a chat line: the send to the connection the
         * player has NOW ({@link Envio}), or null when he has none that takes messages. Asked on the server thread and
         * used at once. A line leaves the queue of owed lines only when that connection confirmed the write of the
         * line's own packet.
         */
        Envio enlace(UUID jugador);

        /** A warning for the server log. */
        void registra(String texto);

        /**
         * (T1 cierre faseB4-18) True when the calling thread is the server thread. The result of a chat line's write
         * ({@link Envio#dice}) may come on any thread: off the server thread it is RECORDED at once and applied by the
         * server thread at its next tick, or by {@link AdaptadorX3#cierraTodo} if the plugin closes first.
         */
        default boolean enHiloServidor() {
            return true;
        }

        /**
         * (plan v2 R1) The object that NAMES the connection the player has now, or null (none, or it cannot be read):
         * the same object for as long as that connection lives and another one after a reconnection. The bindings give
         * the connection's netty channel, which every plugin and mod of the server sees as the same object; one that
         * cannot read it gives its own link object. The ledger of requests keeps it with each request, so the end of an
         * EARLIER connection never clears what the new one asked ({@link AdaptadorX3#sale(UUID, Object, Object)}).
         */
        default Object conexion(UUID jugador) {
            Envio e = enlace(jugador);
            return e == null ? null : e.enlace();
        }
    }

    /**
     * (cierre faseB4-15, faseB4-16) A checked send to ONE connection of a player. {@link #enlace}: that connection
     * itself, never null, the same object for every send to it and another one for any other connection (a line written
     * to a connection and not answered yet is never written to that connection again, however long the answer takes).
     * {@link #dice}: {@code hecho} is told once, true only when the transport confirmed the write of THIS line's own
     * packet to that connection, false when the connection takes no more or the write failed. It may be told before
     * {@code dice} returns. (T1 cierre faseB4-18) It may be told on ANY thread, the moment the transport knows (netty's
     * own): the adapter records it then, so a failure already known is never mistaken at the close for a write still
     * pending ({@link Plataforma#enHiloServidor}).
     */
    public interface Envio {
        Object enlace();

        void dice(String texto, java.util.function.Consumer<Boolean> hecho);
    }

    /** An {@link Envio} to the connection {@code enlace} that writes with {@code dice}. */
    public static Envio envio(Object enlace, java.util.function.BiConsumer<String, java.util.function.Consumer<Boolean>> dice) {
        java.util.Objects.requireNonNull(enlace);
        java.util.Objects.requireNonNull(dice);
        return new Envio() {
            @Override
            public Object enlace() {
                return enlace;
            }

            @Override
            public void dice(String texto, java.util.function.Consumer<Boolean> hecho) {
                dice.accept(texto, hecho);
            }
        };
    }

    /**
     * What the player gets instead of the mod's screen. {@code fallida} false: he has no capable mod, do exactly what the
     * plugin did before x3 for this command. True: the mod was asked and did not confirm in time, open the chest (or
     * the chat version) and never a client screen. A throw is retried (3 times in all). It must not call the adapter,
     * with one exception (cierre faseB4-15): {@link AdaptadorX3#debe}, which while a fallback runs only queues the line
     * (it is sent by the adapter's next tick, or when the adapter closes).
     */
    public interface Respaldo {
        void abre(UUID jugador, String vista, boolean fallida);

        /**
         * (plan v2 R5) The opening {@code apertura} of {@code vista} ended WITHOUT a fallback the player may see: a
         * newer screen request of any family of any plugin took its place, he is on another connection or, for a
         * failed opening, an inventory is open. Nothing may be opened here: the plugin only settles what it kept for
         * that opening and owes by chat ({@link AdaptadorX3#debe}) any answer already known. Called once per opening,
         * instead of {@link #abre}; a throw is logged, never retried. Same limits as {@link #abre}.
         */
        default void liquida(UUID jugador, String vista, Apertura apertura) {
        }
    }

    /**
     * (plan v2 R5) One opening of a screen, from the request to whatever completes it: the turn it holds in the ledger
     * of requests, the connection it was asked on and the plugin's own destination ({@code dato}: the box, the page,
     * the week it was asked for). The library carries it with the visit and with every attempt of its chest, so a
     * fallback always completes THIS opening and never «the family's last one».
     */
    public static final class Apertura {
        private final long turno;
        private final Object conexion, dato;
        /** True once the mod was told to open it: its screen replaced what the client showed. */
        private boolean alMod;

        private Apertura(long turno, Object conexion, Object dato) {
            this.turno = turno;
            this.conexion = conexion;
            this.dato = dato;
        }

        /** The request's turn ({@link AdaptadorX3#vigente}). */
        public long turno() {
            return turno;
        }

        /** What the plugin passed to {@link Familia#abre(UUID, long, String, Map, Object)}; null: nothing. */
        public Object dato() {
            return dato;
        }
    }

    /** One click of a kit screen, admitted against the visit that showed it. It is answered once ({@link Familia#responde}). */
    public static final class Intento {
        private final UUID jugador;
        private final String familia, id, visita, clave;
        private boolean respondido;

        private Intento(UUID jugador, String familia, String id, String visita, String clave) {
            this.jugador = jugador;
            this.familia = familia;
            this.id = id;
            this.visita = visita;
            this.clave = clave;
        }

        public UUID jugador() {
            return jugador;
        }

        public String familia() {
            return familia;
        }

        /** The click's own id (hex8), the one the snapshot's result carries. */
        public String id() {
            return id;
        }

        /** {@code connection.visit} of the visit that showed the button. */
        public String visita() {
            return visita;
        }

        public String clave() {
            return clave;
        }
    }

    /**
     * The last argument of an action sent by a kit screen: {@code x3:<connection>.<visit>.<attempt>}, the connection and
     * visit the button was drawn in and a new id per click. An order that arrives late, when the player is already in
     * another visit, names the old one and is refused (Codex T1 r1 #6).
     */
    public static final Pattern INTENTO = Pattern.compile("x3:[0-9a-f]{8}\\.[0-9a-f]{8}\\.[0-9a-f]{8}");
    /** How an action ended (PLAN-T1 §3.4). */
    public static final Set<String> ESTADOS = Set.of("entregado", "pendiente", "parcial", "devuelto", "dudoso", "error");
    /**
     * Results a snapshot carries. Of the results kept, only those the mod already showed leave to make room: one it
     * still has to show stays until {@code visto} or the end of its visit (at most one per attempt admitted,
     * {@link #INTENTOS_POR_VISITA}), so it is never said by chat while the screen may still draw it. While more than
     * this many wait, the snapshot carries the oldest ones and each {@code visto} lets the next one in (Codex T1 r6 #4).
     */
    public static final int RESULTADOS = 8;
    /** Attempts admitted in one visit: every id is kept until the visit ends, so none is ever admitted twice. */
    public static final int INTENTOS_POR_VISITA = 256;
    static final int COFRES_RECORDADOS = 256;
    static final Set<String> VERBOS_DE_COMPRA = Set.of("cotiza", "compra", "estado");

    private final Plataforma plataforma;
    private final LongSupplier relojMs;
    private final ServidorX3.Presupuesto presupuesto = new ServidorX3.Presupuesto(512 * 1024, 8);
    private final RegistroEnMemoria registro = new RegistroEnMemoria();
    private final Map<String, Familia> familias = new LinkedHashMap<>();
    /** Local generation: one counter per player in this plugin's memory, raised on every channel registration (> 0). */
    private final Map<UUID, Long> generaciones = new HashMap<>();
    private long avisoErrorEn = Long.MIN_VALUE / 2;

    public AdaptadorX3(Plataforma plataforma) {
        this(plataforma, () -> System.nanoTime() / 1_000_000L);
    }

    /** {@code relojMs}: a monotonic clock in ms (another source only in tests). */
    public AdaptadorX3(Plataforma plataforma, LongSupplier relojMs) {
        this.plataforma = plataforma;
        this.relojMs = relojMs;
    }

    /** The last argument when it is an attempt mark ({@link #INTENTO}), else null. */
    public static String intentoDe(String[] args) {
        return args != null && args.length > 0 && X3.es(INTENTO, args[args.length - 1]) ? args[args.length - 1] : null;
    }

    /** The arguments without the attempt mark. */
    public static String[] sinIntento(String[] args) {
        return intentoDe(args) == null ? args : Arrays.copyOf(args, args.length - 1);
    }

    /**
     * The last argument of a command a kit screen sends to move inside its visit (a page, a detail):
     * {@code x3:<connection>.<visit>-<step>}, the visit the button was drawn in and a new id per command. The plugin
     * shows what it asks only in that visit while it is the player's live one; the same command without it (typed, the
     * PokéNav) is an opening (Codex T1 r2 #8). The step is what the plugin's variables carry back, so the screen that
     * asked knows the data it gets is the answer to its own command and not an earlier one's (r7 #3).
     */
    public static final Pattern VISITA = Pattern.compile("x3:[0-9a-f]{8}\\.[0-9a-f]{8}-[0-9a-f]{8}");

    /** {@code connection.visit} when the last argument is a visit mark ({@link #VISITA}), else null. */
    public static String visitaDe(String[] args) {
        return args != null && args.length > 0 && X3.es(VISITA, args[args.length - 1]) ? args[args.length - 1].substring(3, 20) : null;
    }

    /** The step id (hex8) of a visit mark ({@link #VISITA}), else null. */
    public static String pasoDe(String[] args) {
        return visitaDe(args) == null ? null : args[args.length - 1].substring(21);
    }

    /**
     * Kept for the code that compared it before and after a job: now the {@link #generacion} of the ledger.
     * (plan v3 step 4) The bridge with the older copies of this library (their count {@code sc.x3.aperturas}) is gone:
     * every plugin of the tanda carries this version.
     */
    public static long aperturas(UUID u) {
        return generacion(u);
    }

    // ───────────────────────────── the ledger of screen requests (plan v3 R1) ─────────────────────────────

    /**
     * (plan v3 R1) Every screen request of every player, by any family of any plugin and by any route, takes its id
     * from ONE sequence of the JVM (each plugin has its own copy of this class, so sequence and ledger live in the
     * JVM's properties, as JDK types): an id is never used twice, so it names one request of one player on one
     * connection for the life of the server.
     */
    private static java.util.concurrent.atomic.AtomicLong secuencia() {
        Object o = System.getProperties().get("sc.x3.turno2");
        if (!(o instanceof java.util.concurrent.atomic.AtomicLong)) {
            synchronized (System.getProperties()) {
                o = System.getProperties().get("sc.x3.turno2");
                if (!(o instanceof java.util.concurrent.atomic.AtomicLong)) System.getProperties().put("sc.x3.turno2", o = new java.util.concurrent.atomic.AtomicLong());
            }
        }
        return (java.util.concurrent.atomic.AtomicLong) o;
    }

    /** Places of a ledger entry: see {@link #pedidas}. */
    private static final int PEDIDA = 0, PUBLICADA = 1, CONEXION = 2, SELLO = 3, GEN = 4;

    /**
     * The ledger: per player {PEDIDA: the id of his LAST request; PUBLICADA: the id of the request whose screen the
     * server last ORDERED on display (0: none); CONEXION: the connection it belongs to (null: unknown); SELLO: the id
     * his last {@link #pide} took; GEN: a generation that changes at every
     * request, publication, {@link #desiste} and {@link #retira}}. An entry is replaced whole. Server thread only.
     */
    @SuppressWarnings("unchecked")
    private static java.util.concurrent.ConcurrentHashMap<UUID, Object[]> pedidas() {
        Object o = System.getProperties().get("sc.x3.pedidas2");
        if (!(o instanceof java.util.concurrent.ConcurrentHashMap)) {
            synchronized (System.getProperties()) {
                o = System.getProperties().get("sc.x3.pedidas2");
                if (!(o instanceof java.util.concurrent.ConcurrentHashMap)) System.getProperties().put("sc.x3.pedidas2", o = new java.util.concurrent.ConcurrentHashMap<UUID, Object[]>());
            }
        }
        return (java.util.concurrent.ConcurrentHashMap<UUID, Object[]>) o;
    }

    private static long n(Object[] e, int i) {
        return (Long) e[i];
    }

    /** A copy of {@code e} with PEDIDA and PUBLICADA as given and a new generation (from the sequence: never repeated). */
    private static Object[] con(Object[] e, long pedida, long publicada) {
        return new Object[] {pedida, publicada, e[CONEXION], e[SELLO], secuencia().incrementAndGet()};
    }


    /**
     * (plan v3 R1) A screen request of {@code u} arrives on connection {@code conexion} (what
     * {@link Plataforma#conexion} names; null: unknown): it takes a new id, which from now is his last request.
     * The screen that was on display stays recorded as such unless both connections are known and differ. For a
     * route with no {@link Familia} at hand; with one, {@link Familia#anuncia} or {@link Familia#pide}.
     */
    public static long pide(UUID u, Object conexion) {
        long t = secuencia().incrementAndGet();
        tomadas.put(u, t); // (cierre 26, §9.1) known to this plugin until it ends or the plugin closes
        pedidas().compute(u, (k, e) -> {
            if (e == null) return new Object[] {t, 0L, conexion, t, t};
            boolean otra = conexion != null && e[CONEXION] != null && e[CONEXION] != conexion;
            return new Object[] {t, otra ? (Object) 0L : e[PUBLICADA], conexion != null ? conexion : e[CONEXION], t, t};
        });
        return t;
    }

    /**
     * (T1 cierre faseB4-22, plan v3 R1) True while {@code turno} (what {@link #pide}, {@link Familia#anuncia} or
     * {@link Familia#pide} returned) is the player's last screen request, by any family of any plugin and by any
     * route. What a REQUEST checks before it
     * publishes, together with its own player object (it must still be on the connection that made it). The id of
     * the screen on display is vigente again after a later request ended with nothing to show ({@link #desiste}):
     * its clicks then check {@link #enPantalla}, and whatever it had started before, {@link #generacion}.
     */
    public static boolean vigente(UUID u, long turno) {
        if (turno <= 0) return false;
        Object[] e = pedidas().get(u);
        return e != null && n(e, PEDIDA) == turno;
    }

    /**
     * (plan v3 R4) The screen of request {@code turno} was ordered on the player's client and the order was accepted
     * (the mod was told to open it, FancyMenu was told, the chest or the chat listing went out): from here it is the
     * screen he has. Only while that request is still vigente; false otherwise (nothing may be published then).
     */
    public static boolean publicada(UUID u, long turno) {
        tomadas.remove(u, turno);
        if (!vigente(u, turno)) return false;
        pedidas().computeIfPresent(u, (k, e) -> n(e, PEDIDA) == turno ? con(e, turno, turno) : e);
        return true;
    }

    /**
     * (plan v3 R3) Request {@code turno} ends with NOTHING to show (a read that failed and only says so by chat, a
     * request dropped, a fallback that only spoke by chat): only when it is still his LAST request and no screen was
     * ordered for it, the screen that was on display is his current request again. True when it did. Its clicks are
     * admitted again ({@link #enPantalla}); what that screen had started before is old ({@link #generacion}).
     */
    public static boolean desiste(UUID u, long turno) {
        tomadas.remove(u, turno);
        boolean[] hecho = {false};
        if (turno > 0) pedidas().computeIfPresent(u, (k, e) -> {
            if (n(e, PEDIDA) != turno || n(e, PUBLICADA) == turno) return e;
            hecho[0] = true;
            return con(e, n(e, PUBLICADA), n(e, PUBLICADA));
        });
        return hecho[0];
    }

    /**
     * (plan v3 R1, R5) The screen of request {@code turno} is known to be GONE from the client (its visit of the mod
     * ended, its failed opening had nothing to show): it is no longer the screen on display nor his current request,
     * and nothing is revived in its place.
     */
    public static void retira(UUID u, long turno) {
        tomadas.remove(u, turno);
        if (turno > 0) pedidas().computeIfPresent(u, (k, e) -> {
            boolean pub = n(e, PUBLICADA) == turno, ped = n(e, PEDIDA) == turno;
            return pub || ped ? con(e, ped ? 0 : n(e, PEDIDA), pub ? 0 : n(e, PUBLICADA)) : e;
        });
    }

    /**
     * (cierre faseB4-24, H126-H129) The screen of request {@code turno} left the client but the request itself is not
     * over: an opening the mod was told to show failed (the client got {@code cierra}) and its fallback is about to
     * run. It is no longer the screen on display ({@code publicada = 0} when it was) while it stays his current
     * request, so its fallback can still publish ({@link #publicada}) or end with nothing to show ({@link #desiste},
     * which then gives back NO screen: nothing of before is on the client any more). A later request that desists
     * meanwhile cannot revive it either.
     */
    /**
     * (cierre 26, plan v3 §9.1) The last request THIS plugin took for each player ({@link #pide}, also through
     * {@link Familia#anuncia}/{@link Familia#pide}) that has not ended by {@link #publicada}, {@link #desiste} or
     * {@link #retira}. Static: every plugin has its own copy of this class, so this record is this plugin's alone. A
     * request still reading its data (its first read, a deferred fallback) when the plugin closes is ended here by
     * identity ({@link #desisteTodas}), so the view of another plugin it had suspended is his again.
     */
    private static final Map<UUID, Long> tomadas = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * (cierre 26, plan v3 §9.1) The plugin closes: every request it took and did not end gives the turn back
     * ({@link #desiste}: only one still current and never published; a published or superseded one is untouched).
     * {@link #cierraTodo} calls it; a plugin whose adapter is off calls it from its own close. Idempotent.
     */
    public static void desisteTodas() {
        for (Map.Entry<UUID, Long> e : new java.util.ArrayList<>(tomadas.entrySet())) desiste(e.getKey(), e.getValue());
        tomadas.clear();
    }

    /**
     * (cierre 26, plan v3 §9.4) Login {@code conexion} of {@code u} joined (the bindings call it at the join itself). A
     * screen the ledger has as published for an EARLIER connection is not on this client: it stops being his screen
     * ({@code publicada = 0}, a new generation), so no click, command or repaint of the new login can take it as its
     * origin, while the first action of that login takes no turn. A request of the earlier login still reading stays
     * (it checks its own player object before it publishes). Nothing changes when the entry is this login's own or
     * either connection cannot be named.
     */
    public static void conexionNueva(UUID u, Object conexion) {
        if (conexion == null) return;
        // (cierre 30, plan v3 §13.11) the entry is handed to the NEW connection too: the earlier login's late quit then
        // leaves it alone, and the new login's own quit removes it (it never keeps the channel of before)
        pedidas().computeIfPresent(u, (k, e) -> {
            if (e[CONEXION] == null || e[CONEXION] == conexion) return e;
            Object[] x = n(e, PUBLICADA) == 0 ? e.clone() : con(e, n(e, PEDIDA), 0);
            x[CONEXION] = conexion;
            return x;
        });
    }

    static void suelta(UUID u, long turno) {
        boolean[] sigue = {false};
        if (turno > 0) pedidas().computeIfPresent(u, (k, e) -> {
            if (n(e, PUBLICADA) != turno) return e;
            sigue[0] = n(e, PEDIDA) == turno;
            return con(e, n(e, PEDIDA), 0);
        });
        // (cierre 27, §10.9, H249) still his current request and no longer published: it is pending again for this
        // plugin's close (its fallback may defer), so the close gives its turn back by identity
        if (sigue[0]) tomadas.put(u, turno);
    }

    /**
     * (cierre 27, plan v3 §10.9, H250-H252) The last request this plugin took for {@code u} was handed to an interface
     * outside these screens (another plugin's menu, a shop command): it ends for this plugin's close (nothing is given
     * back there) while it stays his current request, so the view of before remains suspended (R3).
     */
    public static void delegada(UUID u) {
        tomadas.remove(u);
    }

    /**
     * (plan v3 R1, R6) True while the screen of request {@code turno} is the one the player HAS and nothing else is
     * being asked for him: what a click of a published view checks (with its own player object) before anything runs.
     */
    public static boolean enPantalla(UUID u, long turno) {
        if (turno <= 0) return false;
        Object[] e = pedidas().get(u);
        return e != null && n(e, PEDIDA) == turno && n(e, PUBLICADA) == turno;
    }

    /** (plan v3 R1) The id of the screen the server ordered last for {@code u} on this connection (0: none). */
    public static long publicada(UUID u) {
        Object[] e = pedidas().get(u);
        return e == null ? 0 : n(e, PUBLICADA);
    }

    /**
     * (plan v3 R1, R7) A value that changes with every request, publication, {@link #desiste} and {@link #retira} of
     * {@code u}. Work a published
     * view starts (a repaint, a page of data, the answer of an action) takes it as it starts and publishes only
     * while it is unchanged: a request that came and went in between makes that work old, also when the view is his
     * current one again.
     */
    public static long generacion(UUID u) {
        Object[] e = pedidas().get(u);
        return e == null ? 0 : n(e, GEN);
    }

    /**
     * (plan v3 R1) The connection {@code conexion} of {@code u} ended and it was the one the platform had for him:
     * his entry goes when it belongs to that connection or either is unknown.
     */
    private static void olvidaPedidas(UUID u, Object conexion) {
        boolean[] fuera = {false};
        pedidas().computeIfPresent(u, (k, e) -> {
            if (conexion != null && e[CONEXION] != null && e[CONEXION] != conexion) return e;
            fuera[0] = true;
            return null;
        });
    }

    /**
     * (plan v2 R1) The instance fields that lead from {@code c} to a field of type {@code meta} in at most
     * {@code saltos} steps (breadth first over the class and its superclasses, never through JDK, netty or Bukkit
     * types), made accessible; null when there is none. The bindings find the netty channel of a connection with it,
     * by what each field holds and never by its name (the names change with the server's mappings).
     */
    public static java.lang.reflect.Field[] busca(Class<?> c, Class<?> meta, int saltos) {
        Map<Class<?>, java.lang.reflect.Field[]> nivel = new LinkedHashMap<>();
        nivel.put(c, new java.lang.reflect.Field[0]);
        Set<Class<?>> vistos = new java.util.HashSet<>();
        vistos.add(c);
        for (int n = 1; n <= saltos && !nivel.isEmpty(); n++) {
            Map<Class<?>, java.lang.reflect.Field[]> sig = new LinkedHashMap<>();
            for (Map.Entry<Class<?>, java.lang.reflect.Field[]> e : nivel.entrySet()) {
                for (java.lang.reflect.Field f : campos(e.getKey())) {
                    Class<?> t = f.getType();
                    boolean llega = meta.isAssignableFrom(t);
                    if (!llega && (n == saltos || !seSigue(t) || vistos.contains(t))) continue;
                    if (!f.trySetAccessible()) continue;
                    java.lang.reflect.Field[] r = Arrays.copyOf(e.getValue(), n);
                    r[n - 1] = f;
                    if (llega) return r;
                    vistos.add(t);
                    sig.put(t, r);
                }
            }
            nivel = sig;
        }
        return null;
    }

    /** Instance fields of {@code c} and its superclasses that hold an object; a class whose fields cannot be read has none. */
    private static java.util.List<java.lang.reflect.Field> campos(Class<?> c) {
        java.util.List<java.lang.reflect.Field> l = new java.util.ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                for (java.lang.reflect.Field f : k.getDeclaredFields())
                    if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive() && !f.getType().isArray()) l.add(f);
            } catch (RuntimeException | LinkageError e) {
                // a field type that is not on this server (an optional dependency): this class is not on the way
            }
        }
        return l;
    }

    /** A type worth looking into: a class of the server itself, never the JDK's, a library's or Bukkit's. */
    private static boolean seSigue(Class<?> t) {
        String n = t.getName();
        return !t.isInterface() && !t.isEnum() && !n.startsWith("java.") && !n.startsWith("javax.") && !n.startsWith("jdk.") && !n.startsWith("sun.")
                && !n.startsWith("io.netty.") && !n.startsWith("com.google.") && !n.startsWith("com.mojang.") && !n.startsWith("org.bukkit.")
                && !n.startsWith("it.unimi.") && !n.startsWith("org.apache.") && !n.startsWith("org.slf4j.");
    }

    /** The arguments without their attempt or visit mark. */
    public static String[] sinMarca(String[] args) {
        return intentoDe(args) == null && visitaDe(args) == null ? args : Arrays.copyOf(args, args.length - 1);
    }

    /**
     * True when the last argument starts like a mark ({@code x3:}) and is neither of this version's: the command of a
     * mod that speaks another version. The plugin refuses it; it must never run as the same words without a mark
     * (Codex T1 r2 #5).
     */
    public static boolean marcaAjena(String[] args) {
        // (cierre faseB4-4 #8) any case: «X3:…» is never this version's mark either, and never runs as the same words
        return args != null && args.length > 0 && args[args.length - 1] != null && args[args.length - 1].regionMatches(true, 0, "x3:", 0, 3)
                && intentoDe(args) == null && visitaDe(args) == null;
    }

    /** A new family of this plugin. Call before any player uses it. */
    public Familia familia(String id, Limites lim, Respaldo respaldo) {
        if (familias.containsKey(id)) throw new IllegalArgumentException("familia repetida: " + id);
        Familia f = new Familia(id, lim, respaldo);
        familias.put(id, f);
        return f;
    }

    // ───────────────────────────── fed by the platform binding ─────────────────────────────

    /** The client registered {@code sc:x3} on this connection (or the plugin was reloaded with him online). */
    public void canalRegistrado(UUID u) {
        long g = generaciones.merge(u, 1L, Long::sum);
        long ahora = relojMs.getAsLong();
        for (Familia f : familias.values()) {
            f.olvidaConexion(u, true); // a new connection of his: the chat reaches him
            f.srv.canalRegistrado(u, ahora, g);
            f.repasa(u); // (plan v3 R5) the visit of before the registration is over
        }
    }

    /**
     * (cierre faseB4-11 #1/#2, faseB4-15) The player joined, or is online and owed something (any client, with or without
     * x3): every line owed to him that this connection is not already writing is sent now through {@code envio}, the
     * checked send to the connection the caller holds (the one of the join itself: a lookup by UUID may not find him
     * yet; null when it takes no messages). Each line leaves the queue only when its write was confirmed; a refusal
     * keeps it and everything after it for the next call (the binding calls again every second, and so does a channel
     * registration).
     */
    public void entra(UUID u, Envio envio) {
        despacha(u, envio, true); // (plan v2 R9) the binding's own retry: what is retained is written again too
    }

    /** A pass the adapter starts itself: it writes what is PENDIENTE, never what is RETENIDA ({@link #despacha(UUID, Envio, boolean)}). */
    private void despacha(UUID u, Envio envio) {
        despacha(u, envio, false);
    }

    /**
     * (cierre faseB4-15) One chat line owed to a player: an answer of a family's attempt he never saw ({@code fam} and
     * its {@code intento}) or a line of the plugin's own ({@link #debe}). {@code vuelo}: the token of its last write,
     * while that write has been neither confirmed nor refused; {@code enlace}: the connection that write went to, while
     * that connection is not known to have ended ({@link #sale}). Both set = the line is BEING WRITTEN ({@link #enCurso}).
     */
    private static final class Linea {
        final Familia fam;
        final String intento, texto;
        Object vuelo, enlace;
        boolean dicha;
        /** (plan v2 R9) {@link #PENDIENTE}, {@link #EN_VUELO} or {@link #RETENIDA}: changed on the server thread only. */
        byte estado = PENDIENTE;
        /** The link its last consecutive failed writes went to, and how many they are. */
        Object falloEn;
        int fallos;

        Linea(Familia fam, String intento, String texto) {
            this.fam = fam;
            this.intento = intento;
            this.texto = texto;
        }
    }

    /**
     * (plan v2 R9) The states of an owed line. PENDIENTE: to be written by the next pass (a new line, one whose write
     * failed ONCE on the link he still has, one whose link ended while another was already open). EN_VUELO: a write of
     * it is pending on a link not known to have ended. RETENIDA: kept for his return (no link, his link ended, or two
     * consecutive writes to the same link failed): written again only by a pass the binding asks for ({@link #entra}:
     * his join, the retry of every second, the close). A result the transport already told and the server thread has
     * not applied yet changes nothing: the line is EN_VUELO until {@link #resuelve} runs. BOTH limits of the queue
     * count RETENIDA lines only.
     */
    private static final byte PENDIENTE = 0, EN_VUELO = 1, RETENIDA = 2;

    /**
     * (cierre faseB4-14, faseB4-15) THE queue of chat lines owed to each player, oldest first, in this instance's memory:
     * the answers he never saw and the plugin's own lines ({@link #debe}: the result of something that ended after he
     * left, a prize whose screen was never shown). A line leaves it only when the transport CONFIRMED the write of its
     * own packet ({@link #confirma}); written and not answered yet it stays here, tied to the connection it was written
     * to: (cierre faseB4-16) that connection is never written the same line again (no timer gives a write up), and any
     * other connection of his is written it at once (his return, the close of the plugin). What is NOT being written
     * (retained for his return) is kept up to {@link #POR_FUENTE} lines per family (and as many of the plugin's own) for
     * the last {@link #JUGADORES} players ({@link #recorta}); a line being written is never cut by either limit.
     */
    private final LinkedHashMap<UUID, java.util.List<Linea>> cola = new LinkedHashMap<>();
    static final int POR_FUENTE = 8, JUGADORES = 512;
    /**
     * (cierre faseB4-16) Connections the binding said ended ({@link #sale}): never written to again, whatever hands
     * them back. Weak: each one is forgotten with its own connection object.
     */
    private final Set<Object> acabados = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());
    /** > 0 while a {@link Respaldo} runs: {@link #debe} only queues then (the fallback must not send through the adapter). */
    private int enRespaldo;
    /** Players with lines queued while a fallback ran: sent by the next {@link #tick} (or by {@link #cierraTodo}). */
    private final Set<UUID> porDespachar = new LinkedHashSet<>();

    /** The checked send to the connection the player has now, or null (none, or the platform could not tell). */
    private Envio porPlataforma(UUID u) {
        try {
            return plataforma.enlace(u);
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    /**
     * (T1 cierre faseB4-19) One write of a line (its token, {@link Linea#vuelo}). Its result is kept IN it the moment
     * the transport tells, on whatever thread: {@code ok} null = not known yet. Only the server thread changes the queue;
     * it reads this result wherever it decides about the line (does it take room, is it written again, does it leave),
     * so a result that came between two ticks is never taken for a write still pending.
     */
    private static final class Ficha {
        volatile Boolean ok;
    }

    /** The result of the line's last write already told by the transport (null: no write, or not known yet). */
    private static Boolean sabido(Linea x) {
        return x.vuelo instanceof Ficha f ? f.ok : null;
    }

    /** (T1 cierre faseB4-19) Server thread: the known results of {@code u}'s writes are applied now, oldest line first. */
    private void aplicaSabidos(UUID u) {
        java.util.List<Linea> l = cola.get(u);
        if (l == null) return;
        for (Linea x : new java.util.ArrayList<>(l)) {
            Boolean s = sabido(x);
            if (s != null) resuelve(u, x, x.vuelo, s);
        }
    }

    private Linea encola(UUID u, Familia fam, String intento, String texto) {
        Linea x = new Linea(fam, intento, texto);
        cola.computeIfAbsent(u, k -> new java.util.ArrayList<>()).add(x);
        return x;
    }

    /**
     * (plan v2 R9) Server thread: THE one transition of a write's result, whatever path brings it (told inside the
     * write, told later on the server thread, recorded off it and applied by the tick, the close or the next pass).
     * Only the line's LAST write counts. Written: the line leaves the queue and, when it is an attempt's answer, its
     * family is told he saw it. Failed: the FIRST failure on a link he still has leaves it PENDIENTE (his player is
     * noted: the pass that follows writes it again); the second consecutive one on that same link, or a failure with
     * no such link, makes it RETENIDA (cut to the limits at the end of the pass or tick). A failure that comes after
     * its link ended changes nothing: {@link #sale} already classed the line.
     */
    private void resuelve(UUID u, Linea x, Object ficha, boolean ok) {
        if (x.vuelo != ficha) return;
        Object en = x.enlace;
        x.vuelo = null;
        x.enlace = null;
        if (ok) {
            x.dicha = true;
            java.util.List<Linea> l = cola.get(u);
            if (l != null) {
                l.remove(x);
                if (l.isEmpty()) cola.remove(u);
            }
            if (x.fam != null) x.fam.visto0(u, x.intento);
            return;
        }
        if (x.estado != EN_VUELO) return;
        boolean vivo = en != null && !acabados.contains(en);
        if (vivo && x.falloEn != en) {
            x.falloEn = en;
            x.fallos = 1;
        } else x.fallos++;
        if (vivo && x.fallos < 2) {
            x.estado = PENDIENTE;
            porDespachar.add(u);
        } else {
            x.estado = RETENIDA;
            porRecortar.add(u);
        }
    }

    /** (plan v2 R9) Players with a line that became RETENIDA outside a pass: cut to the limits by {@link #recortaDebidos}. */
    private final Set<UUID> porRecortar = new LinkedHashSet<>();

    private void recortaDebidos() {
        if (porRecortar.isEmpty()) return;
        java.util.List<UUID> us = new java.util.ArrayList<>(porRecortar);
        porRecortar.clear();
        for (UUID u : us) recorta(u);
    }

    /**
     * (cierre faseB4-15, faseB4-16, plan v2 R9) Main thread: one pass over the lines owed to {@code u}, in order,
     * through the connection of {@code envio}. A line with a write pending on this very connection is left to that
     * write, however long it takes: one write per line and connection, so a slow link never gets a second copy. One
     * whose pending write went to ANOTHER connection is written to this one now. PENDIENTE lines are written by every
     * pass; RETENIDA ones only when {@code externo} (the binding asks: his join, the retry of every second, the
     * close), so a line that failed twice on a link is never written to it again within the tick, whatever else is
     * queued for him meanwhile. Each write is tied to the connection with a new token; its result comes back through
     * {@link #resuelve} (now or later). Without a connection that takes messages ({@code envio} null, or one that
     * ended) nothing is written and what was PENDIENTE is RETENIDA. The limits are applied at the end, to RETENIDA
     * lines only. Never throws.
     */
    private void despacha(UUID u, Envio envio, boolean externo) {
        if (cola.get(u) == null) return;
        if (cerrando && !pasadaFinal) return; // (plan v3 §6.5, H145) the close has ONE pass: cierraTodo's
        if (enRespaldo > 0) { // called from a fallback: nothing is sent from inside it
            porDespachar.add(u);
            return;
        }
        aplicaSabidos(u); // a write already answered is not pending: a success leaves, a failure is classed
        java.util.List<Linea> l = cola.get(u);
        if (l == null) return;
        Object en;
        try {
            en = envio == null ? null : envio.enlace();
        } catch (RuntimeException | LinkageError e) {
            en = null;
        }
        if (en == null || acabados.contains(en)) {
            for (Linea x : l) if (x.estado == PENDIENTE) x.estado = RETENIDA;
            recorta(u);
            return;
        }
        for (Linea x : new java.util.ArrayList<>(l)) {
            if (x.vuelo != null) {
                // its result came while this loop ran (T1 cierre faseB4-19/20): applied now, whatever connection that
                // write went to (an earlier one's late «written» takes the line out before it is written to this one)
                Boolean s = sabido(x);
                if (s != null) resuelve(u, x, x.vuelo, s);
            }
            if (x.dicha) continue;
            if (x.estado == EN_VUELO && x.enlace == en) continue; // this connection is writing it
            if (x.estado == RETENIDA && !externo) continue; // waits for the binding's own retry
            Ficha ficha = new Ficha();
            x.vuelo = ficha;
            x.enlace = en;
            x.estado = EN_VUELO;
            try {
                envio.dice(x.texto, ok -> llega(u, x, ficha, Boolean.TRUE.equals(ok)));
            } catch (RuntimeException | LinkageError e) {
                resuelve(u, x, ficha, false);
            }
        }
        porRecortar.remove(u);
        recorta(u);
    }

    /**
     * (T1 cierre faseB4-18) Results of writes that came off the server thread, in the order they came: {player, line,
     * token, written}. Recorded the moment the transport tells; the server thread applies them ({@link #aplicaLlegados})
     * at every tick and at the close.
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<Object[]> llegados = new java.util.concurrent.ConcurrentLinkedQueue<>();

    /**
     * (T1 cierre faseB4-18) Any thread: the write {@code ficha} of line {@code x} ended with {@code ok}. (T1 cierre
     * faseB4-19) Kept in the write itself first, so the server thread sees it wherever it looks at the line. On the
     * server thread it is applied at once ({@link #resuelve}); off it, recorded for the server thread.
     */
    private void llega(UUID u, Linea x, Ficha ficha, boolean ok) {
        if (ficha.ok == null) ficha.ok = ok; // one result per write: the first one told
        boolean servidor;
        try {
            servidor = plataforma.enHiloServidor();
        } catch (RuntimeException | LinkageError e) {
            servidor = false; // never touched off its thread: recorded, applied by the server thread
        }
        if (servidor) resuelve(u, x, ficha, ficha.ok);
        else llegados.add(new Object[] {u, x, ficha, ok});
    }

    /** (T1 cierre faseB4-18) Server thread: the results recorded off it, applied now, oldest first ({@link #resuelve}). */
    private void aplicaLlegados() {
        for (Object[] r; (r = llegados.poll()) != null; ) resuelve((UUID) r[0], (Linea) r[1], r[2], ((Ficha) r[2]).ok);
    }

    /**
     * (cierre faseB4-14, faseB4-15, faseB4-16, plan v2 R9) BOTH limits of the queue apply only to the lines RETENIDA
     * for the player's return, never to one being written or waiting for its second write, whoever's it is: of what
     * {@code u} has retained, the oldest {@link #POR_FUENTE} per family and as many of the plugin's own; and retained
     * lines are kept for the last {@link #JUGADORES} players only (counted from the last time a line of theirs was
     * retained: {@code u} is the newest): beyond that the oldest players lose their retained lines, and keep in the
     * queue whatever is not retained.
     */
    private void recorta(UUID u) {
        if (cerrando) return; // (plan v3 R9) the close offers every owed line a last write before any limit
        java.util.List<Linea> l = cola.get(u);
        if (l != null) {
            Map<Object, Integer> n = new HashMap<>();
            boolean alguna = false;
            for (java.util.Iterator<Linea> it = l.iterator(); it.hasNext(); ) {
                Linea x = it.next();
                if (x.estado != RETENIDA) continue;
                if (n.merge(x.fam == null ? this : x.fam, 1, Integer::sum) > POR_FUENTE) it.remove();
                else alguna = true;
            }
            if (l.isEmpty()) cola.remove(u);
            else if (alguna) { // lines of his are retained: he is the last player of the queue
                cola.remove(u);
                cola.put(u, l);
            }
        }
        if (cola.size() <= JUGADORES) return;
        // (T1 cierre faseB4-20) ONE classification decides both how many players are over the limit and which lines go
        java.util.List<java.util.List<Linea>> duenos = new java.util.ArrayList<>(), retenidas = new java.util.ArrayList<>();
        for (java.util.List<Linea> x : cola.values()) {
            java.util.List<Linea> r = new java.util.ArrayList<>();
            for (Linea y : x) if (y.estado == RETENIDA) r.add(y);
            if (r.isEmpty()) continue;
            duenos.add(x);
            retenidas.add(r);
        }
        for (int i = 0; i < duenos.size() - JUGADORES; i++) {
            java.util.Set<Linea> fuera = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            fuera.addAll(retenidas.get(i));
            duenos.get(i).removeIf(fuera::contains);
        }
        cola.values().removeIf(java.util.List::isEmpty);
    }

    /**
     * (cierre faseB4-14, faseB4-15) {@code linea} is owed to {@code u}: it joins his queue, after anything older, and
     * with {@code ahora} the queue is sent now through the checked send to the connection he has. It leaves the queue
     * only when the write of its own packet is confirmed; when the connection does not take it (he is gone, he is
     * leaving, the link is closed, the write failed), or with {@code ahora} false (called while he leaves), it waits for
     * the next {@link #entra} whose connection does (his join, the binding's retry every second). Called from a
     * {@link Respaldo} it only queues: the next tick sends. Main thread.
     */
    public void debe(UUID u, String linea, boolean ahora) {
        if (u == null || linea == null || linea.isBlank()) return;
        Linea x = encola(u, null, null, linea);
        if (cerrando) return; // (plan v3 §6.5) the close writes it, once, in its final pass
        if (ahora) despacha(u, porPlataforma(u));
        else {
            x.estado = RETENIDA; // he is leaving: kept for his return, within the limits
            recorta(u);
        }
    }

    /** (cierre faseB4-14) True while a chat line is still owed to {@code u} ({@link #debe}, or an answer he never saw). */
    public boolean debeAlgo(UUID u) {
        return cola.containsKey(u);
    }

    /** {@link #sale(UUID, Object)} when the binding cannot name the connection that ended. */
    public void sale(UUID u) {
        sale(u, null);
    }

    /**
     * The player's connection {@code enlace} ended (null: the binding cannot name it). (cierre faseB4-16) That
     * connection is never written to again, and every line of his with a write pending on it (on any, with
     * {@code enlace} null) counts as not sent from now: retained for his return within the limits, and written to his
     * next connection as soon as it comes, without waiting for the old write's answer. That answer still counts while
     * the line has not been written again: a late «written» takes the line out, a late failure changes nothing.
     */
    public void sale(UUID u, Object enlace) {
        sale(u, enlace, enlace, true);
    }

    /**
     * (plan v3 R1, R9) The end of one login of {@code u}, as the binding knows it. {@code enlace}: the chat link of
     * that login (what its {@link Envio#enlace} gave; null: it cannot be named). {@code conexion}: what
     * {@link Plataforma#conexion} named it by, read by the binding when that login JOINED (null: unknown).
     * {@code actual}: the object that left is the one the platform has for this UUID (false: the end of an EARLIER
     * login, told late, with another one already on). With {@code actual} everything of his in this adapter ends and
     * his entry in the ledger of requests goes. Without it only the queue learns that link ended: the lines it was
     * writing go to the login that is on at the next pass, and neither that login's requests nor its visits and
     * variables are touched.
     */
    public void sale(UUID u, Object enlace, Object conexion, boolean actual) {
        if (actual) tomadas.remove(u); // (cierre 26, §9.1) his ledger entry goes below
        if (enlace != null) acabados.add(enlace);
        Object otro = null;
        if (enlace != null) {
            try {
                Envio e = porPlataforma(u);
                otro = e == null ? null : e.enlace();
            } catch (RuntimeException | LinkageError e) {
                otro = null;
            }
            if (otro == enlace || (otro != null && acabados.contains(otro))) otro = null;
        }
        java.util.List<Linea> l = cola.get(u);
        if (l != null) for (Linea x : new java.util.ArrayList<>(l)) {
            // (cierre 26, §9.2) a late end (actual false) that cannot name its link owns no write: the login that is on
            // may be writing to its own link right now
            boolean enEl = x.estado == EN_VUELO && (enlace == null ? actual : x.enlace == enlace);
            // (T1 cierre faseB4-19) what the network already confirmed leaves before anything is counted as retained.
            // (cierre 25, H204) The result and the hand-over are ONE transition: a failure already told for a write of
            // the link that ended is no result to class (the link is gone, its budget is not touched); the line keeps
            // the identity of that link here and moves with it below, to the substitute when there is one
            Boolean s = sabido(x);
            if (s != null) {
                if (enEl && !s) x.vuelo = null;
                else {
                    resuelve(u, x, x.vuelo, s);
                    if (s) continue;
                    enEl = false;
                }
            }
            if (enEl) x.enlace = null; // its token stays: a late «written» still takes the line out until it is written again
            // (plan v3 §6.5, H144) with a substitute link open, ONLY what the ended link was writing moves to it. A
            // line already pending for the substitute (it failed there once) keeps its place and its budget: the
            // budget belongs to the link it failed on (falloEn), and the late end of another link never renews it
            if (otro != null) {
                if (!enEl) continue;
                x.estado = PENDIENTE;
                porDespachar.add(u);
            } else if (enEl || (actual && x.estado == PENDIENTE)) x.estado = RETENIDA;
            // (cierre 27, §10.8, H275) a late end (actual false) reclassifies only the writes of ITS link: a line already
            // pending for the login that is on (its first failure classed there) keeps its state and its place
        }
        if (actual) {
            retira(u, false); // (cierre18 #1) he is leaving: a chat line now reaches nobody, kept for his return
            olvidaPedidas(u, conexion);
        }
        recorta(u);
    }

    /**
     * (cierre faseB4-3 #1) The client withdrew {@code sc:x3} but is still connected: every visit and answer of this
     * plugin ends as on leaving, while the openings count shared by every plugin stays until the real disconnection
     * (cleared there, it could repeat a value an older read of another plugin still holds).
     */
    public void canalRetirado(UUID u) {
        retira(u, true); // (cierre faseB4-4 #7) still connected: what he did not see is said by chat now
    }

    /**
     * (T1 cierre faseB4-21, H87-H89) With {@code conectado} (the channel withdrawn, the game connection open) each
     * family keeps its record of the player's last opening asked ({@link Familia#ultimaApertura}, as the shared count it
     * is compared with stays too): an opening still reading its data when the channel went is still the last one he
     * asked, and when its read ends its {@link Familia#abre} completes it through the {@link Respaldo} (no capable mod
     * now). Only a newer request replaces it ({@link Familia#pide}: by any route, T1 cierre faseB4-22). On a real quit
     * it goes. (cierre 26, §9.1) Its announcement stays with it: the legacy {@link Familia#abre(UUID, String, Map)} of
     * that request completes the turn it took (the next request by any route replaces it, as before).
     */
    private void retira(UUID u, boolean conectado) {
        for (Familia f : familias.values()) {
            f.srv.sale(u);
            f.repasa(u); // (plan v3 R5) its visit ended here: that screen is no longer the one he has
            f.olvidaConexion(u, conectado);
            f.vars.remove(u);
            // (cierre 26, §9.1) a request still reading when the channel went keeps its announced turn: its legacy
            // abre(u, vista, vars) completes THAT request through the fallback. Only a real quit ends both
            if (!conectado) {
                f.anunciadas.remove(u);
                f.ultimas.remove(u);
            }
        }
    }

    /**
     * {@code x3 <family> <verb> …} typed by the player ({@code resto} = everything after {@code x3 }). False when the
     * family is not one of this plugin's (another plugin's adapter may own it).
     */
    public boolean orden(UUID u, String resto) {
        if (resto == null || resto.length() > 256) return false;
        String[] a = resto.trim().split(" ");
        if (a.length < 2) return false;
        Familia f = familias.get(a[0]);
        if (f == null) return false;
        if (VERBOS_DE_COMPRA.contains(a[1])) { // T1 carries no purchase: these never reach the library (§3a.2)
            plataforma.avisa(u, "Ahora no se puede.");
            return true;
        }
        if (a[1].equals("visto")) { // visto <conn> <visit> <attempt>: the mod showed that result on its screen
            if (a.length == 5 && X3.es(X3.HEX8, a[2]) && X3.es(X3.HEX8, a[3]) && X3.es(X3.HEX8, a[4])) f.visto(u, a[2] + "." + a[3], a[4]);
            return true;
        }
        f.srv.orden(u, Arrays.copyOfRange(a, 1, a.length), relojMs.getAsLong());
        f.repasa(u); // (plan v3 R5) the mod may have said its screen is gone («fuera», «menu»)
        return true;
    }

    /** Once per server tick. */
    public void tick() {
        // (T1 cierre faseB4-18) the write results the transport told since the last tick. (T1 cierre faseB4-22, H92) A
        // failure is not cut here: its player's queue is written again at once, to the connection he has, and cut
        // then ({@link #reenvia}), before anything else of this tick can apply a limit
        aplicaLlegados();
        reenvia();
        long ahora = relojMs.getAsLong();
        presupuesto.nuevoTick();
        for (Familia f : familias.values()) {
            try {
                f.srv.tick(ahora);
                f.repasaTodos(); // (plan v3 R5) visits that ended in this tick (expired, failed)
                f.sueltaResultados();
            } catch (RuntimeException | LinkageError e) {
                if (ahora - avisoErrorEn >= 60_000) { // never a line per tick
                    avisoErrorEn = ahora;
                    plataforma.registra("x3 " + f.id + ": " + e);
                }
            }
        }
        // (cierre faseB4-15) lines a fallback queued (debe from inside a Respaldo): sent now, outside it
        reenvia();
        recortaDebidos(); // (plan v2 R9) what became retained outside a pass, cut to the limits now
    }

    /**
     * Server thread, outside any fallback: every player noted in {@link #porDespachar} (a fallback queued a line for
     * him; (T1 cierre faseB4-22, H92) a write of his failed, {@link #aplica}) has his queue written now to the
     * connection he has, which applies the limit only to what that connection did not take.
     */
    private void reenvia() {
        if (porDespachar.isEmpty()) return;
        java.util.List<UUID> us = new java.util.ArrayList<>(porDespachar);
        porDespachar.clear();
        for (UUID u : us) despacha(u, porPlataforma(u));
    }

    /**
     * The plugin is being disabled: every opening still waiting is settled now. (cierre faseB4-15) Then EVERY line still
     * owed (the answers of the visits that end here, the older ones, the plugin's own lines of {@link #debe}, those a
     * fallback queued just now) is sent to whoever is connected: the next instance knows none of them. (cierre
     * faseB4-16) Once: a line the open connection is already writing is left to that write; one whose pending write
     * went to an earlier connection of his is written to the open one.
     */
    public void cierraTodo() {
        // (plan v3 R9) no limit cuts the queue from here: every line still owed is offered a last write below, also
        // one that failed twice and the ones queued behind it. What happens after that pass is the documented limit
        // of the queue (it lives in this instance's memory)
        cerrando = true;
        // (plan v3 §6.5, H145) results the transport already told are applied (a written line leaves, a failed one is
        // classed); nothing is written yet: the visits are settled first and every line gets its last write below
        aplicaLlegados();
        porDespachar.clear();
        for (Familia f : familias.values()) {
            try {
                f.srv.cierraTodo();
            } catch (RuntimeException | LinkageError e) {
                plataforma.registra("x3 " + f.id + " al cerrar: " + e);
            }
            // every visit ended there: the answers the mod had not shown join the queue of owed lines
            for (UUID u : new java.util.ArrayList<>(f.resultados.keySet())) f.olvidaConexion(u, true);
            // (cierre faseB4-24, H130) the screens those visits had on the clients are not on display any more: retired
            // from the shared ledger, so no other plugin (nor the next instance) takes them as live
            for (Map.Entry<UUID, Apertura> e : new java.util.ArrayList<>(f.abiertas.entrySet())) AdaptadorX3.retira(e.getKey(), e.getValue().turno);
            f.abiertas.clear();
        }
        // (cierre 26, §9.1) every request of this plugin still reading (a first read, a deferred fallback) ends here by
        // identity: its task dies with the plugin, so it gives the turn back to the view he had
        desisteTodas();
        enRespaldo = 0;
        // (T1 cierre faseB4-18) a write whose result already came (off the server thread, not applied yet) is no longer
        // pending: a known failure is written again just below, a known success leaves the queue. (T1 cierre faseB4-22,
        // H92) Applied without any cut ({@link #aplica}): every queue is written to its open link first
        aplicaLlegados();
        porDespachar.clear();
        // THE final pass, of the binding's kind (what is retained is offered to the open link too): each owed line
        // that the open link is not already writing gets exactly ONE write. (plan v3 §6.5, H145) A failure told
        // during or after it is not written again: that is the accepted limit of the close (F7)
        pasadaFinal = true;
        try {
            for (UUID u : new java.util.ArrayList<>(cola.keySet())) despacha(u, porPlataforma(u), true);
        } finally {
            pasadaFinal = false;
        }
        porDespachar.clear();
        porRecortar.clear();
    }

    /**
     * (plan v3 §6.5, H146-H147) The plugin starts to close: called BEFORE it hands over the lines it still owes
     * (known answers whose screen read is pending, results of claims). From here {@link #debe} only queues, no pass
     * writes and no limit cuts the queue; {@link #cierraTodo} then gives every owed line its one last write.
     * Idempotent; main thread.
     */
    public void empiezaCierre() {
        cerrando = true;
    }

    /** True only inside the final pass of {@link #cierraTodo}. */
    private boolean pasadaFinal;

    /** (plan v3 R9) True from {@link #empiezaCierre} or the start of {@link #cierraTodo}: {@link #recorta} does nothing any more. */
    private boolean cerrando;

    // ───────────────────────────── one family ─────────────────────────────

    public final class Familia {
        private final String id;
        private final Respaldo respaldo;
        private final ServidorX3 srv;
        /** What the plugin shows this player now: today's variables. */
        private final Map<UUID, Map<String, String>> vars = new HashMap<>();
        /**
         * Results of the connection, oldest first: {visit, attempt, state, text, key, seen}. {@code seen} is null until
         * the mod says it showed that result ({@code visto}). A result whose visit ended before that is said by chat
         * ({@link #sueltaResultados}): an answer is owed to the player until he saw it one way or the other.
         */
        private final Map<UUID, Deque<String[]>> resultados = new HashMap<>();
        /** Attempt ids admitted in the player's current visit: {visit, ids}. A new visit starts a new set. */
        private final Map<UUID, Object[]> intentos = new HashMap<>();
        /** Chest openings by id: whether it was a direct one (no capable mod) and whether it was already shown. */
        private final LinkedHashMap<String, boolean[]> cofres = new LinkedHashMap<>();
        private UUID abriendo;
        /** The turn of this family's last request of each player (asked or opened). */
        private final Map<UUID, Long> ultimas = new HashMap<>();
        /** Players whose last opening was announced ({@link #anuncia}) and not opened yet, with the turn it took. */
        private final Map<UUID, Long> anunciadas = new HashMap<>();
        /** (plan v3 R5) The opening whose {@link Respaldo} is running now (null: none). */
        private Apertura enCurso;
        /** (plan v3 R5) How the {@link Respaldo#abre} running now said it ends: it drew (the default), it reads first, it only spoke by chat. */
        private int fin;
        private static final int DIBUJA = 0, APLAZA = 1, SIN_PANTALLA = 2;
        /** (plan v3 R5) True once the fallback running now published its own screen ({@link #publicada}). */
        private boolean emitida;
        /** (plan v3 R5) The opening each player has on his client as a visit of this family (asked of the mod, not ended). */
        private final Map<UUID, Apertura> abiertas = new HashMap<>();

        /** The connection the player has now, as the platform names it; null: none, or it cannot be told. */
        private Object conexion(UUID u) {
            try {
                return plataforma.conexion(u);
            } catch (RuntimeException | LinkageError e) {
                return null;
            }
        }

        /** True while {@code ap} was asked on the connection the player has now (one that could not be named counts). */
        private boolean suya(UUID u, Apertura ap) {
            Object c = ap.conexion == null ? null : conexion(u);
            return ap.conexion == null || c == null || ap.conexion == c;
        }

        /**
         * (plan v3 R5) Inside {@link Respaldo#abre} or {@link Respaldo#liquida} only: the opening that fallback
         * completes (its turn, what the plugin gave it). A fallback that starts a read carries THIS turn to its
         * publication, never the turn the player has by then.
         */
        public Apertura enRespaldo() {
            return enCurso;
        }

        /**
         * (plan v3 R5) Inside {@link Respaldo#abre} only: this fallback does not draw now, it starts a read and
         * publishes when it ends. The library then leaves its opening alone: the fallback ends it itself, with
         * {@link #publicada} once its screen's order was accepted or {@link #desiste} when there is nothing to show
         * (a failed read, he left, a newer request, the plugin disabled).
         */
        public void aplaza() {
            fin = APLAZA;
        }

        /**
         * (plan v3 R5) Inside {@link Respaldo#abre} only: this fallback opened nothing, it settled and spoke by chat
         * (a prize already given, a read that could not start). The library ends its opening without a screen.
         */
        public void sinPantalla() {
            fin = SIN_PANTALLA;
        }

        /** (plan v3 R4) {@link AdaptadorX3#publicada(UUID, long)}; inside a fallback, for its own opening: it drew. */
        public boolean publicada(UUID u, long turno) {
            boolean ok = AdaptadorX3.publicada(u, turno);
            if (ok && enCurso != null && enCurso.turno == turno) emitida = true;
            return ok;
        }

        /** (plan v3 R3) {@link AdaptadorX3#desiste(UUID, long)}. */
        public boolean desiste(UUID u, long turno) {
            return AdaptadorX3.desiste(u, turno);
        }

        /**
         * (plan v3 R5) The opening of the player's live or loading visit of this family (null: none): what
         * {@link #abre} made for it. A plugin knows «its» visit by this object.
         */
        public Apertura apertura(UUID u) {
            return srv.marca(u) instanceof Apertura a ? a : null;
        }

        /**
         * (plan v3 R5) An opening ends with no screen of its own (its fallback only spoke by chat, or could not be
         * shown): while it is still his current request, one that never reached the mod gives the turn back to the
         * screen he had ({@link AdaptadorX3#desiste}); one the mod was told to open replaced that screen on the
         * client, so nothing is his screen now ({@link AdaptadorX3#retira}).
         */
        private void acaba(UUID u, Apertura ap) {
            if (ap.alMod) AdaptadorX3.retira(u, ap.turno);
            else AdaptadorX3.desiste(u, ap.turno);
        }

        /** (plan v3 R5) {@link Respaldo#liquida} for {@code ap}, once, and the end of that opening. */
        private void liquidaUna(UUID u, String vista, Apertura ap) {
            enRespaldo++;
            Apertura antes = enCurso;
            enCurso = ap;
            try {
                respaldo.liquida(u, vista, ap);
            } catch (RuntimeException | LinkageError e) {
                plataforma.registra("x3 " + id + " al liquidar " + vista + ": " + e);
            } finally {
                enRespaldo--;
                enCurso = antes;
            }
            if (ap != null) acaba(u, ap);
        }

        /**
         * (plan v3 R5) The visit this family had on {@code u}'s client is no longer its live or loading one (it
         * expired, the mod said «fuera», the channel went, another opening of this plugin took its place): that
         * screen is not the one he has any more.
         */
        private void repasa(UUID u) {
            Apertura ap = abiertas.get(u);
            if (ap == null || srv.marca(u) == ap) return;
            abiertas.remove(u);
            AdaptadorX3.retira(u, ap.turno);
        }

        /**
         * (cierre 30, plan v3 §13.10) The live visit of {@code u} is still the screen the shared ledger has as published:
         * a visit only SUSPENDED (another request reading) keeps its publication; one whose publication another adapter
         * replaced does not. A visit with no opening of ours as its mark keeps the rule of before.
         */
        private boolean publicadaViva(UUID u) {
            Object m = srv.marca(u);
            return !(m instanceof Apertura ap) || AdaptadorX3.publicada(u) == ap.turno;
        }

        private void repasaTodos() {
            if (abiertas.isEmpty()) return;
            for (UUID u : new java.util.ArrayList<>(abiertas.keySet())) repasa(u);
        }

        /** (cierre18 #1) Told when the player saw the answer of an attempt: see {@link #alVer}. */
        private java.util.function.BiConsumer<UUID, String> alVer;

        private Familia(String id, Limites lim, Respaldo respaldo) {
            this.id = id;
            this.respaldo = respaldo;
            this.srv = new ServidorX3(id, lim, new ServidorX3.Familia() {
                @Override
                public String instantanea(UUID u, String vista) {
                    Map<String, String> v = vars.get(u);
                    return v == null ? null : json(u, v);
                }

                @Override
                public Cotizacion cotiza(UUID u, String visita, String producto, String huella, int cantidad, String vale, long caduca) {
                    return null;
                }

                @Override
                public ServidorX3.Resultado cobra(UUID u, Cotizacion c, String op) {
                    return ServidorX3.Resultado.no("cerrado");
                }
            }, new ServidorX3.Salida() {
                @Override
                public void envia(UUID u, String nombre, String valor) {
                    plataforma.envia(u, (id + "\n" + nombre + "\n" + valor).getBytes(StandardCharsets.UTF_8));
                }

                @Override
                public void cofre(UUID u, String vista, String apertura) {
                    cofre(u, vista, apertura, null);
                }

                /**
                 * (plan v3 R5) One attempt of the chest of opening {@code marca} (the {@link Apertura} its
                 * {@link Familia#abre} made, carried by the library with the visit and with every retry). The player
                 * may SEE its fallback only while that opening is still his last screen request, on the connection it
                 * was asked on and, for a failed opening, with no inventory open (another plugin's chest may be there
                 * by now): then {@link Respaldo#abre}, which ends as it says ({@link Familia#aplaza},
                 * {@link Familia#sinPantalla}; else it drew). Otherwise the opening ends with
                 * {@link Respaldo#liquida}: the plugin settles and owes by chat, and nothing is opened.
                 */
                @Override
                public void cofre(UUID u, String vista, String apertura, Object marca) {
                    boolean[] c = cofres.computeIfAbsent(apertura, k -> new boolean[] {u.equals(abriendo), false});
                    while (cofres.size() > COFRES_RECORDADOS) cofres.remove(cofres.keySet().iterator().next());
                    if (c[1]) return; // each opening id is shown once (CONTRATO §3.3)
                    boolean fallida = !c[0];
                    Apertura ap = marca instanceof Apertura x ? x : null;
                    if (ap != null) abiertas.remove(u, ap); // its visit is over: from here the opening is its fallback
                    // (cierre faseB4-24, H126-H129) an opening the mod was told to show is gone from the client from
                    // here (it got «cierra»): its fallback completes the request, but nothing of it is on display
                    // meanwhile, so a deferred fallback that fails (or a later request that desists) gives back no screen
                    if (ap != null && ap.alMod) suelta(u, ap.turno);
                    // (cierre faseB4-24, H131-H134) the plugin is closing: no fallback is drawn any more (its screens
                    // go away with it, and several plugins drop their family before closing, so their fallback would
                    // return having drawn nothing): every pending opening ends by liquida
                    boolean visible = !cerrando && ap != null && vigente(u, ap.turno) && suya(u, ap) && (!fallida || !plataforma.inventarioAbierto(u));
                    if (!visible) {
                        c[1] = true;
                        liquidaUna(u, vista, ap);
                        return;
                    }
                    enRespaldo++; // (cierre faseB4-15) a line it owes (debe) is only queued while it runs
                    Apertura antes = enCurso;
                    int finAntes = fin;
                    boolean emitidaAntes = emitida;
                    enCurso = ap;
                    fin = DIBUJA;
                    emitida = false;
                    int como;
                    boolean emitio;
                    try {
                        respaldo.abre(u, vista, fallida);
                    } catch (RuntimeException | LinkageError e) {
                        // a throw is retried by the library (3 times in all); one that came AFTER the fallback ordered
                        // its screen is not: that screen is out, and running it again would open it twice
                        if (!emitida) throw e;
                        plataforma.registra("x3 " + id + " tras abrir " + vista + ": " + e);
                    } finally {
                        como = fin;
                        emitio = emitida;
                        enRespaldo--;
                        enCurso = antes;
                        fin = finAntes;
                        emitida = emitidaAntes;
                    }
                    c[1] = true;
                    if (emitio || como == APLAZA) return; // published by itself, or it ends itself when its read does
                    if (como == SIN_PANTALLA) acaba(u, ap);
                    else AdaptadorX3.publicada(u, ap.turno); // it drew at once: that is the screen he has now
                }

                /**
                 * (plan v3 R5) The chest of opening {@code marca} will never be shown: the library gave it up after
                 * its last throw, or dropped it while it waited (he left, a newer opening took its place). The
                 * opening still ends, once: {@link Respaldo#liquida}.
                 */
                @Override
                public void abandona(UUID u, String vista, String apertura, Object marca) {
                    boolean[] c = cofres.computeIfAbsent(apertura, k -> new boolean[] {false, false});
                    if (c[1]) return;
                    c[1] = true;
                    Apertura ap = marca instanceof Apertura x ? x : null;
                    if (ap != null) abiertas.remove(u, ap);
                    liquidaUna(u, vista, ap);
                }
            }, registro, presupuesto, () -> relojMs.getAsLong() * 1_000_000L);
        }

        public String id() {
            return id;
        }

        /**
         * (cierre18 #1) {@code c} is told (main thread: player, attempt id) when the answer of one of this family's attempts
         * reached the player: the mod confirmed it showed it ({@code visto}), or it was said by chat while his connection
         * went on (the consumer checks he is still online: a chat line to a player who left reaches nobody). Never on his
         * quit. A throw of {@code c} is ignored.
         */
        public void alVer(java.util.function.BiConsumer<UUID, String> c) {
            alVer = c;
        }

        private void visto0(UUID u, String intento) {
            java.util.function.BiConsumer<UUID, String> c = alVer;
            if (c == null) return;
            try {
                c.accept(u, intento);
            } catch (RuntimeException | LinkageError e) {
                // the plugin's own bookkeeping, never the adapter's
            }
        }

        /** True when this connection's mod greeted with the contract version: the plugin may ask it to open. */
        public boolean capaz(UUID u) {
            return srv.capaz(u);
        }

        /** {@code connection.visit} of the player's live, loaded visit of this family, or null. */
        public String visita(UUID u) {
            return srv.visita(u);
        }

        /**
         * (cierre faseB4-15) True while the last opening of this family asked of the player's mod is still LOADING: the
         * library's own record of that very opening, from its {@code abre} until its «listo» is accepted (then
         * {@link #visita} names it) or it ends any other way (the fallback ran, its deadline passed, the mod said
         * «fuera» or «menu», a newer opening of any family of this plugin replaced it, the channel was withdrawn, he
         * left). Never a timer of the plugin's own.
         */
        public boolean cargando(UUID u) {
            return srv.cargando(u);
        }

        /**
         * (cierre faseB4-15) True while the player has a screen of this family to update on this connection: his live,
         * loaded visit ({@link #visita}) or an opening still loading ({@link #cargando}; {@link #publica} keeps the
         * variables it loads with). A plugin reads its data again for a screen only while this is true.
         */
        public boolean conPantalla(UUID u) {
            return srv.visita(u) != null || srv.cargando(u);
        }

        /**
         * Opens {@code vista} with these variables: the mod when it is capable (true), else the {@link Respaldo} at once.
         * Never from inside a {@link Respaldo}.
         */
        public boolean abre(UUID u, String vista, Map<String, String> variables) {
            // an opening announced when it was asked keeps the place it took then (r9 #1): the data arriving does not
            // put it ahead of what was asked meanwhile
            Long anunciada = anunciadas.remove(u);
            return abre(u, anunciada == null ? 0 : anunciada, vista, variables, null);
        }

        /**
         * (plan v2 R4, R5) Opens {@code vista} for the request that holds {@code turno} (what {@link #anuncia} or
         * {@link #pide} returned when it arrived; 0: a screen the server starts itself, which takes its turn now),
         * with the plugin's own destination {@code dato} (kept in the opening's {@link Apertura} to its fallback).
         * The mod when it is capable (true: from this moment that screen is the one he has), else the
         * {@link Respaldo} at once. A request that is no longer the player's last one opens NOTHING: its opening ends
         * with {@link Respaldo#liquida}. Never from inside a {@link Respaldo}.
         */
        public boolean abre(UUID u, long turno, String vista, Map<String, String> variables, Object dato) {
            anunciadas.remove(u);
            long t = turno > 0 ? turno : anuncia0(u);
            Apertura ap = new Apertura(t, conexion(u), dato);
            if (!vigente(u, t)) { // a newer request took its place while this one read its data
                liquidaUna(u, vista, ap);
                return false;
            }
            vars.put(u, Map.copyOf(variables));
            ultimas.put(u, t);
            // results belong to a visit, and this starts another: the ones of the visit that ends here stay until the
            // next tick says by chat those the mod did not show (sueltaResultados)
            abriendo = u;
            try {
                boolean mod = srv.abre(u, vista, relojMs.getAsLong(), ap);
                if (mod) { // the mod was told to open it: the client replaces what it showed
                    ap.alMod = true;
                    abiertas.put(u, ap);
                    AdaptadorX3.publicada(u, t);
                }
                // a visit this opening ended (this family's own, or another family's of this plugin) is no screen of his
                for (Familia f : familias.values()) f.repasa(u);
                return mod;
            } finally {
                abriendo = null;
            }
        }

        /**
         * The player has just asked a screen of this family: counted now, before the plugin reads the data it opens
         * with (r8 #1), so every other family knows from this moment that a later opening is on its way. The
         * {@link #abre} that follows keeps this place; without an announcement it counts by itself. Call it when the
         * request arrives, for an opening only (not for a refresh), and before opening with the data check
         * {@link #ultimaApertura}: an opening that is no longer the last one asked is dropped, not opened (r9 #1).
         */
        public long anuncia(UUID u) {
            long turno = anuncia0(u);
            anunciadas.put(u, turno);
            return turno;
        }

        /**
         * (T1 cierre faseB4-22, H98-H101) EVERY request of a screen of this family takes its turn here the moment it
         * arrives, before the plugin knows what will draw it: {@link #anuncia} when this connection's mod is capable
         * right now (its {@link #abre} follows and keeps the place), this one when it is not (FancyMenu, a chest or the
         * chat will show it: no {@link #abre} follows, so nothing is left announced). Both return the request's turn
         * in the count every plugin shares; the request carries it through every read it makes, its fallback's too,
         * and publishes only while it is still the last screen anyone asked for him ({@link AdaptadorX3#vigente}). So a
         * request that came by one route always makes an older one of the other route old.
         */
        public long pide(UUID u) {
            long turno = anuncia0(u);
            anunciadas.remove(u);
            return turno;
        }

        private long anuncia0(UUID u) {
            long turno = AdaptadorX3.pide(u, conexion(u));
            ultimas.put(u, turno);
            return turno;
        }

        /**
         * True while this family's last opening of the player (asked or opened) is also the last x3 opening anyone
         * asked for him: no other family, of this plugin or another, has asked a screen since (r7 #2). False when it
         * never asked one.
         */
        public boolean ultimaApertura(UUID u) {
            Long n = ultimas.get(u);
            return n != null && vigente(u, n);
        }

        /** New variables for the open visit (a page turn, a countdown that ended, the state after an action). False without one. */
        public boolean publica(UUID u, Map<String, String> variables) {
            vars.put(u, Map.copyOf(variables));
            srv.refresca(u);
            return srv.visita(u) != null;
        }

        /**
         * Admits one click: {@code marca} is the command's last argument ({@link #INTENTO}). Null when the visit it
         * names is not the player's live visit of this family (he has none, or the order is from an earlier one), when
         * that attempt was already admitted in this visit, or when the visit already admitted
         * {@link #INTENTOS_POR_VISITA}: then the plugin does nothing but tell him (the action never runs twice for one
         * click, nor in a visit that did not show it).
         */
        @SuppressWarnings("unchecked")
        public Intento admite(UUID u, String marca, String clave) {
            if (!X3.es(INTENTO, marca)) return null;
            String vis = srv.visita(u);
            if (vis == null || !marca.substring(3, 20).equals(vis)) return null;
            // (plan v2 R6) and only while that visit's opening is still the screen he has: a request of ANY plugin
            // (each has its own adapter: it never ends this visit here) may hold the turn while this visit is still
            // registered, and then its buttons do nothing until that request ends with nothing to show
            Apertura ap = apertura(u);
            if (ap == null || !enPantalla(u, ap.turno) || !suya(u, ap)) return null;
            Object[] a = intentos.get(u);
            if (a == null || !a[0].equals(vis)) intentos.put(u, a = new Object[] {vis, new java.util.HashSet<String>()});
            Set<String> ids = (Set<String>) a[1];
            String i = marca.substring(21);
            if (ids.size() >= INTENTOS_POR_VISITA || !ids.add(i)) return null;
            return new Intento(u, id, i, vis, clave == null ? "" : clave);
        }

        /**
         * The one answer of an attempt (PLAN-T1 §3.3): into the snapshot of the visit that admitted it while that visit
         * is still the player's; else (he left the screen, changed region, reconnected) a chat line, never a screen
         * over something else. A second answer does nothing. An answer that went into the snapshot and that the mod
         * never confirmed showing ({@code visto}) before its visit ended is said by chat then (Codex T1 r2 #6: the
         * player closing the screen while the answer travels must not lose it); at worst he reads it twice.
         */
        public void responde(Intento i, String estado, String texto) {
            if (i == null || !id.equals(i.familia()) || !ESTADOS.contains(estado)) throw new IllegalArgumentException("respuesta: " + estado);
            if (i.respondido) return;
            i.respondido = true;
            String t = texto == null ? "" : texto;
            // (cierre 30, plan v3 §13.10) and only while that visit is still the screen the shared ledger has as
            // published: one another adapter replaced owes its answer by chat at once
            if (i.visita().equals(srv.visita(i.jugador())) && publicadaViva(i.jugador())) {
                Deque<String[]> r = resultados.computeIfAbsent(i.jugador(), k -> new ArrayDeque<>());
                r.addLast(new String[] {i.visita(), i.id(), estado, t, i.clave(), null});
                // (Codex T1 closing #8) over the limit, the oldest ones the mod already showed go; none that it has not
                for (java.util.Iterator<String[]> it = r.iterator(); it.hasNext() && r.size() > RESULTADOS; ) if (it.next()[5] != null) it.remove();
                srv.refresca(i.jugador());
            } else if (!t.isEmpty()) {
                // (cierre18 #1) said by chat; (cierre faseB4-14) through the checked send: owed, as any other answer he
                // never saw, until a connection of his confirms it wrote it
                dice(i.jugador(), new String[] {i.visita(), i.id(), estado, t, i.clave(), null});
            }
        }

        /**
         * The mod showed the result of {@code intento} in {@code visita} ({@code connection.visit}). While more results
         * wait than a snapshot carries, the one just shown leaves and a new snapshot brings the next one (r6 #4).
         */
        private void visto(UUID u, String visita, String intento) {
            Deque<String[]> r = resultados.get(u);
            if (r == null) return;
            boolean libre = false;
            for (java.util.Iterator<String[]> it = r.iterator(); it.hasNext(); ) {
                String[] x = it.next();
                if (!x[0].equals(visita) || !x[1].equals(intento)) continue;
                if (x[5] == null) visto0(u, intento); // (cierre18 #1) shown by the mod
                x[5] = "1";
                if (r.size() > RESULTADOS) {
                    it.remove();
                    libre = true;
                }
            }
            if (libre) srv.refresca(u);
        }

        /**
         * A result that leaves the list while his connection goes on: by chat when the mod never showed it. Never throws.
         * (cierre faseB4-13 #4, faseB4-15) It joins the queue of owed lines, after anything older, and the queue is sent
         * now through the checked send ({@link Plataforma#enlace}): it leaves the queue, and counts as seen
         * ({@link #alVer}), only when its write is confirmed; else it is tried again (the binding's retry every second,
         * a channel registration, his next join).
         */
        private void dice(UUID u, String[] x) {
            if (x[5] != null || x[3].isEmpty()) return;
            encola(u, this, x[1], x[3]);
            despacha(u, porPlataforma(u));
        }

        /** Once per tick: the results of visits that are no longer the player's live one leave the list. */
        private void sueltaResultados() {
            if (resultados.isEmpty()) return;
            for (java.util.Iterator<Map.Entry<UUID, Deque<String[]>>> it = resultados.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<UUID, Deque<String[]>> e = it.next();
                String vis = srv.visita(e.getKey());
                boolean viva = publicadaViva(e.getKey());
                for (java.util.Iterator<String[]> jt = e.getValue().iterator(); jt.hasNext(); ) {
                    String[] x = jt.next();
                    if (x[0].equals(vis) && viva) continue; // (cierre 30, §13.10) a replaced visit hands its answers to the queue
                    jt.remove();
                    dice(e.getKey(), x);
                }
                if (e.getValue().isEmpty()) it.remove();
            }
        }

        private void olvidaConexion(UUID u, boolean sigue) {
            Deque<String[]> r = resultados.remove(u);
            // (cierre19 #3) what he never saw joins the queue of owed lines, after the older ones;
            // (cierre faseB4-13 #4) also when his connection goes on: then the queue is sent now, in order
            // (cierre faseB4-14, faseB4-15) each answer leaves the queue only when the transport confirmed its write (a
            // send that fails as he drops loses nothing), and the limit of the queue applies only to what could NOT be
            // sent: with his connection going on every answer is sent, however many there are; from the first one the
            // connection refuses, the rest waits (cut to the limit)
            if (r != null) for (String[] x : r) if (x[5] == null && !x[3].isEmpty()) {
                Linea l = encola(u, this, x[1], x[3]);
                if (!sigue) l.estado = RETENIDA; // he is leaving: kept for his return
            }
            if (sigue) despacha(u, porPlataforma(u));
            else recorta(u);
            intentos.remove(u);
        }

        /** {@code {"v":{name:value…},"r":[{"i":attempt,"e":state,"t":text,"c":key}…]}}: only this visit's results. */
        private String json(UUID u, Map<String, String> v) {
            StringBuilder sb = new StringBuilder(256 + v.size() * 32).append("{\"v\":{");
            boolean primero = true;
            for (Map.Entry<String, String> e : v.entrySet()) {
                if (!primero) sb.append(',');
                primero = false;
                cadena(sb, e.getKey()).append(':');
                cadena(sb, e.getValue());
            }
            sb.append("},\"r\":[");
            String vis = srv.visita(u);
            Deque<String[]> r = resultados.get(u);
            primero = true;
            // only RESULTADOS of this visit travel (the snapshot stays small): the oldest ones. More than that are kept
            // only while none of them has been shown (responde, visto), and those wait their turn in order
            int caben = RESULTADOS;
            if (vis != null && r != null) for (String[] x : r) {
                if (!x[0].equals(vis)) continue;
                if (caben-- <= 0) break;
                if (!primero) sb.append(',');
                primero = false;
                sb.append("{\"i\":");
                cadena(sb, x[1]).append(",\"e\":");
                cadena(sb, x[2]).append(",\"t\":");
                cadena(sb, x[3]).append(",\"c\":");
                cadena(sb, x[4]).append('}');
            }
            return sb.append("]}").toString();
        }
    }

    static StringBuilder cadena(StringBuilder sb, String s) {
        sb.append('"');
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
                }
            }
        }
        return sb.append('"');
    }
}
