package com.gashi.cobbleranked.x3.fabric;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.gashi.cobbleranked.x3.adaptador.AdaptadorX3;
import com.gashi.cobbleranked.x3.comun.Limites;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.command.CommandManager;
import net.minecraft.text.Text;
import net.minecraft.network.packet.s2c.common.CustomPayloadS2CPacket;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Fabric side of {@link AdaptadorX3} (PLAN-T1 §3a.2, «adaptador Fabric» for the server mods of the tanda: Buzón in
 * CustomCoreSCC, PokéParadas in pokenpc), the twin of {@code X3Bukkit}. Copied unchanged into each server mod together
 * with the library, under the mod's own package (Fabric mods share one class loader: two copies with the same names
 * would be one).
 *
 * <ul>
 *   <li><b>Out:</b> channel {@code sc:x3}, sent as the same packet Arclight's {@code CraftPlayer.sendPluginMessage}
 *       builds (a {@code DiscardedPayload} (Mojang name) carrying the bytes, Arclight's own constructor), so nothing is registered in
 *       Fabric's payload registry: the Bukkit plugins of the tanda send on the same channel through Bukkit.</li>
 *   <li><b>In:</b> the mod's {@code /x3 <family> …} commands. The Bukkit adapters take theirs before any command lookup
 *       and let the rest through; this one registers {@code x3 <family> <rest>} in Brigadier for each of its own
 *       families only (two mods merge under the same {@code x3} literal without overriding each other).</li>
 *   <li><b>Channel:</b> the client's {@code sc:x3} registration as Bukkit tracks it ({@code getListeningPluginChannels},
 *       by reflection, as the mod already reaches Bukkit), checked on join and every second for whoever has not.</li>
 * </ul>
 * <p>SCCobbleExpedition (T6, 25-11): this mod is built with Yarn names, so this file is the T1 X3Fabric with only the
 * Minecraft names translated (Mojang → Yarn 1.21.1+build.3); its logic is the same line by line. The rest of the library
 * ({@code adaptador}, {@code comun}, {@code servidor}) is copied unchanged but for the package.
 * Main thread only. Fabric has no unregister: after {@link #desactiva} every callback does nothing.
 */
public final class X3Fabric {
    public static final String CANAL = "sc:x3";
    private static final Identifier ID = Identifier.of("sc", "x3");

    private final Supplier<MinecraftServer> servidor;
    private final Consumer<String> log;
    private final AdaptadorX3 adaptador;
    private final Set<String> familias = new LinkedHashSet<>();
    /**
     * Players whose channel registration was already told to the adapter, with the player object (the connection) it
     * was told for. (cierre faseB4-24, H141) By connection, not by UUID: a substitute login that registers before the
     * disconnect of the earlier one is told as a new registration (its own greeting), never skipped.
     */
    private final java.util.Map<UUID, ServerPlayerEntity> registrados = new java.util.HashMap<>();
    /**
     * (cierre faseB4-7 #9) Players whose connection sent a registration or withdrawal of {@code sc:x3} through Fabric's
     * events: from then on those events decide, and the poll of Bukkit's record no longer touches them. (cierre
     * faseB4-24, H141) Kept with the connection that sent them: a new login is reconciled by the poll again.
     */
    private final java.util.Map<UUID, ServerPlayerEntity> porEventos = new java.util.HashMap<>();
    private volatile boolean activo;
    private int ticks;
    private Method bukkitJugador, canales;
    private boolean sinBukkit;

    public X3Fabric(Supplier<MinecraftServer> servidor, Consumer<String> log) {
        this.servidor = servidor;
        this.log = log;
        this.adaptador = new AdaptadorX3(new AdaptadorX3.Plataforma() {
            @Override
            public void envia(UUID u, byte[] m) {
                ServerPlayerEntity p = jugador(u);
                if (p == null) throw new IllegalStateException("sin jugador");
                // (cierre 26, §9.3) only the connection whose registration the adapter was told, still taking packets:
                // a send the transport would drop is no order that left
                if (p.isDisconnected() || registrados.get(u) != p || !p.networkHandler.isConnectionOpen()) throw new IllegalStateException("sin canal");
                p.networkHandler.sendPacket(new CustomPayloadS2CPacket(carga(m)));
            }

            @Override
            public boolean inventarioAbierto(UUID u) {
                ServerPlayerEntity p = jugador(u);
                return p == null || p.currentScreenHandler != p.playerScreenHandler; // nobody to open a chest for, or one open
            }

            @Override
            public void avisa(UUID u, String texto) {
                ServerPlayerEntity p = jugador(u);
                if (p != null) p.sendMessage(Text.literal(texto));
            }

            @Override
            public AdaptadorX3.Envio enlace(UUID u) {
                ServerPlayerEntity p = jugador(u);
                // (cierre faseB4-12 #4) nobody to say it to: still owed; (cierre faseB4-13 #5) nor a link that takes no
                // more; (cierre faseB4-15) nor a write the link did not confirm
                return p == null || p.isDisconnected() ? null : envio(p, p.networkHandler);
            }

            @Override
            public void registra(String texto) {
                X3Fabric.this.log.accept(texto);
            }

            @Override
            public boolean enHiloServidor() { // (T1 cierre faseB4-18) a write's result off it is recorded, applied there
                MinecraftServer s = servidor.get();
                return s != null && s.isOnThread();
            }

            @Override
            public Object conexion(UUID u) { // (plan v3 R1) the netty channel of the login he is on, or unknown
                ServerPlayerEntity p = jugador(u);
                return p == null ? null : conexionDe(p.networkHandler);
            }
        });
    }

    /**
     * (plan v3 R1) What names a login in the ledger of requests every plugin and mod shares: the netty channel of
     * its connection, the same object the Bukkit binding gives. Found from the packet listener by what each field
     * holds (never by its name), read ONCE per listener, the first time it is asked (its join), and kept for its
     * disconnect; null while it cannot be read (then it is «unknown», never an object of this binding's own).
     */
    private final java.util.Map<Object, Object> conexiones = new java.util.WeakHashMap<>();
    private java.lang.reflect.Field[] rutaCanal;
    private boolean sinCanal;

    private Object conexionDe(net.minecraft.server.network.ServerPlayNetworkHandler h) {
        if (h == null) return null;
        Object c = conexiones.get(h);
        if (c != null || sinCanal) return c;
        try {
            if (rutaCanal == null) {
                rutaCanal = AdaptadorX3.busca(h.getClass(), io.netty.channel.Channel.class, 2);
                if (rutaCanal == null) {
                    sinCanal = true;
                    log.accept("x3: no se puede leer el canal de red de la conexión: las peticiones de pantalla se dan por de conexión desconocida.");
                    return null;
                }
            }
            Object o = h;
            for (java.lang.reflect.Field f : rutaCanal) {
                o = f.get(o);
                if (o == null) return null;
            }
            conexiones.put(h, o);
            return o;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    public AdaptadorX3 adaptador() {
        return adaptador;
    }

    /** A family of this mod: declared in the adapter and given its {@code x3 <family>} command. Before {@link #activa}. */
    public AdaptadorX3.Familia familia(String id, Limites lim, AdaptadorX3.Respaldo respaldo) {
        familias.add(id);
        return adaptador.familia(id, lim, respaldo);
    }

    /** Once, in the mod's initializer, after every family was declared. */
    public void activa() {
        activo = true;
        try {
            carga(new byte[0]); // cierre faseB4-2 #3: the channel's one codec is fixed before any message is sent
        } catch (RuntimeException | LinkageError e) { // (cierre faseB4-4 #10) a broken class never aborts the mod's start
            log.accept("x3: el canal no se pudo preparar ahora (" + e + "): se prepara con el primer mensaje.");
        }
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> {
            var raiz = CommandManager.literal("x3");
            for (String fam : familias)
                raiz.then(CommandManager.literal(fam).then(CommandManager.argument("resto", StringArgumentType.greedyString()).executes(ctx -> {
                    ServerPlayerEntity p = ctx.getSource().getPlayer();
                    if (p != null && activo) adaptador.orden(p.getUuid(), fam + " " + StringArgumentType.getString(ctx, "resto"));
                    return 1;
                })));
            dispatcher.register(raiz);
        });
        ServerTickEvents.END_SERVER_TICK.register(s -> {
            if (!activo) return;
            adaptador.tick();
            if (++ticks % 20 == 0) for (ServerPlayerEntity p : s.getPlayerManager().getPlayerList()) {
                // (cierre faseB4-12 #4) what could not be said on his join is tried again, with or without x3
                if (adaptador.debeAlgo(p.getUuid()) && !p.isDisconnected()) adaptador.entra(p.getUuid(), envio(p, p.networkHandler));
                registra(p);
            }
        });
        ServerPlayConnectionEvents.JOIN.register((h, sender, s) -> {
            if (!activo) return;
            // (cierre faseB4-11 #1/#2) what he never saw last time, by chat now; (cierre faseB4-12 #4) through the
            // connection of this very event: the player list may not know him yet
            ServerPlayerEntity j = h.getPlayer();
            // (plan v3 R1) the token of this login, fixed now; (cierre 26, §9.4) a screen of an earlier login is not his
            AdaptadorX3.conexionNueva(j.getUuid(), conexionDe(h));
            adaptador.entra(j.getUuid(), envio(j, h));
            registra(j);
        });
        // (cierre faseB4-6 #8) each registration and withdrawal of sc:x3 as the client sends it, on the server thread:
        // a withdrawal followed by a new registration between two checks of the second still ends the old visits and
        // starts a new generation; the check every second stays as the reconciliation with Bukkit's record
        net.fabricmc.fabric.api.networking.v1.S2CPlayChannelEvents.REGISTER.register((h, sender, s, canales) -> {
            if (canales.contains(ID)) { ServerPlayerEntity p = h.getPlayer(); s.execute(() -> evento(p, true)); }
        });
        net.fabricmc.fabric.api.networking.v1.S2CPlayChannelEvents.UNREGISTER.register((h, sender, s, canales) -> {
            if (canales.contains(ID)) { ServerPlayerEntity p = h.getPlayer(); s.execute(() -> evento(p, false)); }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((h, s) -> {
            if (!activo) return;
            UUID u = h.getPlayer().getUuid();
            // (plan v3 R1) the end of an EARLIER login told late (another player object is already on for this UUID)
            // ends only that link: what the login that is on asked, opened and registered stays
            ServerPlayerEntity ahora = jugador(u);
            boolean actual = ahora == null || ahora == h.getPlayer();
            // (cierre faseB4-24, H141) only the records of THIS connection
            registrados.remove(u, h.getPlayer());
            porEventos.remove(u, h.getPlayer());
            adaptador.sale(u, h, conexionDe(h), actual); // (cierre faseB4-16) the connection that ended, by name
            conexiones.remove(h);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(s -> desactiva());
    }

    /** The server is stopping (or the mod gives up its screens): every opening still waiting is settled now. */
    public void desactiva() {
        if (!activo) return;
        activo = false;
        try {
            adaptador.cierraTodo();
        } finally {
            registrados.clear();
            porEventos.clear();
        }
    }

    /**
     * (cierre faseB4-16) The checked send to ONE connection: its link is the packet listener {@code h} of that very
     * connection (the same object for every send to it, another one after a reconnection); null without one.
     */
    private AdaptadorX3.Envio envio(ServerPlayerEntity p, net.minecraft.server.network.ServerPlayNetworkHandler h) {
        return h == null ? null : AdaptadorX3.envio(h, (t, hecho) -> diceA(p, h, t, hecho));
    }

    /**
     * (cierre faseB4-12 #4, faseB4-15) THE checked send of this binding: one chat line to player {@code p} through the
     * packet listener {@code h} of that very connection; {@code hecho} is told once, on the server thread, true only
     * when the connection CONFIRMED the write of the line's own packet ({@link net.minecraft.network.PacketCallbacks}:
     * its {@code onSuccess} runs when the channel's write future of that packet succeeds, {@code onFailure} when it
     * fails). A link that accepts messages before the send is not enough: it may close between that check and the write.
     * Refused at once (false before returning): no connection, or one that takes no more. A send the server drops
     * without telling (its listener already disconnected) is never confirmed: (cierre faseB4-16) the line stays tied to
     * this connection, which is ending, and goes to his next one as soon as it comes.
     * A player who hides the system chat himself gets nothing, as with {@code sendSystemMessage}: nothing is owed.
     * While the server stops ({@link #desactiva}) no task comes back to the server thread and nothing keeps the queue:
     * then the line is sent over the link that accepts it and told as said at once.
     */
    private void diceA(ServerPlayerEntity p, net.minecraft.server.network.ServerPlayNetworkHandler h, String texto, Consumer<Boolean> hecho) {
        if (h == null || !h.isConnectionOpen()) {
            hecho.accept(false);
            return;
        }
        // what ServerPlayerEntity.sendMessageToClient (Mojang sendSystemMessage) itself asks (acceptsSystemMessages, private): chat hidden = no system line
        if (p.getClientChatVisibility() == net.minecraft.network.message.ChatVisibility.HIDDEN) {
            hecho.accept(true);
            return;
        }
        var paquete = new net.minecraft.network.packet.s2c.play.GameMessageS2CPacket(Text.literal(texto), false);
        MinecraftServer s = p.getServer();
        if (!activo || s == null) {
            h.sendPacket(paquete);
            hecho.accept(true);
            return;
        }
        java.util.concurrent.atomic.AtomicBoolean una = new java.util.concurrent.atomic.AtomicBoolean();
        // (T1 cierre faseB4-18) the result is told NOW, on netty's thread: the adapter records it at once and its server
        // thread applies it (next tick, or the close if the server stops first). Never a task queued on the server,
        // which the stop could leave unrun with the failure still unknown at the close
        h.send(paquete, new net.minecraft.network.PacketCallbacks() {
            @Override
            public void onSuccess() {
                if (una.compareAndSet(false, true)) hecho.accept(true);
            }

            @Override
            public net.minecraft.network.packet.Packet<?> getFailurePacket() {
                if (una.compareAndSet(false, true)) hecho.accept(false);
                return null;
            }
        });
    }

    private ServerPlayerEntity jugador(UUID u) {
        MinecraftServer s = servidor.get();
        return s == null ? null : s.getPlayerManager().getPlayer(u);
    }

    /**
     * Every second and on join. Registered players are checked too (cierre faseB4 #10): a client that withdrew
     * {@code sc:x3} loses its visits now (as on leaving) and a later registration on the same connection starts a new
     * generation. A lookup that could not answer changes nothing.
     */
    private void registra(ServerPlayerEntity p) {
        UUID u = p.getUuid();
        if (porEventos.get(u) == p) return; // (cierre faseB4-7 #9) Fabric's events decide for this connection
        // (cierre 26, §9.2, H202) the substitute is recognised here, before its channel is known: the record of an
        // EARLIER connection ends now (that client's session ends, canalRetirado), even when Bukkit cannot tell yet
        // whether this one listens. Its own registration, when it comes, is a new one
        porEventos.remove(u);
        ServerPlayerEntity antes = registrados.get(u);
        if (antes != null && antes != p) {
            registrados.remove(u);
            adaptador.canalRetirado(u);
        }
        Boolean e = escucha(u);
        if (e == null) return;
        if (e) {
            if (registrados.put(u, p) != p) adaptador.canalRegistrado(u);
        } else if (registrados.remove(u) != null) {
            // withdrawn: no screen or answer goes to it any more; the shared count stays (faseB4-3 #1). (cierre 25, H202) Also
            // the record of an EARLIER connection while this one (the one he has now) has no channel: that client's session
            // ends here (its late disconnect only tells the queue), so the new client never inherits «capable»
            adaptador.canalRetirado(u);
        }
    }

    /**
     * (cierre faseB4-6 #8) The client sent a registration ({@code alta}) or a withdrawal of {@code sc:x3}. Only for the
     * connection that sent it, still on. A registration on a connection already registered is a new one: the old visits
     * end (as on a withdrawal) and a new generation starts.
     */
    private void evento(ServerPlayerEntity p, boolean alta) {
        UUID u = p.getUuid();
        if (!activo || jugador(u) != p || p.isDisconnected()) return;
        porEventos.put(u, p); // (cierre faseB4-7 #9) the events are this connection's source of truth now
        if (alta) {
            if (registrados.put(u, p) == p) adaptador.canalRetirado(u); // a new registration on the SAME connection
            adaptador.canalRegistrado(u);
        } else if (registrados.remove(u) != null) { // (cierre 25, H202) his own record or an earlier connection's
            adaptador.canalRetirado(u);
        }
    }

    /**
     * True when the client registered {@code sc:x3} on this connection (Bukkit's record of it), false when it has not,
     * null when that could not be read now (Bukkit does not know the player yet, a lookup failed).
     */
    private Boolean escucha(UUID u) {
        if (sinBukkit) return false;
        try {
            // resolved without initializing them (r2): a failing static initializer is a retry, not «no Bukkit»
            ClassLoader cl = X3Fabric.class.getClassLoader();
            if (bukkitJugador == null) bukkitJugador = Class.forName("org.bukkit.Bukkit", false, cl).getMethod("getPlayer", UUID.class);
            if (canales == null) canales = Class.forName("org.bukkit.entity.Player", false, cl).getMethod("getListeningPluginChannels");
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            sinBukkit = true; // not Arclight: no screen of the mod is ever asked here
            log.accept("x3: sin Bukkit para ver el canal del cliente (" + e + "): este servidor no abre pantallas del mod.");
            return false;
        } catch (LinkageError e) {
            return fallo(e);
        }
        try {
            // only called once a player is on the server, so Bukkit is up by then (Arclight starts it before any login)
            Object bp = bukkitJugador.invoke(null, u);
            if (bp == null) return null;
            return canales.invoke(bp) instanceof Set<?> s ? s.contains(CANAL) : null;
        } catch (ExceptionInInitializerError | NoClassDefFoundError e) {
            // r3: Bukkit's own initializer failed: the class stays unusable in this loader until a restart, so a retry
            // can never work: given up here, said once
            sinBukkit = true;
            log.accept("x3: Bukkit no se pudo inicializar (" + e + "): este servidor no abre pantallas del mod hasta reiniciar.");
            return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return fallo(e);
        }
    }

    /** One lookup that failed (cierre #10): asked again next second, never given up for everybody; logged once a minute. */
    private Boolean fallo(Throwable e) {
        if (ticks - avisoFallo >= 1200) {
            avisoFallo = ticks;
            log.accept("x3: no se pudo leer el canal del cliente (" + e + "): se reintenta.");
        }
        return null;
    }

    private int avisoFallo = -1200;

    /**
     * The {@code sc:x3} payload with these bytes, always Arclight's raw payload (its channel registered here first). Before: once a Bukkit plugin
     * registered it (the T1 plugins do), its codec is {@code ArclightRawPayload}'s and any other payload class fails to
     * encode, which drops the player's connection (seen 21-11 on the local copy); with no plugin channel, Arclight's
     * {@code DiscardedPayload} (Mojang name) that carries data. Checked on every message: a plugin may register it later.
     */
    @SuppressWarnings("unchecked")
    private CustomPayload carga(byte[] m) {
        try {
            if (crudo == null) {
                Class<?> c = Class.forName("io.izzel.arclight.common.mod.plugin.messaging.ArclightRawPayload");
                registro = (java.util.Map<Identifier, ?>) c.getField("REGISTRY").get(null);
                tipo = c.getMethod("getType", Identifier.class);
                crudo = c.getConstructor(CustomPayload.Id.class, byte[].class);
            }
            // cierre faseB4-2 #3 · ONE payload class for the channel, always: getType registers sc:x3 in Arclight's raw
            // registry (computeIfAbsent) the first time, so its codec is ArclightRawPayload's from then on whatever a
            // Bukkit plugin does later, and no message built before a registration can be encoded with another codec
            if (tipoX3 == null) tipoX3 = tipo.invoke(null, ID);
            return (CustomPayload) crudo.newInstance(tipoX3, m);
        } catch (ReflectiveOperationException | ClassCastException e) {
            throw new IllegalStateException("x3: no se puede construir el mensaje del canal (¿no es Arclight?)", e);
        }
    }

    private Constructor<?> crudo;
    private Method tipo;
    private java.util.Map<Identifier, ?> registro;
    private Object tipoX3;
}
