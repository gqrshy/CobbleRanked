package com.gashi.cobbleranked.presentation.fancymenu;

import java.util.Map;

/**
 * 2.2.0 · how the PokéNav v3 template ({@link Tienda3}) sends in this plugin: the same console commands and the same
 * per-player cache as {@code Fm.set}, with one difference the template needs: a write that does not go out is
 * THROWN (today's {@code set} only forgets it), so a card is never shown with values of two products and the review
 * dialog never keeps an old product over a new payment command. Values travel exactly as given.
 * No Minecraft here, so the tests run it against a stand-in of the command dispatcher.
 */
final class EnvioV3 implements Tienda3.Envio {

    /** Runs a console command as the player ({@code execute as <uuid> run …}); false when it failed. */
    interface Consola {
        boolean manda(String cmd);
    }

    private final Consola consola;
    private final Map<String, String> enviados;

    /** {@code enviados}: last value sent per variable to this player (the cache of {@code Fm}). */
    EnvioV3(Consola consola, Map<String, String> enviados) {
        this.consola = consola;
        this.enviados = enviados;
    }

    private static String valor(String v) {
        return v == null || v.isEmpty() ? Tienda3.VACIO : v;
    }

    @Override
    public void pon(String var, String valor) {
        String v = valor(valor);
        if (v.equals(enviados.get(var))) return; // unchanged: not sent again
        if (consola.manda("fmvariable set " + var + " false " + v)) {
            enviados.put(var, v);
            return;
        }
        // not sent: not remembered, and thrown so Tienda3.lista leaves that card hidden until a repaint sends it whole
        enviados.remove(var);
        throw new IllegalStateException("no se pudo enviar " + var);
    }

    /** Shared names ({@code sc_rv_*}): sent whatever was sent before, and forgotten by the cache. */
    @Override
    public void ponSiempre(String var, String valor) {
        enviados.remove(var);
        // a write that did not go out is thrown: Tienda3.revisa closes the dialog on it
        if (!consola.manda("fmvariable set " + var + " false " + valor(valor))) throw new IllegalStateException("no se pudo enviar " + var);
    }

    @Override
    public boolean cambia(String var, String valor) {
        return !valor(valor).equals(enviados.get(var));
    }

    @Override
    public void abre(String pantalla) {
        consola.manda("openguiscreen " + pantalla + " @s");
    }
}
