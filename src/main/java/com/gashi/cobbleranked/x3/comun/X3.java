package com.gashi.cobbleranked.x3.comun;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Common contract x3 (CONTRATO-X3.md): the patterns every field must match on both sides, ids, sha8 and the exact
 * decimal form of prices. No Bukkit and no Minecraft classes: the same source is copied into plugins and the mod.
 */
public final class X3 {
    /**
     * Contract version spoken by this library (the mod greets with it; the plugin opens the mod only on an exact match).
     * 2 (T1 r2): attempt marks name their visit, navigation carries its visit, {@code fuera} and {@code visto}. A mod
     * that speaks 1 is «not capable» for a plugin that speaks 2 (it gets what it got before x3), and the other way round.
     */
    public static final int VERSION = 2;

    public static final Pattern HEX8 = Pattern.compile("[0-9a-f]{8}");
    public static final Pattern HEX16 = Pattern.compile("[0-9a-f]{16}");
    public static final Pattern FAMILIA = Pattern.compile("[a-z][a-z0-9_]{0,15}");
    public static final Pattern VISTA = Pattern.compile("[a-z0-9_:.-]{1,64}");
    public static final Pattern PRODUCTO = Pattern.compile("[A-Za-z0-9_.:+#-]{1,64}");
    public static final Pattern MONEDA = Pattern.compile("[a-z][a-z0-9_]{0,15}");
    public static final Pattern ENTERO = Pattern.compile("0|[1-9][0-9]{0,8}");
    public static final Pattern SEQ = Pattern.compile("0|[1-9][0-9]{0,17}");
    /** Canonical decimal: no sign, no leading zeros, no trailing fractional zeros, at most 12 decimals. */
    public static final Pattern DECIMAL = Pattern.compile("(0|[1-9][0-9]{0,14})(\\.[0-9]{0,11}[1-9])?");
    /** An operation state: {@code pendiente}, {@code ok}, {@code ok:<extra>}, {@code no:<reason>} (shared by both sides, r9-4). */
    public static final Pattern ESTADO = Pattern.compile("pendiente|ok|(ok|no):[a-z0-9_]{1,32}");
    /** A server value placed in a command argument: one argument, as KIT-DATOS §5. */
    public static final Pattern ARGUMENTO = Pattern.compile("[A-Za-z0-9_:.+#-]{1,64}");

    private static final SecureRandom RND = new SecureRandom();

    private X3() {}

    public static boolean es(Pattern p, String s) {
        return s != null && p.matcher(s).matches();
    }

    public static String hex8() {
        return String.format("%08x", RND.nextInt());
    }

    public static String hex16() {
        return String.format("%016x", RND.nextLong());
    }

    public static String sha8(String s) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(8);
            for (int i = 0; i < 4; i++) sb.append(Character.forDigit((h[i] >> 4) & 15, 16)).append(Character.forDigit(h[i] & 15, 16));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The canonical text of an exact amount (≥ 0); throws for a negative or over-long one. */
    public static String decimal(BigDecimal d) {
        if (d == null || d.signum() < 0) throw new IllegalArgumentException("decimal: " + d);
        String s = d.signum() == 0 ? "0" : d.stripTrailingZeros().toPlainString();
        if (!DECIMAL.matcher(s).matches()) throw new IllegalArgumentException("decimal: " + s);
        return s;
    }

    /** The exact amount of a canonical text, or null when it is not canonical. */
    public static BigDecimal decimal(String s) {
        return es(DECIMAL, s) ? new BigDecimal(s) : null;
    }

    /** {@code a|b|c} → [a, b, c] keeping empty fields; never more than {@code max} fields (then null). */
    public static List<String> campos(String s, char sep, int max) {
        List<String> r = new ArrayList<>();
        if (s == null) return null;
        int i = 0;
        for (int j; (j = s.indexOf(sep, i)) >= 0; i = j + 1) {
            r.add(s.substring(i, j));
            if (r.size() > max) return null;
        }
        r.add(s.substring(i));
        return r.size() > max ? null : r;
    }
}
