package com.gashi.cobbleranked.x3.servidor;

import com.gashi.cobbleranked.x3.comun.Cotizacion;
import com.gashi.cobbleranked.x3.comun.Instantanea;
import com.gashi.cobbleranked.x3.comun.Limites;
import com.gashi.cobbleranked.x3.comun.X3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server side of the common contract x3 for ONE family (CONTRATO-X3.md). The plugin feeds it: who registered the
 * channel on this connection ({@link #canalRegistrado}; on a plugin reload, once per online player that has it), who
 * left ({@link #sale}), each {@code x3 <family> …} command ({@link #orden}), the wish to open the mod ({@link #abre})
 * and one {@link #tick} per server tick. Everything runs on the main thread; building snapshots is queued under a
 * global per-tick budget shared by every family ({@link Presupuesto}).
 * <p>
 * Money never moves here: {@link Familia#cobra} is the plugin's own charge, called at most once per operation id, only
 * after the order, the visit and the quote (owner, visit, seal, deadline) were checked and the one-use voucher spent.
 */
public final class ServidorX3 {

    /** What the library asks of the plugin's family. */
    public interface Familia {
        /** The snapshot value for this player and view, or null when it cannot be built (the player gets the chest). */
        String instantanea(UUID jugador, String vista);

        /** A quote for this product as the player would pay it now (with this voucher and deadline), or null. */
        Cotizacion cotiza(UUID jugador, String visita, String producto, String huella, int cantidad, String vale, long caduca);

        /**
         * In ONE transaction of the plugin's database (the one that holds {@link RegistroOperaciones}): lock the player's
         * row of this family (the one {@link RegistroOperaciones#sesion} and {@link RegistroOperaciones#revoca} write) and
         * the row of {@code op}, and hold both until the commit; go on only while {@code op} is still pending (a
         * reconciliation may have closed it, Codex r1-1) and its session still owns the player's purchases (else write
         * {@link RegistroOperaciones#OTRA_SESION}: another region took over or Velocity revoked it, r14-1, r21-2); check the
         * quote has not expired ({@code c.caduca()}: the JVM's monotonic clock in ns, so compare it with
         * {@code System.nanoTime() - c.caduca() > 0} read inside the transaction, never a wall clock; r5-1, r22-2) and is
         * still exactly valid now (price, currency, fingerprint, content, stock; else {@code no:recotiza}), move the
         * money, record the delivery (durable, idempotent by {@code op} when it happens outside the database) and set the
         * operation's final state. Return that state; {@link Resultado#pendiente()} when the outcome is not known yet
         * (async work, lost database answer): the plugin settles it later with {@link ServidorX3#termina} (a refusal
         * from its reconciliation is written; «ok» is never written by termina, only read and told: the transaction writes it). A thrown
         * exception counts as pending, never as failed.
         */
        Resultado cobra(UUID jugador, Cotizacion c, String op);
    }

    /** {@code ok[:extra]}, {@code no:<reason>} or pending. */
    public record Resultado(String estado) {
        public Resultado {
            if (!X3.es(X3.ESTADO, estado)) throw new IllegalArgumentException("estado: " + estado); // r9-4
        }

        public static Resultado ok(String extra) {
            return new Resultado(extra == null || extra.isEmpty() ? "ok" : "ok:" + extra);
        }

        public static Resultado no(String motivo) {
            return new Resultado("no:" + motivo);
        }

        public static Resultado pendiente() {
            return new Resultado(RegistroOperaciones.PENDIENTE);
        }
    }

    /** How the library talks to the player (channel message, chest fallback). */
    public interface Salida {
        void envia(UUID jugador, String nombre, String valor);

        /**
         * The chest version of the view: the player has no capable mod, or this opening failed (once). For a failed
         * opening the plugin opens it only if the player has no other inventory open since then: another plugin's
         * chest may already be there, and this library cannot see other plugins' openings (Codex r5-4).
         */
        void cofre(UUID jugador, String vista, String apertura); // a throw is retried on the next ticks (3 times in all) until a newer opening
        // apertura: one id per chest opening, the same on every retry of it. The plugin shows each id at most once: it
        // remembers the ids it showed (from the moment the inventory opened) and a retry of a shown id does nothing, so a
        // throw after the chest was shown never opens it a second time (Codex r13-4).

        /**
         * (plan v2 R5) {@link #cofre(UUID, String, String)} with the mark the plugin gave that opening
         * ({@link ServidorX3#abre(UUID, String, long, Object)}; null: none), the same object on every attempt of it:
         * the chest of an opening is always handed back with the identity of THAT opening.
         */
        default void cofre(UUID jugador, String vista, String apertura, Object marca) {
            cofre(jugador, vista, apertura);
        }

        /**
         * (plan v3 R5) The chest {@code apertura} will never be shown: it was given up after its last throw, or dropped
         * while it waited for a retry (the player left, a newer opening took its place). Told once per chest that was
         * still pending; never for one that was shown. A throw is ignored.
         */
        default void abandona(UUID jugador, String vista, String apertura, Object marca) {
        }
    }

    /**
     * What every family of the plugin shares: the export budget per tick (§5b.5: bytes sent and snapshots built) and the
     * player's current opening (one at a time across families: opening one cancels the other's, Codex r3-3).
     * The plugin calls {@link #nuevoTick()} once per server tick, BEFORE the families' {@link ServidorX3#tick}.
     */
    public static final class Presupuesto {
        private final long bytesPorTick;
        private final int preparacionesPorTick;
        private long gastado;
        private int preparadas;

        public Presupuesto(long bytesPorTick, int preparacionesPorTick) {
            if (bytesPorTick < 1 || preparacionesPorTick < 1) throw new IllegalArgumentException("presupuesto");
            this.bytesPorTick = bytesPorTick;
            this.preparacionesPorTick = preparacionesPorTick;
        }

        /** The family that opened something last for each player (a newer opening of another family cancels it, r3-3). */
        private final Map<UUID, ServidorX3> abierta = new HashMap<>();

        void empieza(UUID u, ServidorX3 s) {
            ServidorX3 antes = abierta.put(u, s);
            if (antes != null && antes != s) antes.cancela(u);
        }

        /**
         * > 0 while the plugin's own code runs inside a call of the library ({@link Salida}, {@link Familia}). The library is
         * not re-entrant: a call of any family from there throws, so a callback can never change the state the library is
         * walking (r14-3..6). The plugin schedules such work for later (next tick).
         */
        private int enAviso;

        void entraAviso() {
            enAviso++;
        }

        void saleAviso() {
            enAviso--;
        }

        void fuera() {
            if (enAviso > 0) throw new IllegalStateException("x3: llamada desde un aviso del plugin; hazla en el siguiente tick");
        }

        void olvida(UUID u, ServidorX3 s) {
            abierta.remove(u, s);
        }

        public void nuevoTick() {
            gastado = 0;
            preparadas = 0;
        }

        /** One more snapshot may be built this tick (valid or not, building costs). */
        boolean preparar() {
            if (preparadas >= preparacionesPorTick) return false;
            preparadas++;
            return true;
        }

        boolean cabe(long bytes) {
            if (gastado > 0 && gastado + bytes > bytesPorTick) return false; // at least one snapshot per tick
            gastado += bytes;
            return true;
        }
    }

    /** Greeting repeats while the mod has not answered (lost message, slow client), then silence. */
    static final int SALUDOS = 3;
    static final long SALUDO_MS = 3_000;
    static final int MAX_COTIZACIONES = 8;
    /** A «pide» renews at once; the new snapshot it asks is built at most this often per visit. */
    static final long REFRESCO_PIDE_MS = 2_000;
    /** One channel message from server to client may not pass 1 MiB; family, name and separators take the rest. */
    public static final int MAX_BYTES_MENSAJE = 1_048_576 - 256;
    /** Money orders ({@code compra}, {@code estado}) have their own bucket, so screen traffic never starves them. */
    static final int RAFAGA_DINERO = 4;
    static final long RECARGA_DINERO_MS = 1_000;
    /** On a new connection the last operation of this long ago is sent back (the dialog after a restart or region change). */
    static final long RECUERDA_MS = 10 * 60_000L;

    private static final class Visita {
        final String id, vista;
        final long n, abierta;
        /** (plan v2 R5) What the plugin gave this opening ({@link ServidorX3#abre(UUID, String, long, Object)}): opaque here. */
        final Object marca;
        long rev, ultimaPeticion, refrescoPide = Long.MIN_VALUE / 2;
        boolean confirmada, lista, muerta;

        Visita(String id, long n, String vista, long ahora, Object marca) {
            this.id = id;
            this.n = n;
            this.vista = vista;
            this.abierta = ahora;
            this.ultimaPeticion = ahora;
            this.marca = marca;
        }
    }

    private static final class Cubo {
        final int tope;
        final long recargaMs;
        double fichas;
        long desde;

        Cubo(int tope, long recargaMs, long ahora) {
            this.tope = tope;
            this.recargaMs = recargaMs;
            this.fichas = tope;
            this.desde = ahora;
        }

        boolean coge(long ahora) {
            long pasado = ahora - desde;
            if (pasado > 0) {
                fichas = Math.min(tope, fichas + (double) pasado / recargaMs);
                desde = ahora;
            }
            if (fichas < 1) return false;
            fichas -= 1;
            return true;
        }
    }

    private static final class Jugador {
        final String conexion = X3.hex8();
        final Cubo cubo, dinero;
        boolean capaz;
        int saludos;
        long saludoEn, aperturas, recuperoEn;
        boolean recuperado;
        Visita visita, caducada;
        long cierreReenviado = Long.MIN_VALUE / 2; // halved: «ahora - it» must not overflow
        final LinkedHashMap<String, Cotizacion> cotizaciones = new LinkedHashMap<>();
        final Map<String, String> peticiones = new HashMap<>(); // voucher → request id

        /** This connection's purchase session: 64 random bits, never on the wire (r15-1). */
        final String sesion = X3.hex16();
        /** This connection's place in the player's network-wide order of connections (r16-1). */
        final long generacion;
        /** Order of this registration among the same connection's (a re-register or a reload of the plugin, r17-2). */
        final long orden;

        Jugador(Limites lim, long ahora, long generacion, long orden) {
            this.generacion = generacion;
            this.orden = orden;
            cubo = new Cubo(lim.rafaga(), lim.recargaMs(), ahora);
            dinero = new Cubo(RAFAGA_DINERO, RECARGA_DINERO_MS, ahora);
        }
    }

    private static final class Envio {
        final UUID jugador;
        final String visita;
        List<Instantanea.Mensaje> msgs;
        long bytes;

        Envio(UUID jugador, String visita) {
            this.jugador = jugador;
            this.visita = visita;
        }

        UUID jugador() {
            return jugador;
        }
    }

    private final String familia;
    private final Limites lim;
    private final Familia fam;
    private final Salida salida;
    private final RegistroOperaciones registro;
    private final Presupuesto presupuesto;
    private final Map<UUID, Jugador> jugadores = new HashMap<>();
    private long ultimoOrden = Long.MIN_VALUE; // nanoTime may be negative: the first read is taken as it is (r21-1)
    private final java.util.function.LongSupplier relojMonotono;
    private final ArrayDeque<Envio> cola = new ArrayDeque<>();
    /** Chests that failed to open, by player: {view, attempts, opening id, the opening's mark}. Not tied to a connection (r12-2); any new opening drops it. */
    private final Map<UUID, Object[]> cofresPendientes = new HashMap<>();

    public ServidorX3(String familia, Limites lim, Familia fam, Salida salida, RegistroOperaciones registro, Presupuesto presupuesto) {
        this(familia, lim, fam, salida, registro, presupuesto, System::nanoTime);
    }

    /**
     * {@code relojMonotono}: the process's monotonic clock in ns ({@link System#nanoTime}, the default; another source only
     * in tests). A plugin reload runs in the same JVM, so the new instance always reads it after the old one (r20-2).
     */
    public ServidorX3(String familia, Limites lim, Familia fam, Salida salida, RegistroOperaciones registro, Presupuesto presupuesto,
            java.util.function.LongSupplier relojMonotono) {
        if (!X3.es(X3.FAMILIA, familia)) throw new IllegalArgumentException("familia");
        this.relojMonotono = relojMonotono;
        this.familia = familia;
        this.lim = lim;
        this.fam = fam;
        this.salida = salida;
        this.registro = registro;
        this.presupuesto = presupuesto;
    }

    public String familia() {
        return familia;
    }

    // ───────────────────────────── connection ─────────────────────────────

    /**
     * The client registered {@code sc:x3} on this connection (or the plugin reloaded): a new connection id and its greeting.
     * {@code generacion}: this connection's number in the player's network-wide order of connections, never lower for a
     * later connection (each login or region switch gets a higher one; a reload keeps the connection's number). It orders
     * who owns the player's purchases across regions (r16-1): the plugin gets it from Velocity (a counter per player that
     * the proxy raises on every login and server switch and hands to the backend with the connection).
     */
    public void canalRegistrado(UUID u, long ahora, long generacion) {
        if (generacion < 1) throw new IllegalArgumentException("generacion");
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        Jugador antes = jugadores.get(u);
        // the replaced session is given up before any callback of the plugin (r25-1): a queued charge that starts while
        // its old opening is settled below already sees it; the write itself comes later (suelta)
        if (antes != null) soltadas.add(antes.sesion);
        if (antes != null && antes.visita != null && !antes.visita.muerta) { // settle it first (r6-3)
            if (!antes.visita.lista) fallo(u, antes, antes.visita); // never loaded: its chest, once
            else cancela(u); // a loaded screen just closes
        }
        // the JVM's monotonic clock, strictly increasing in this instance: it never goes back, not even across a plugin
        // reload (same process, r20-2), and a burst moves it ahead by 1 ns per registration only (r19-1); a server restart
        // means new connections, so a new generation from Velocity
        ultimoOrden = Math.max(relojMonotono.getAsLong(), ultimoOrden + 1);
        // a registration ordered before the owner simply does not own the purchases (no «ult», r18-1)
        Jugador j = new Jugador(lim, ahora, generacion, ultimoOrden);
        if (antes != null) suelta(u, antes.sesion, ahora); // the replaced session gives the purchases up at once (r23-1)
        jugadores.put(u, j);
        cola.removeIf(e -> e.jugador().equals(u));
        saluda(u, j, ahora);
    }

    private void saluda(UUID u, Jugador j, long ahora) {
        j.saludos++;
        j.saludoEn = ahora;
        envia(u, "hola", j.conexion);
    }

    /** The player left this server: everything of the connection is forgotten (operations stay in the registry). */
    public void sale(UUID u) {
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        Jugador j = jugadores.remove(u);
        // the leaving session gives up the purchases (only if it still owns them, keeping its order): an order still
        // queued here never charges after the player left (r22-1)
        if (j != null) suelta(u, j.sesion, j.saludoEn);
        abandona(u, cofresPendientes.remove(u));
        presupuesto.olvida(u, this);
        cola.removeIf(e -> e.jugador().equals(u));
    }

    /**
     * Sessions this instance gave up but whose write failed: retried every 3 s until it lands (r23-2), and once more when
     * the plugin is disabled. {session → {player, next attempt}}.
     */
    private final Map<String, Object[]> porSoltar = new HashMap<>();

    /**
     * Sessions this instance gave up whose release may not be stored yet (r24-1): marked here BEFORE the write, unmarked
     * once it lands. Read by the plugin's charge transaction from any thread ({@link #sesionSoltada}).
     */
    private final Set<String> soltadas = ConcurrentHashMap.newKeySet();

    /**
     * True when this instance already gave {@code sesion} up (its player left, its connection was replaced or the plugin
     * was disabled) even if the database still names it the owner because the release failed (r24-1). The plugin's
     * {@code cobra} transaction asks it, on the instance that reserved the operation, under its row locks, together with
     * the stored owner: if true it writes {@link RegistroOperaciones#OTRA_SESION} and charges nothing. Thread-safe.
     */
    public boolean sesionSoltada(String sesion) {
        return sesion != null && soltadas.contains(sesion);
    }

    private void suelta(UUID u, String sesion, long ahora) {
        soltadas.add(sesion); // marked before the write (r24-1): a queued charge never runs even if the write fails
        try {
            registro.suelta(u, familia, sesion);
            porSoltar.remove(sesion);
            soltadas.remove(sesion); // stored: the database refuses it from now on
        } catch (RuntimeException | LinkageError e) {
            porSoltar.put(sesion, new Object[] {u, ahora + SALUDO_MS});
        }
    }

    public boolean capaz(UUID u) {
        Jugador j = jugadores.get(u);
        return j != null && j.capaz;
    }

    /**
     * The identity ({@code connection.visit}) of this player's visit when it is alive and loaded ({@code listo} accepted),
     * else null. T1: an action of a kit screen is admitted only against it, and its result goes only to that same visit.
     */
    public String visita(UUID u) {
        Jugador j = jugadores.get(u);
        Visita v = j == null ? null : j.visita;
        return v != null && !v.muerta && v.lista ? j.conexion + "." + v.id : null;
    }

    /**
     * (T1 cierre faseB4-15) True while this player's last opening asked of the mod is alive and not loaded yet: its
     * {@code abre} went out and neither its «listo» was accepted (then {@link #visita} names it) nor it ended (fallback,
     * deadline, «fuera», a newer opening, the channel withdrawn, the player gone). Read only.
     */
    public boolean cargando(UUID u) {
        Jugador j = jugadores.get(u);
        Visita v = j == null ? null : j.visita;
        return v != null && !v.muerta && !v.lista;
    }

    /**
     * (plan v2 R5) The mark of this player's visit while it is alive, loaded or still loading ({@link #visita},
     * {@link #cargando}); null: none, or it was opened without one. Read only.
     */
    public Object marca(UUID u) {
        Jugador j = jugadores.get(u);
        Visita v = j == null ? null : j.visita;
        return v != null && !v.muerta ? v.marca : null;
    }

    // ───────────────────────────── opening ─────────────────────────────

    /**
     * Open {@code vista} for this player: the mod when it greeted this connection with this contract version, else the
     * chest at once. Returns true when the mod was asked. A previous visit of the player dies here.
     */
    public boolean abre(UUID u, String vista, long ahora) {
        return abre(u, vista, ahora, null);
    }

    /**
     * (plan v2 R5) {@link #abre(UUID, String, long)} with {@code marca}: an object of the plugin's own that names this
     * opening. It is kept with the visit ({@link #marca}) and with every attempt of its chest, direct or after the
     * opening failed, and handed back with each of them ({@link Salida#cofre(UUID, String, String, Object)}).
     */
    public boolean abre(UUID u, String vista, long ahora, Object marca) {
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        Jugador j = jugadores.get(u);
        presupuesto.empieza(u, this); // another family's pending opening (and pending chest) dies here, chest or mod
        abandona(u, cofresPendientes.remove(u)); // and our own pending chest (r12-1)
        if (j != null && j.visita != null && !j.visita.muerta) cancela(u); // and our own previous one
        if (j == null || !j.capaz || !X3.es(X3.VISTA, vista)) {
            cofre(u, vista, marca); // retried like any other chest if it fails (r12-4)
            return false;
        }
        Visita v = new Visita(X3.hex8(), ++j.aperturas, vista, ahora, marca);
        j.visita = v;
        j.cotizaciones.clear();
        j.peticiones.clear();
        cola.removeIf(e -> e.jugador().equals(u));
        if (!envia(u, "abre", j.conexion + "." + v.id + "." + v.n + "|" + vista)) {
            // (cierre faseB4-24, H135) the order never left: the client still shows what it had, so this is no opening
            // of the mod (the caller must not record it as the screen on display). The visit dies unborn and the
            // request is completed by its chest at once, as for a player without the mod
            v.muerta = true;
            cofre(u, vista, marca);
            return false;
        }
        cola.add(new Envio(u, v.id));
        return true;
    }

    /** After a purchase or any change the player must see: a new revision of the open visit, queued once. */
    public void refresca(UUID u) {
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        Jugador j = jugadores.get(u);
        if (j == null || j.visita == null || j.visita.muerta) return;
        for (Envio e : cola)
            if (e.jugador.equals(u)) {
                e.msgs = null; // already built but deferred: stale now, rebuilt with today's data (Codex r2-4)
                e.bytes = 0;
                return;
            }
        cola.add(new Envio(u, j.visita.id));
    }

    /**
     * The plugin is being disabled (reload): every opening still waiting is settled now, because the next instance will
     * not know it (r7-4): not loaded → its chest, once; loaded → the screen closes.
     */
    public void cierraTodo() {
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        // every session of this instance dies with it: given up now, one attempt each (no more ticks, r23-1, r23-2)
        for (Map.Entry<UUID, Jugador> e : jugadores.entrySet()) porSoltar.put(e.getValue().sesion, new Object[] {e.getKey(), 0L});
        soltadas.addAll(porSoltar.keySet()); // marked before the writes (r24-1); a failed one stays marked for ever
        for (Map.Entry<String, Object[]> e : new ArrayList<>(porSoltar.entrySet())) {
            try {
                registro.suelta((UUID) e.getValue()[0], familia, e.getKey());
                soltadas.remove(e.getKey());
            } catch (RuntimeException | LinkageError ex) {
                // Velocity's revoca at the player's next login or switch covers it
            }
        }
        porSoltar.clear();
        for (Map.Entry<UUID, Jugador> e : new ArrayList<>(jugadores.entrySet())) {
            Jugador j = e.getValue();
            if (j.visita == null || j.visita.muerta) continue;
            try { // one player's failure never leaves the others unsettled (r10-1), a link error after a reload neither (r15-5)
                if (!j.visita.lista) fallo(e.getKey(), j, j.visita);
                else cancela(e.getKey());
            } catch (RuntimeException | LinkageError ex) {
                j.visita.muerta = true;
            }
        }
        cola.clear();
        // this instance gets no more ticks: one last attempt for every chest still pending, then nothing (r12-3)
        for (Map.Entry<UUID, Object[]> e : new ArrayList<>(cofresPendientes.entrySet())) {
            try {
                aviso(() -> salida.cofre(e.getKey(), (String) e.getValue()[0], (String) e.getValue()[2], e.getValue()[3]));
            } catch (RuntimeException | LinkageError ex) {
                abandona(e.getKey(), e.getValue()); // given up: the plugin's own log has the failure
            }
        }
        cofresPendientes.clear();
    }

    /** Runs the plugin's code with re-entry closed (r14-3..6). */
    private void aviso(Runnable r) {
        presupuesto.entraAviso();
        try {
            r.run();
        } finally {
            presupuesto.saleAviso();
        }
    }

    private <T> T avisoCon(java.util.function.Supplier<T> s) {
        presupuesto.entraAviso();
        try {
            return s.get();
        } finally {
            presupuesto.saleAviso();
        }
    }

    /** One channel message; a send that fails counts as a lost message and never stops a transition (r11-1). */
    private boolean envia(UUID u, String nombre, String valor) {
        try {
            aviso(() -> salida.envia(u, nombre, valor));
            return true;
        } catch (RuntimeException | LinkageError e) { // a link error (plugin half unloaded on reload) is a lost message too (r15-5)
            return false; // lost: the mod's own deadlines and the state queries cover it
        }
    }

    /** Chest opening ids: a random prefix per instance (each boot or reload) and a sequence, never repeated (r15-4). */
    private final String arranque = X3.hex16();
    private long cofresAbiertos;

    /** A new chest opening: its own id, kept on every retry (r13-4). */
    private void cofre(UUID u, String vista, Object marca) {
        intentaCofre(u, new Object[] {vista, 0, arranque + Long.toHexString(++cofresAbiertos), marca});
    }

    /**
     * One attempt of a chest; retried on the next ticks (up to 3 times) when the plugin throws (r11-2). The plugin cannot
     * start another opening from inside it (no re-entry, r14), so nothing changes the queue while it runs (r13-3).
     */
    private void intentaCofre(UUID u, Object[] marca) {
        boolean mostrado;
        try {
            aviso(() -> salida.cofre(u, (String) marca[0], (String) marca[2], marca[3]));
            mostrado = true;
        } catch (RuntimeException | LinkageError e) {
            mostrado = false;
        }
        int intentos = (Integer) marca[1] + 1;
        if (mostrado || intentos >= 3) cofresPendientes.remove(u); // shown, or given up after 3 attempts in all
        else cofresPendientes.put(u, new Object[] {marca[0], intentos, marca[2], marca[3]});
        if (!mostrado && intentos >= 3) abandona(u, marca);
    }

    /** (plan v3 R5) The pending chest {@code marca} ({view, attempts, id, mark}; null: none) will never be shown. */
    private void abandona(UUID u, Object[] marca) {
        if (marca == null) return;
        try {
            aviso(() -> salida.abandona(u, (String) marca[0], (String) marca[2], marca[3]));
        } catch (RuntimeException | LinkageError e) {
            // the plugin's own log has the failure
        }
    }

    /** A newer opening (this family or another) replaces this player's visit: the mod drops it, no chest. */
    void cancela(UUID u) {
        abandona(u, cofresPendientes.remove(u)); // a newer opening anywhere supersedes a chest still to open (r12-1)
        Jugador j = jugadores.get(u);
        if (j == null || j.visita == null || j.visita.muerta) return;
        Visita v = j.visita;
        v.muerta = true;
        j.cotizaciones.clear();
        j.peticiones.clear();
        cola.removeIf(e -> e.jugador().equals(u));
        envia(u, "cierra", j.conexion + "." + v.id + "." + v.n);
    }

    /** The greeting's recovery ({@code ult}): retried every 3 s while the registry fails (r8-5). */
    private void recupera(UUID u, Jugador j, long ahora) {
        j.recuperoEn = ahora;
        try {
            // this connection takes the player's purchases of this family in every region first (r13-1): an order still
            // queued in the region he left can no longer reserve, so a retry here and that late order never both charge
            // an older one never takes it back, even on a retry (r16-1, r17-2); and «ult» goes out only once this
            // connection really owns them (r18-1): until then the mod cannot buy here, and the claim is retried in 3 s
            if (!registro.sesion(u, familia, j.sesion, j.generacion, j.orden)) {
                j.recuperado = false;
                return;
            }
            RegistroOperaciones.Registro r = registro.ultima(u, familia, ahora - RECUERDA_MS);
            // recovery, not an answer (r3-8); always sent, «-» when there is nothing, so the mod knows it is over (r9-2);
            // done only once it really went out (r12-5)
            j.recuperado = envia(u, "ult", r == null ? j.conexion + ".-" : j.conexion + "." + r.op() + "|" + r.estado());
        } catch (RuntimeException | LinkageError e) { // a link error never stops the tick either (r18-2)
            j.recuperado = false;
        }
    }

    /** An idle visit expires (checked on every order too, not only in the tick, r3-2); the mod closes its screen. */
    private void caduca(UUID u, Jugador j, long ahora) {
        Visita v = j.visita;
        if (v == null || v.muerta || !v.lista || ahora - v.ultimaPeticion <= lim.vidaVisitaMs()) return;
        cancela(u);
        j.visita = null;
        j.caducada = v; // its «cierra» is sent again if the mod still talks about it (r4-4)
    }

    /** This visit failed: the mod is told first ({@code cierra}), then the chest opens, once. */
    private void fallo(UUID u, Jugador j, Visita v) {
        v.muerta = true;
        j.cotizaciones.clear();
        j.peticiones.clear();
        cola.removeIf(e -> e.jugador().equals(u));
        envia(u, "cierra", j.conexion + "." + v.id + "." + v.n); // never throws: the chest always follows (r10-1)
        cofre(u, v.vista, v.marca);
    }

    // ───────────────────────────── tick ─────────────────────────────

    public void tick(long ahora) {
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        for (Map.Entry<String, Object[]> e : new ArrayList<>(porSoltar.entrySet())) // failed releases, every 3 s (r23-2)
            if (ahora >= (Long) e.getValue()[1]) suelta((UUID) e.getValue()[0], e.getKey(), ahora);
        for (Map.Entry<UUID, Object[]> e : new ArrayList<>(cofresPendientes.entrySet())) // failed chests: again, once per tick
            intentaCofre(e.getKey(), e.getValue());
        for (Map.Entry<UUID, Jugador> e : new ArrayList<>(jugadores.entrySet())) {
            Jugador j = e.getValue();
            if (!j.capaz && j.saludos < SALUDOS && ahora - j.saludoEn >= SALUDO_MS) saluda(e.getKey(), j, ahora);
            if (j.capaz && !j.recuperado && ahora - j.recuperoEn >= SALUDO_MS) recupera(e.getKey(), j, ahora);
            Visita v = j.visita;
            if (v == null || v.muerta) continue;
            if ((!v.confirmada && ahora - v.abierta > lim.plazoAbrirMs()) || (!v.lista && ahora - v.abierta > lim.plazoFotoMs())) {
                fallo(e.getKey(), j, v);
            } else caduca(e.getKey(), j, ahora);
        }
        for (Iterator<Envio> it = cola.iterator(); it.hasNext(); ) {
            Envio env = it.next();
            Jugador j = jugadores.get(env.jugador());
            Visita v = j == null ? null : j.visita;
            if (v == null || v.muerta || !v.id.equals(env.visita)) {
                it.remove();
                continue;
            }
            if (env.msgs == null) { // built once; a deferred one keeps its parts (Codex r1-10)
                if (!presupuesto.preparar()) break;
                String valor;
                try {
                    valor = avisoCon(() -> fam.instantanea(env.jugador(), v.vista));
                } catch (RuntimeException | LinkageError ex) { // a link error is a failed snapshot too (r17-3)
                    valor = null;
                }
                if (valor != null) {
                    try {
                        env.msgs = Instantanea.trocea(j.conexion, v.id, v.rev + 1, valor, lim.maxParte(), lim.maxPartes());
                        for (Instantanea.Mensaje m : env.msgs) {
                            int b = m.valor().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
                            if (b > MAX_BYTES_MENSAJE) throw new IllegalArgumentException("mensaje de " + b + " bytes"); // r3-10
                            env.bytes += b;
                        }
                    } catch (IllegalArgumentException demasiado) {
                        env.msgs = null;
                    }
                }
                if (env.msgs == null) {
                    it.remove();
                    // no revision ever sent: the chest; one already sent: keep waiting for its «listo» (r9-5)
                    if (v.rev == 0) fallo(env.jugador(), j, v);
                    continue;
                }
            }
            if (!presupuesto.cabe(env.bytes)) break; // the rest waits for the next tick, in order
            it.remove();
            v.rev++;
            for (Instantanea.Mensaje m : env.msgs) envia(env.jugador(), m.nombre(), m.valor());
        }
    }

    // ───────────────────────────── orders from the mod ─────────────────────────────

    private Visita viva(Jugador j, String id) {
        Visita v = j.visita;
        return v != null && !v.muerta && v.id.equals(id) ? v : null;
    }

    /**
     * {@code x3 <family> <verb> <connection> …} typed by this player ({@code a} = the words after the family). Returns
     * false when it was not a valid order of this connection (the plugin may log it); invalid orders do no work.
     */
    public boolean orden(UUID u, String[] a, long ahora) {
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        Jugador j = jugadores.get(u);
        if (j == null || a == null || a.length < 2 || a.length > 7) return false;
        for (String s : a) if (s == null || s.length() > 64) return false;
        boolean dinero = a[0].equals("compra") || a[0].equals("estado");
        // the two acks of an opening take no token (r5-6): each is accepted once per opening and does no work
        // acks, «menu» and «pide» of a visit take no token: each is cheap and bounded on its own (r5-6, r7-7, r8-4)
        boolean acuse = a[0].equals("abierto") || a[0].equals("listo") || a[0].equals("menu") || a[0].equals("pide") || a[0].equals("fuera");
        if (!acuse && !(dinero ? j.dinero : j.cubo).coge(ahora)) return false;
        if (!a[1].equals(j.conexion)) return false; // an order of another connection (old region, old login)
        caduca(u, j, ahora);
        if (a.length >= 3 && j.caducada != null && a[2].equals(j.caducada.id) && !a[0].equals("estado") && ahora - j.cierreReenviado >= SALUDO_MS) {
            j.cierreReenviado = ahora; // at most every 3 s, whatever the order (r6-6)
            envia(u, "cierra", j.conexion + "." + j.caducada.id + "." + j.caducada.n);
        }
        switch (a[0]) {
            case "hola" -> {
                if (a.length != 3 || !a[2].equals(String.valueOf(X3.VERSION))) return false;
                if (!j.capaz) {
                    j.capaz = true;
                    recupera(u, j, ahora);
                }
                return true;
            }
            case "abierto" -> {
                Visita v = a.length == 4 ? viva(j, a[2]) : null;
                if (v == null || !a[3].equals(String.valueOf(v.n))) return false;
                if (v.confirmada) return true; // a repeat of an accepted ack changes nothing (Codex r2-3)
                if (ahora - v.abierta > lim.plazoAbrirMs()) { // late, even before the next tick (Codex r1-4)
                    fallo(u, j, v);
                    return true;
                }
                v.confirmada = true;
                return true;
            }
            case "listo" -> {
                Visita v = a.length == 5 && X3.es(X3.SEQ, a[4]) ? viva(j, a[2]) : null;
                if (v != null && v.lista && a[3].equals(String.valueOf(v.n))) return true; // repeat: nothing (r2-3)
                if (v == null || !v.confirmada || !a[3].equals(String.valueOf(v.n)) || Long.parseLong(a[4]) < 1 || Long.parseLong(a[4]) > v.rev) return false; // any sent revision (r3-6)
                if (ahora - v.abierta > lim.plazoFotoMs()) {
                    fallo(u, j, v);
                    return true;
                }
                v.lista = true;
                v.ultimaPeticion = ahora; // the visit's life starts when it is ready (r9-6)
                return true;
            }
            case "pide" -> { // pide <conn> <visit> <id>: renewed and answered «renueva c.visit.id» (r7-5)
                Visita v = a.length == 4 && X3.es(X3.HEX8, a[3]) ? viva(j, a[2]) : null;
                if (v == null || !v.lista) return false;
                v.ultimaPeticion = ahora; // renewing is cheap and always done (no token, r8-4)
                envia(u, "renueva", j.conexion + "." + v.id + "." + a[3]);
                if (ahora - v.refrescoPide >= REFRESCO_PIDE_MS) { // the snapshot it brings is limited apart
                    v.refrescoPide = ahora;
                    refresca(u);
                }
                return true;
            }
            case "menu" -> {
                // the mod does not draw the view it was asked to open: the chest, at once and once
                // menu <conn> <visit> <n>: only for that very opening (a late one never cancels the next, Codex r1-6)
                Visita v = a.length == 4 ? viva(j, a[2]) : null;
                if (v == null || v.confirmada || !a[3].equals(String.valueOf(v.n))) return false;
                fallo(u, j, j.visita);
                return true;
            }
            case "fuera" -> {
                // fuera <conn> <visit> <n>: the player left the screens of that loaded visit (closed it, or went to
                // another menu). It dies now, without «cierra» (the mod already dropped it) and without a chest, so
                // nothing else is sent to a screen he is no longer looking at (T1 r1 #7). The same for an opening
                // that never got ready because another screen was in its place (the pause menu, a chest, T1 r2 #7):
                // the mod drops it and says so, and no fallback chest is opened over what the player is doing
                Visita v = a.length == 4 ? viva(j, a[2]) : null;
                if (v == null || !a[3].equals(String.valueOf(v.n))) return false;
                v.muerta = true;
                j.cotizaciones.clear();
                j.peticiones.clear();
                cola.removeIf(e -> e.jugador().equals(u));
                return true;
            }
            case "cotiza" -> {
                return cotiza(u, j, a, ahora);
            }
            case "compra" -> {
                return compra(u, j, a, ahora);
            }
            case "estado" -> {
                return estado(u, j, a, ahora);
            }
            default -> {
                return false;
            }
        }
    }

    private boolean cotiza(UUID u, Jugador j, String[] a, long ahora) {
        // cotiza <conn> <visit> <request> <product> <fingerprint> <quantity>
        if (a.length != 7 || !X3.es(X3.HEX8, a[3]) || !X3.es(X3.PRODUCTO, a[4]) || !X3.es(X3.HEX16, a[5]) || !X3.es(X3.ENTERO, a[6])) return false;
        Visita v = viva(j, a[2]);
        int n = Integer.parseInt(a[6]);
        if (v == null || !v.lista || n < 1 || n > 999_999) return false;
        Cotizacion c;
        String vale = null;
        long caduca = 0;
        try {
            vale = X3.hex16();
            caduca = relojMonotono.getAsLong() + Math.multiplyExact(lim.vidaCotizacionMs(), 1_000_000L); // monotonic ns (r22-2)
            String vl = vale;
            long cd = caduca;
            c = avisoCon(() -> fam.cotiza(u, v.id, a[4], a[5], n, vl, cd));
        } catch (RuntimeException | LinkageError e) {
            c = null;
        }
        if (c == null) return true; // nothing to quote: the dialog keeps its «no disponible»
        if (!c.jugador().equals(u) || !c.familia().equals(familia) || !c.visita().equals(v.id) || !c.producto().equals(a[4])
                || !c.huella().equals(a[5]) || c.cantidad() != n || !c.vale().equals(vale) || c.caduca() != caduca)
            throw new IllegalStateException("cotizacion ajena de " + familia); // the voucher and deadline are always ours (r5-2)
        j.cotizaciones.put(c.vale(), c);
        j.peticiones.put(c.vale(), a[3]);
        while (j.cotizaciones.size() > MAX_COTIZACIONES) {
            String viejo = j.cotizaciones.keySet().iterator().next();
            j.cotizaciones.remove(viejo);
            j.peticiones.remove(viejo);
        }
        envia(u, "cot", c.mensaje(j.conexion, a[3]));
        return true;
    }

    private void responde(UUID u, Jugador j, String op, String estado) {
        envia(u, "res", j.conexion + "." + op + "|" + estado);
    }

    private boolean compra(UUID u, Jugador j, String[] a, long ahora) {
        // compra <conn> <visit> <voucher> <op> <seal>
        if (a.length != 6 || !X3.es(X3.HEX8, a[2]) || !X3.es(X3.HEX16, a[3]) || !X3.es(X3.HEX16, a[4]) || !X3.es(X3.HEX8, a[5])) return false;
        String vale = a[3], op = a[4];
        RegistroOperaciones.Registro antes = registro.busca(op);
        if (antes != null) { // a repeat or a collision: nothing is done again
            responde(u, j, op, antes.jugador().equals(u) && antes.familia().equals(familia) && antes.vale().equals(vale) ? antes.estado() : "no:op");
            return true;
        }
        // every check BEFORE the voucher is spent (Codex plan r1-3): a forged or stale order spends nothing
        Visita v = viva(j, a[2]);
        Cotizacion c = j.cotizaciones.get(vale);
        String rechazo = null;
        if (v == null || !v.lista) rechazo = "no:visita";
        else if (c == null) rechazo = "no:vale";
        else if (!c.jugador().equals(u) || !c.familia().equals(familia) || !c.visita().equals(v.id) || !c.sello().equals(a[5])) rechazo = "no:recotiza";
        else if (relojMonotono.getAsLong() - c.caduca() > 0) rechazo = "no:caducada"; // the JVM's monotonic clock (r22-2)
        if (rechazo == null) { // one use: spent BEFORE the reservation (r13-2): a reservation stored whose answer was lost
            j.cotizaciones.remove(vale); // can never be followed by another op with the same voucher; a failed
            j.peticiones.remove(vale); // reservation costs only a new quote
        }
        // a refusal is stored final in the same write (Codex r1-3): no pending row to reconcile
        try {
            antes = registro.reserva(op, u, familia, j.sesion, vale, rechazo != null ? rechazo : RegistroOperaciones.PENDIENTE, ahora);
        } catch (RuntimeException | LinkageError e) {
            // stored or not, unknown (r19-2): its charge never runs, so a pending row it may have left is closed now,
            // conditionally: only while still pending AND it is this attempt's row (player, family, session, voucher), so
            // another region's reservation of the same id is never touched (r20-1); if that fails too, the plugin's
            // reconciliation closes it (§5)
            try {
                registro.abortaIncierta(op, u, familia, j.sesion, vale);
            } catch (RuntimeException | LinkageError otro) {
                // the reconciliation's job
            }
            return true; // no answer: the mod asks «estado»
        }
        if (antes != null) { // lost the race for this id (another region): nothing is done
            responde(u, j, op, antes.jugador().equals(u) && antes.familia().equals(familia) && antes.vale().equals(vale) ? antes.estado() : "no:op");
            return true;
        }
        if (rechazo != null) { // already stored final by the reservation: answer and refresh only
            responde(u, j, op, rechazo);
            refresca(u);
            return true;
        }
        Resultado r;
        try {
            r = avisoCon(() -> fam.cobra(u, c, op));
        } catch (RuntimeException | LinkageError e) {
            r = Resultado.pendiente(); // unknown: never reported as failed
        }
        if (r == null || r.estado() == null || !valido(r.estado())) r = Resultado.pendiente();
        // «ok» is never written here (r8-1): the stored state is the truth; an «ok» the transaction has not stored yet
        // is told as pending. A refusal returned by cobra is written (the row is still pending, nothing was moved).
        if (r.estado().startsWith("no:")) registro.termina(op, r.estado());
        RegistroOperaciones.Registro guardado = registro.busca(op);
        String estado = guardado == null ? RegistroOperaciones.PENDIENTE : guardado.estado();
        responde(u, j, op, estado);
        if (guardado != null && guardado.final_()) refresca(u);
        return true;
    }

    private boolean estado(UUID u, Jugador j, String[] a, long ahora) {
        // estado <conn> <op>
        if (a.length != 3 || !X3.es(X3.HEX16, a[2])) return false;
        String op = a[2];
        // an id nobody has seen is closed for ever as «anulada»: its order can no longer run here or in any region (r1-4)
        RegistroOperaciones.Registro r = registro.reserva(op, u, familia, j.sesion, "-", RegistroOperaciones.ANULADA, ahora);
        String estado = r == null ? RegistroOperaciones.ANULADA : r.jugador().equals(u) && r.familia().equals(familia) ? r.estado() : "no:op";
        responde(u, j, op, estado);
        if (r != null && r.final_() && r.jugador().equals(u)) refresca(u); // balance after a result whose answer was lost (r3-7)
        return true;
    }

    private static boolean valido(String estado) {
        return X3.es(X3.ESTADO, estado);
    }

    /** The plugin closes a pending operation (async charge finished, or its own reconciliation decided). */
    public boolean termina(UUID u, String op, Resultado r) {
        presupuesto.fuera(); // never from inside the plugin's own callback (r14-3..6)
        if (r == null || r.estado() == null || !valido(r.estado()) || r.estado().equals(RegistroOperaciones.PENDIENTE)) return false;
        // ownership before any write (r6-1): the stored op must be this player's and this family's
        RegistroOperaciones.Registro antes = registro.busca(op);
        if (antes == null || !antes.jugador().equals(u) || !antes.familia().equals(familia)) return false;
        // «ok» is never written here (r7-1): only the plugin's transaction writes it, together with the money; termina
        // then just tells the player what is stored. A refusal (reconciliation) is written: the charge's row lock sees it.
        boolean hecho = !r.estado().startsWith("ok") && registro.termina(op, r.estado());
        // the async transaction may have written the final state itself: tell the player whatever is stored (r5-8)
        RegistroOperaciones.Registro fin = registro.busca(op);
        Jugador j = jugadores.get(u);
        if (j != null && fin != null && fin.final_() && fin.jugador().equals(u) && fin.familia().equals(familia)) {
            responde(u, j, op, fin.estado());
            refresca(u);
        }
        return hecho;
    }

    /** For tests: the visits queued for export right now. */
    List<String> colaDe() {
        List<String> r = new ArrayList<>();
        for (Envio e : cola) r.add(e.jugador + ":" + e.visita);
        return r;
    }
}
