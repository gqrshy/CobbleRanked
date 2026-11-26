package com.gashi.cobbleranked.x3.servidor;

import java.util.UUID;

/**
 * Where the result of each paying operation lives (§5b.7), keyed by the operation id the mod made. It must be shared
 * by every region (the plugin's MariaDB table, unique key on {@code op}), so a player who changes region can still ask
 * how his purchase ended, and it must be the SAME database as the money: the plugin's {@code cobra} writes the final
 * state of the operation in the transaction that moves the money and records the delivery (Codex plan r1-1).
 * {@link #reserva} is the only gate: one operation id is charged at most once, and an id first seen by a state query
 * is closed as {@code no:anulada}, so the order can never run afterwards in any region (r1-4).
 */
public interface RegistroOperaciones {
    String PENDIENTE = "pendiente", ANULADA = "no:anulada", OCUPADO = "no:ocupado", OTRA_SESION = "no:sesion", ABORTADA = "no:abortada";

    /** States: {@code pendiente}, {@code ok}, {@code ok:<extra>}, {@code no:<reason>}. {@code vale}: "-" for an annulled id. */
    record Registro(String op, UUID jugador, String familia, String sesion, String vale, String estado, long creada) {
        public Registro {
            if (!com.gashi.cobbleranked.x3.comun.X3.es(com.gashi.cobbleranked.x3.comun.X3.ESTADO, estado) || jugador == null)
                throw new IllegalArgumentException("registro: " + estado); // r10-2: a state the mod would drop never exists
        }

        public boolean final_() {
            return !estado.equals(PENDIENTE);
        }
    }

    /**
     * Atomically creates {@code op} with {@code estado} ({@link #PENDIENTE} for a purchase, {@link #ANULADA} for a query
     * of an unknown id) and returns null; when it already exists (any player, family or region) it changes nothing and
     * returns the existing record. A purchase ({@link #PENDIENTE}) while this player already has another pending
     * operation of this family is stored final as {@link #OCUPADO} and that new record is returned (Codex r2-1): at
     * most one pending purchase per player and family across every region, whatever the client remembers. In MariaDB:
     * one transaction that locks the player's row of that family ({@code SELECT … FOR UPDATE}) before the insert.
     * A purchase whose {@code sesion} is not the one stored by {@link #sesion} for this player and family (or with none
     * stored) is stored final as {@link #OTRA_SESION} and that record is returned (Codex r13-1), checked under the same
     * lock: an order still queued in a region the player left can never be charged once another region took over.
     * Other states (a refusal, {@link #ANULADA}) charge nothing and are stored whatever the session.
     */
    Registro reserva(String op, UUID jugador, String familia, String sesion, String vale, String estado, long ahora);

    /**
     * This connection ({@code sesion}, the library's connection id) now owns the purchases of this player and family in
     * every region; the previous one loses them. It takes over only when its {@code generacion} (the connection's number
     * in the player's network-wide order, see {@link ServidorX3#canalRegistrado}) is higher than the owner's, or equal with a
     * higher {@code orden} (a re-register or a plugin reload of the same connection, ordered by that server's clock); the
     * owner's own session again changes nothing. A late or retried write of an older registration, whatever happened to
     * its first attempt, never takes them back (Codex r14-2, r15-1, r16-1, r17-2). In MariaDB: owner session, generation
     * and order on the player's row of that family, under the same row lock {@link #reserva} takes. Called when the mod
     * greets, before its recovery is sent; a throw is retried. {@code sesion}: 16 hex, random, one per connection.
     * The plugin's {@code cobra} transaction locks that same row and charges only if the operation's {@code sesion} still
     * owns it; otherwise it writes {@link #OTRA_SESION} (Codex r14-1): an operation reserved in a region the player then
     * left is never charged after the new region took over.
     */
    /** @return true when {@code sesion} owns the purchases after this call (read under the same lock, r18-1). */
    boolean sesion(UUID jugador, String familia, String sesion, long generacion, long orden);

    /**
     * Velocity's integration calls this when it raises the player's generation (every login and server switch), BEFORE
     * the player reaches the new server: every session of a lower generation loses the purchases at once, in every family,
     * and none of a lower generation can take them again (Codex r17-1). An operation reserved in the region the player is
     * leaving is then refused by its charge's transaction ({@link #OTRA_SESION}) even before the new region greets. In
     * MariaDB: the player's current generation, raised under the same row locks.
     */
    void revoca(UUID jugador, long generacion);

    /**
     * The player left the server of {@code sesion}: if it still owns his purchases of this family it gives them up (its
     * generation and order stay, so no older session can take them), under the same row lock (Codex r22-1).
     */
    void suelta(UUID jugador, String familia, String sesion);

    /** The connection that owns the purchases of this player and family now, or null. */
    String sesionDe(UUID jugador, String familia);

    /** Moves a pending operation to its final state (it must match {@code X3.ESTADO}, else refused); a final one never changes again (returns false). */
    boolean termina(String op, String estado);

    Registro busca(String op);

    /**
     * A reservation whose result was lost (its write threw): atomically moves {@code op} to {@link #ABORTADA} only if it is
     * still pending and is exactly that attempt's row (this player, family, session and voucher); anything else is left
     * alone, so another region's reservation of the same id is never cancelled (Codex r19-2, r20-1). Its charge never ran.
     */
    boolean abortaIncierta(String op, UUID jugador, String familia, String sesion, String vale);

    /** The pending operation of this player and family if any (never hidden by a newer final one), else the newest created at or after {@code desde}, or null. */
    Registro ultima(UUID jugador, String familia, long desde);
}
