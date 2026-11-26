package com.gashi.cobbleranked.x3.comun;

import java.util.ArrayList;
import java.util.List;

/**
 * A snapshot (§5b.4): one value per visit and revision, split into parts {@code p<i>} and closed by a manifest
 * {@code m} sent last. Part: {@code <conn>.<visit>.<rev>.<i>.<n>|<data>}. Manifest:
 * {@code <conn>.<visit>.<rev>.<n>.<sha8 part 0>…<sha8 part n-1>}. The receiver uses it whole or not at all: every part
 * of the same connection, visit and revision present, each matching its sha8, never an older revision than the one in
 * use. Works over a stream (channel) and over latest-value registers (variables) alike.
 */
public final class Instantanea {
    public record Mensaje(String nombre, String valor) {}

    /** A whole snapshot as the receiver accepted it. */
    public record Foto(String conexion, String visita, long rev, String valor) {}

    private Instantanea() {}

    /**
     * The messages of one snapshot in send order (parts, then the manifest). Throws when the value needs more than
     * {@code maxPartes} parts of {@code maxParte} characters.
     */
    public static List<Mensaje> trocea(String conexion, String visita, long rev, String valor, int maxParte, int maxPartes) {
        if (!X3.es(X3.HEX8, conexion) || !X3.es(X3.HEX8, visita) || rev < 0 || maxParte < 1) throw new IllegalArgumentException("trocea");
        if (maxParte < 2) throw new IllegalArgumentException("trocea");
        // cut points never split a surrogate pair: each part must survive UTF-8 on its own (Codex r1-9)
        List<Integer> cortes = new ArrayList<>();
        cortes.add(0);
        for (int ini = 0; ini < valor.length(); ) {
            int fin = Math.min(valor.length(), ini + maxParte);
            if (fin < valor.length() && Character.isHighSurrogate(valor.charAt(fin - 1))) fin--;
            cortes.add(fin);
            ini = fin;
            if (cortes.size() - 1 > maxPartes) break;
        }
        if (cortes.size() == 1) cortes.add(0);
        int n = cortes.size() - 1;
        if (n > maxPartes) throw new IllegalArgumentException(valor.length() + " caracteres no caben en " + maxPartes + " partes");
        List<Mensaje> out = new ArrayList<>(n + 1);
        StringBuilder m = new StringBuilder(conexion).append('.').append(visita).append('.').append(rev).append('.').append(n);
        for (int i = 0; i < n; i++) {
            String d = valor.substring(cortes.get(i), cortes.get(i + 1));
            out.add(new Mensaje("p" + i, conexion + "." + visita + "." + rev + "." + i + "." + n + "|" + d));
            m.append('.').append(X3.sha8(d));
        }
        out.add(new Mensaje("m", m.toString()));
        return out;
    }

    /** Characters a manifest of {@code maxPartes} parts can take (its own limit, not a part's, Codex r3-10). */
    public static int maxManifiesto(int maxPartes) {
        return 8 + 1 + 8 + 1 + 18 + 1 + 3 + maxPartes * 9;
    }

    /**
     * Receiver side: keeps parts and manifests per revision (at most {@link #REVISIONES} revisions newer than the one in
     * use, the oldest dropped first) and checks for a whole snapshot whenever any of them arrives (Codex r3-9). One per
     * family and connection.
     */
    public static final class Ensamblador {
        static final int REVISIONES = 2;
        private final int maxPartes, maxParte;
        private String conexion, visita;
        private long rev = -1;
        private Foto foto;

        private static final class Rev {
            int n = -1;
            String[] partes;
            boolean[] buenas; // checked against the manifest once (r4-6)
            List<String> manifiesto;
        }

        private final java.util.TreeMap<Long, Rev> revs = new java.util.TreeMap<>();

        public Ensamblador(int maxPartes, int maxParte) {
            this.maxPartes = maxPartes;
            this.maxParte = maxParte;
        }

        /** A new connection or a new visit: nothing of the previous one counts. */
        public void reinicia(String conexion, String visita) {
            this.conexion = conexion;
            this.visita = visita;
            rev = -1;
            foto = null;
            revs.clear();
        }

        public Foto foto() {
            return foto;
        }

        private Rev de(long r, int n) {
            Rev x = revs.get(r);
            if (x == null) {
                if (revs.size() >= REVISIONES) {
                    if (r < revs.firstKey()) return null; // older than every kept one: not worth memory
                    revs.pollFirstEntry();
                }
                x = new Rev();
                revs.put(r, x);
            }
            if (x.n < 0) {
                x.n = n;
                x.partes = new String[n];
                x.buenas = new boolean[n];
            }
            return x.n == n ? x : null;
        }

        /** A part or a manifest; returns the new whole snapshot when this message completed one, else null. */
        public Foto recibe(String nombre, String valor) {
            if (conexion == null || visita == null || nombre == null || valor == null) return null;
            if (nombre.equals("m")) return manifiesto(valor);
            if (nombre.length() < 2 || nombre.charAt(0) != 'p') return null;
            int barra = valor.indexOf('|');
            if (barra < 0) return null;
            List<String> c = X3.campos(valor.substring(0, barra), '.', 5);
            if (c == null || c.size() != 5 || !c.get(0).equals(conexion) || !c.get(1).equals(visita)) return null;
            if (!X3.es(X3.SEQ, c.get(2)) || !X3.es(X3.ENTERO, c.get(3)) || !X3.es(X3.ENTERO, c.get(4))) return null;
            long r = Long.parseLong(c.get(2));
            int i = Integer.parseInt(c.get(3)), n = Integer.parseInt(c.get(4));
            if (r <= rev || n < 1 || n > maxPartes || i >= n || !nombre.equals("p" + i)) return null;
            String d = valor.substring(barra + 1);
            if (d.length() > maxParte) return null;
            Rev x = de(r, n);
            if (x == null) return null;
            x.partes[i] = d;
            x.buenas[i] = false;
            return completa(r, x);
        }

        private Foto manifiesto(String valor) {
            if (valor.length() > maxManifiesto(maxPartes)) return null;
            List<String> c = X3.campos(valor, '.', 4 + maxPartes);
            if (c == null || c.size() < 5 || !c.get(0).equals(conexion) || !c.get(1).equals(visita)) return null;
            if (!X3.es(X3.SEQ, c.get(2)) || !X3.es(X3.ENTERO, c.get(3))) return null;
            long r = Long.parseLong(c.get(2));
            int n = Integer.parseInt(c.get(3));
            if (r <= rev || n < 1 || n > maxPartes || c.size() != 4 + n) return null;
            for (int i = 0; i < n; i++) if (!X3.es(X3.HEX8, c.get(4 + i))) return null;
            Rev x = de(r, n);
            if (x == null) return null;
            x.manifiesto = c.subList(4, 4 + n);
            return completa(r, x);
        }

        private Foto completa(long r, Rev x) {
            if (x.manifiesto == null) return null;
            boolean todas = true;
            for (int i = 0; i < x.n; i++) {
                if (x.partes[i] == null) {
                    todas = false;
                    continue;
                }
                if (x.buenas[i]) continue;
                if (X3.sha8(x.partes[i]).equals(x.manifiesto.get(i))) x.buenas[i] = true;
                else {
                    x.partes[i] = null; // a damaged or foreign part: wait for a good one
                    todas = false;
                }
            }
            if (!todas) return null;
            StringBuilder sb = new StringBuilder();
            for (String p : x.partes) sb.append(p);
            rev = r;
            revs.headMap(r, true).clear();
            foto = new Foto(conexion, visita, r, sb.toString());
            return foto;
        }
    }
}
