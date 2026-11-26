package com.gashi.cobbleranked.x3.servidor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** {@link RegistroOperaciones} in memory: for tests (two «regions» share one instance) and nothing else. */
public final class RegistroEnMemoria implements RegistroOperaciones {
    private final Map<String, Registro> ops = new LinkedHashMap<>();
    private final Map<String, Object[]> sesiones = new java.util.HashMap<>(); // player|family -> {owning session, generation, order}
    private final Map<UUID, Long> generaciones = new java.util.HashMap<>(); // player -> current generation (Velocity)

    @Override
    public synchronized boolean sesion(UUID jugador, String familia, String sesion, long generacion, long orden) {
        if (generacion < generaciones.getOrDefault(jugador, 0L)) return false; // revoked: an older connection
        Object[] duena = sesiones.get(jugador + "|" + familia);
        if (duena == null || generacion > (Long) duena[1] || (generacion == (Long) duena[1] && orden > (Long) duena[2]))
            sesiones.put(jugador + "|" + familia, new Object[] {sesion, generacion, orden});
        return sesion.equals(sesionDe(jugador, familia));
    }

    @Override
    public synchronized void revoca(UUID jugador, long generacion) {
        if (generacion <= generaciones.getOrDefault(jugador, 0L)) return;
        generaciones.put(jugador, generacion);
        sesiones.entrySet().removeIf(e -> e.getKey().startsWith(jugador + "|") && (Long) e.getValue()[1] < generacion);
    }

    @Override
    public synchronized void suelta(UUID jugador, String familia, String sesion) {
        Object[] duena = sesiones.get(jugador + "|" + familia);
        if (duena != null && sesion.equals(duena[0])) sesiones.put(jugador + "|" + familia, new Object[] {null, duena[1], duena[2]});
    }

    @Override
    public synchronized String sesionDe(UUID jugador, String familia) {
        Object[] duena = sesiones.get(jugador + "|" + familia);
        return duena == null ? null : (String) duena[0];
    }

    @Override
    public synchronized Registro reserva(String op, UUID jugador, String familia, String sesion, String vale, String estado, long ahora) {
        Registro r = ops.get(op);
        if (r != null) return r;
        if (estado.equals(PENDIENTE) && !java.util.Objects.equals(sesion, sesionDe(jugador, familia))) {
            Registro otra = new Registro(op, jugador, familia, sesion, vale, OTRA_SESION, ahora);
            ops.put(op, otra);
            return otra;
        }
        if (estado.equals(PENDIENTE) && pendiente(jugador, familia) != null) {
            Registro ocupado = new Registro(op, jugador, familia, sesion, vale, OCUPADO, ahora);
            ops.put(op, ocupado);
            return ocupado;
        }
        ops.put(op, new Registro(op, jugador, familia, sesion, vale, estado, ahora));
        return null;
    }

    private Registro pendiente(UUID jugador, String familia) {
        for (Registro x : ops.values()) if (!x.final_() && x.jugador().equals(jugador) && x.familia().equals(familia)) return x;
        return null;
    }

    @Override
    public synchronized boolean termina(String op, String estado) {
        Registro r = ops.get(op);
        if (r == null || r.final_() || estado == null || estado.equals(PENDIENTE) || !com.gashi.cobbleranked.x3.comun.X3.es(com.gashi.cobbleranked.x3.comun.X3.ESTADO, estado)) return false;
        ops.put(op, new Registro(op, r.jugador(), r.familia(), r.sesion(), r.vale(), estado, r.creada()));
        return true;
    }

    @Override
    public synchronized boolean abortaIncierta(String op, UUID jugador, String familia, String sesion, String vale) {
        Registro r = ops.get(op);
        if (r == null || r.final_() || !r.jugador().equals(jugador) || !r.familia().equals(familia) || !r.sesion().equals(sesion)
                || !r.vale().equals(vale)) return false;
        return termina(op, ABORTADA);
    }

    @Override
    public synchronized Registro busca(String op) {
        return ops.get(op);
    }

    @Override
    public synchronized Registro ultima(UUID jugador, String familia, long desde) {
        Registro p = pendiente(jugador, familia);
        if (p != null) return p;
        Registro u = null;
        for (Registro r : ops.values())
            if (r.jugador().equals(jugador) && r.familia().equals(familia) && r.creada() >= desde && !r.vale().equals("-")) u = r;
        return u;
    }
}
