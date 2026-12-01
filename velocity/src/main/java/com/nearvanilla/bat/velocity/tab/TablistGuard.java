package com.nearvanilla.bat.velocity.tab;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.kyori.adventure.text.Component;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;
import org.slf4j.Logger;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;

/**
 * Stops backend servers from resetting bat's tab list names and order.
 *
 * <p>Paper sends player info packets with no display name and order 0 (on join, hide/show, ...), which
 * briefly shows plain, unsorted names. Velocity has no API to change these packets, so this adds a Netty
 * handler to each connection that writes bat's name and order into them before they are sent.
 *
 * <p>Names and order come from {@link TablistService}. Players not on the proxy are left
 * alone, and if anything fails the packet is sent unchanged.
 *
 * <p>Runs on Netty threads: what it calls must be fast and thread-safe.
 */
public final class TablistGuard {

    private static final String HANDLER_NAME = "bat-tablist-guard";
    /** Velocity's packet encoder. Outgoing packets go through the pipeline backwards, so "after" runs first. */
    private static final String ENCODER_NAME = "minecraft-encoder";

    private final @NonNull Logger logger;
    private final @NonNull TablistService tablistService;

    private final @NonNull Method getConnection;
    private final @NonNull Method getChannel;
    private final @NonNull Class<?> upsertPacketClass;
    private final @NonNull Method containsAction;
    private final @NonNull Object updateDisplayNameAction;
    private final @NonNull Object updateListOrderAction;
    private final @NonNull Method getEntries;
    private final @NonNull Method getProfileId;
    private final @NonNull Method setDisplayName;
    private final @NonNull Method setListOrder;
    private final @NonNull Constructor<?> componentHolder;

    private TablistGuard(final @NonNull Logger logger,
                         final @NonNull TablistService tablistService,
                         final @NonNull ClassLoader loader) throws ReflectiveOperationException {
        this.logger = logger;
        this.tablistService = tablistService;

        final String packets = "com.velocitypowered.proxy.protocol.packet.";
        final Class<?> connectedPlayer = Class.forName("com.velocitypowered.proxy.connection.client.ConnectedPlayer", false, loader);
        final Class<?> connection = Class.forName("com.velocitypowered.proxy.connection.MinecraftConnection", false, loader);
        final Class<?> action = Class.forName(packets + "UpsertPlayerInfoPacket$Action", false, loader);
        final Class<?> entry = Class.forName(packets + "UpsertPlayerInfoPacket$Entry", false, loader);
        final Class<?> holder = Class.forName(packets + "chat.ComponentHolder", false, loader);

        this.getConnection = connectedPlayer.getMethod("getConnection");
        this.getChannel = connection.getMethod("getChannel");
        this.upsertPacketClass = Class.forName(packets + "UpsertPlayerInfoPacket", false, loader);
        this.containsAction = this.upsertPacketClass.getMethod("containsAction", action);
        this.updateDisplayNameAction = action.getField("UPDATE_DISPLAY_NAME").get(null);
        this.updateListOrderAction = action.getField("UPDATE_LIST_ORDER").get(null);
        this.getEntries = this.upsertPacketClass.getMethod("getEntries");
        this.getProfileId = entry.getMethod("getProfileId");
        this.setDisplayName = entry.getMethod("setDisplayName", holder);
        this.setListOrder = entry.getMethod("setListOrder", int.class);
        this.componentHolder = holder.getConstructor(ProtocolVersion.class, Component.class);
    }

    /**
     * Creates the guard, or returns {@code null} if this Velocity version is not supported.
     *
     * <p>The packet classes are Velocity internals, found through reflection, so an update can change them.
     * Then bat logs a warning and runs without the guard; names may briefly reset again.
     *
     * @param server         the proxy
     * @param tablistService where the names and order come from
     * @param logger         the logger
     * @return the guard, or {@code null}
     */
    public static @Nullable TablistGuard create(final @NonNull ProxyServer server,
                                                final @NonNull TablistService tablistService,
                                                final @NonNull Logger logger) {
        try {
            return new TablistGuard(logger, tablistService, server.getClass().getClassLoader());
        } catch (final ReflectiveOperationException | RuntimeException e) {
            logger.warn("Can't protect the tab list on this Velocity version; backend servers may briefly reset names and order.", e);
            return null;
        }
    }

    /**
     * Adds the guard to a player's connection.
     *
     * @param player the player
     */
    public void inject(final @NonNull Player player) {
        try {
            final Channel channel = (Channel) this.getChannel.invoke(this.getConnection.invoke(player));
            if (channel.pipeline().get(HANDLER_NAME) == null) {
                channel.pipeline().addAfter(ENCODER_NAME, HANDLER_NAME, new Handler(player.getProtocolVersion()));
            }
        } catch (final ReflectiveOperationException | RuntimeException e) {
            this.logger.warn("Failed to protect the tab list for {}", player.getUsername(), e);
        }
    }

    private final class Handler extends ChannelOutboundHandlerAdapter {

        /** Display names are encoded per Minecraft version. */
        private final @NonNull ProtocolVersion version;

        private Handler(final @NonNull ProtocolVersion version) {
            this.version = version;
        }

        @Override
        public void write(final ChannelHandlerContext ctx, final Object msg, final ChannelPromise promise) throws Exception {
            if (upsertPacketClass.isInstance(msg)) {
                try {
                    this.apply(msg);
                } catch (final ReflectiveOperationException | RuntimeException e) {
                    logger.warn("Failed to protect the tab list in a packet", e);
                }
            }
            super.write(ctx, msg, promise);
        }

        private void apply(final @NonNull Object packet) throws ReflectiveOperationException {
            final boolean names = (boolean) containsAction.invoke(packet, updateDisplayNameAction);
            final boolean order = (boolean) containsAction.invoke(packet, updateListOrderAction);
            if (!names && !order) {
                return;
            }
            for (final Object entry : (List<?>) getEntries.invoke(packet)) {
                final UUID uuid = (UUID) getProfileId.invoke(entry);
                // Null for anyone not on the proxy, such as NPCs a backend adds: leave those alone.
                final Component name = tablistService.currentDisplayName(uuid);
                if (name == null) {
                    continue;
                }
                if (names) {
                    setDisplayName.invoke(entry, componentHolder.newInstance(this.version, name));
                }
                if (order) {
                    setListOrder.invoke(entry, tablistService.currentListOrder(uuid));
                }
            }
        }
    }
}
