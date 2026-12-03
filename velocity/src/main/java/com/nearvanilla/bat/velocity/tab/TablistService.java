package com.nearvanilla.bat.velocity.tab;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.nearvanilla.bat.velocity.BatVelocityPlugin;
import com.nearvanilla.bat.velocity.config.ConfigLoader;
import com.nearvanilla.bat.velocity.config.PluginConfig;
import com.nearvanilla.bat.velocity.config.TablistConfig;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.player.TabList;
import com.velocitypowered.api.proxy.player.TabListEntry;
import com.velocitypowered.api.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.checkerframework.checker.nullness.qual.MonotonicNonNull;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.checker.nullness.qual.Nullable;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Enables tablist functionality.
 */
@Singleton
public class TablistService {

    // DateTimeFormatter is thread-safe; names are also built on Netty threads by TablistGuard.
    private static final @NonNull DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("hh:mm a");
    private static final @NonNull DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd");
    private static final @NonNull DateTimeFormatter DATETIME_FORMAT = DateTimeFormatter.ofPattern("yyyy/MM/dd hh:mm a");

    private final @NonNull BatVelocityPlugin plugin;
    private final @NonNull MiniMessage miniMessage;
    private final @NonNull ConfigLoader configLoader;
    private final @NonNull ProxyServer server;
    private final @NonNull Logger logger;
    private final @NonNull ServerDataProvider serverDataProvider;

    private final @NonNull Map<String, Tablist> tablistMap;
    private @MonotonicNonNull Tablist defaultTablist;

    private @MonotonicNonNull ScheduledTask tablistUpdateTask;
    // Volatile: replaced by /bat reload and read from Netty threads by TablistGuard.
    private volatile @MonotonicNonNull PluginConfig config;

    /** Cache of last sent header/footer per player to avoid sending redundant updates. */
    private final @NonNull Map<UUID, HeaderFooterCache> headerFooterCache;

    /** Set of vanished player UUIDs. */
    private final @NonNull Set<UUID> vanishedPlayers;

    /** Each player's status, with the server that sent it. */
    private final @NonNull Map<UUID, PlayerStatus> playerStatuses;

    /** Display name and list order of online players, rebuilt on every tablist update. Read from Netty threads. */
    private volatile @NonNull Map<UUID, TabInfo> tabInfo = Map.of();

    /** Lowercased names of servers whose players are hidden. Replaced wholesale on {@link #enable()}. */
    private volatile @NonNull Set<String> hiddenServerNames = Set.of();

    /**
     * Constructs {@code TablistService}
     *
     * @param plugin             the plugin
     * @param configLoader       the config loader
     * @param serverDataProvider the server data provider
     * @param server             the server list
     * @param logger             the logger
     */
    @Inject
    public TablistService(final @NonNull BatVelocityPlugin plugin,
                          final @NonNull ConfigLoader configLoader,
                          final @NonNull ServerDataProvider serverDataProvider,
                          final @NonNull ProxyServer server,
                          final @NonNull Logger logger) {
        this.plugin = plugin;
        this.configLoader = configLoader;
        this.serverDataProvider = serverDataProvider;
        this.logger = logger;
        this.server = server;
        this.miniMessage = MiniMessage.miniMessage();
        this.tablistMap = new ConcurrentHashMap<>();
        this.headerFooterCache = new ConcurrentHashMap<>();
        this.vanishedPlayers = ConcurrentHashMap.newKeySet();
        this.playerStatuses = new ConcurrentHashMap<>();
    }

    /**
     * Enables the tablist service.
     */
    public void enable() {
        if (this.defaultTablist != null) {
            for (final Player player : this.server.getAllPlayers()) {
                this.defaultTablist.removePlayer(player);
            }
        }

        this.tablistMap.clear();

        this.config = configLoader.batConfig();
        this.hiddenServerNames = lowercased(this.config.hiddenServers);
        for (final var entry : this.config.tablists.entrySet()) {
            final String id = entry.getKey();
            final TablistConfig tablistConfig = entry.getValue();
            final Tablist tablist = new Tablist(
                    this.logger, this, this.serverDataProvider,
                    tablistConfig.headerFormatStrings,
                    tablistConfig.footerFormatStrings
            );
            this.tablistMap.put(id, tablist);
        }

        this.defaultTablist = this.tablistMap.get(this.config.defaultTablist);

        if (this.tablistUpdateTask != null) {
            this.tablistUpdateTask.cancel();
        }

        this.tablistUpdateTask = server.getScheduler()
                .buildTask(this.plugin, this::updateTablists)
                .repeat(this.config.updateFrequency, TimeUnit.MILLISECONDS)
                .schedule();

        if (this.defaultTablist != null) {
            for (final Player player : this.server.getAllPlayers()) {
                this.defaultTablist.addPlayer(player);
            }
        }
    }
    /**
     * Sets the vanished state of a player.
     *
     * @param playerUuid the player's UUID
     * @param vanished   true if the player is vanished
     */
    public void setPlayerVanishedState(final @NonNull UUID playerUuid, final boolean vanished) {
        if (vanished) {
            this.vanishedPlayers.add(playerUuid);
        } else {
            this.vanishedPlayers.remove(playerUuid);
        }
        this.syncListedStateForPlayer(playerUuid);
    }

    /**
     * Sets a player's status. It is only shown while the player is on the server that sent it.
     * The tablist picks up the change on its next update.
     *
     * @param playerUuid the player's UUID
     * @param server     the name of the backend server that sent it
     * @param status     the player's status, or an empty string to clear it
     */
    public void setPlayerStatus(final @NonNull UUID playerUuid, final @NonNull String server,
                                final @NonNull String status) {
        if (status.isEmpty()) {
            // Only the server that set it may clear it.
            this.playerStatuses.computeIfPresent(playerUuid,
                    (uuid, current) -> current.server().equals(server) ? null : current);
        } else {
            this.playerStatuses.put(playerUuid, new PlayerStatus(server, status));
        }
    }

    /**
     * Immediately syncs the {@code listed} flag for the given player in every connected player's
     * tab list. Updates entries in-place to preserve the backend-managed gamemode value.
     *
     * @param playerUuid the UUID of the player whose listed state changed
     */
    private void syncListedStateForPlayer(final @NonNull UUID playerUuid) {
        if (this.defaultTablist == null) return;

        final boolean listed = !this.isVanished(playerUuid);

        for (final Player viewer : this.server.getAllPlayers()) {
            final TabList tabList = viewer.getTabList();
            tabList.getEntries().stream()
                    .filter(entry -> entry.getProfile().getId().equals(playerUuid))
                    .findFirst()
                    .ifPresent(entry -> {
                        if (entry.isListed() != listed) {
                            entry.setListed(listed);
                        }
                    });
        }
    }

    /**
     * Checks if a player is currently vanished.
     *
     * @param uuid the player's UUID
     * @return true if the player is vanished
     */
    public boolean isVanished(final @NonNull UUID uuid) {
        return this.vanishedPlayers.contains(uuid);
    }

    /**
     * Checks if a player must be hidden from every tablist and from player counts, either because
     * they are vanished or because they are currently connected to a server in {@code hiddenServers}
     * (case-insensitive).
     *
     * @param uuid the player's UUID
     * @return true if the player is hidden
     */
    public boolean isHidden(final @NonNull UUID uuid) {
        if (this.isVanished(uuid)) {
            return true;
        }

        return this.server.getPlayer(uuid)
                .flatMap(Player::getCurrentServer)
                .map(connection -> this.hiddenServerNames
                        .contains(connection.getServerInfo().getName().toLowerCase(Locale.ROOT)))
                .orElse(false);
    }

    private static @NonNull Set<String> lowercased(final @NonNull List<String> values) {
        return values.stream()
                .map(value -> value.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Returns the number of visible players on the proxy.
     *
     * @return the number of visible players
     */
    public int getVisiblePlayerCount() {
        return (int) this.server.getAllPlayers().stream()
                .filter(player -> !this.isHidden(player.getUniqueId()))
                .count();
    }

    /**
     * Returns the number of visible players on a specific server.
     *
     * @param serverName the server name
     * @return the number of visible players
     */
    public int getVisiblePlayerCount(final @NonNull String serverName) {
        return (int) this.server.getAllPlayers().stream()
                .filter(player -> player.getCurrentServer()
                        .map(connection -> connection.getServerInfo().getName().equals(serverName))
                        .orElse(false))
                .filter(player -> !this.isHidden(player.getUniqueId()))
                .count();
    }

    /**
     * Removes the player from the tablist.
     *
     * @param player the player
     */
    public void handlePlayerLeave(final @NonNull Player player) {
        this.defaultTablist.removePlayer(player);
        this.headerFooterCache.remove(player.getUniqueId());
        this.playerStatuses.remove(player.getUniqueId());
    }


    /**
     * Updates a player's tablist info with their new server connection.
     *
     * @param player the player
     */
    public void handleServerConnection(final @NonNull Player player) {
        // A status belongs to the server that sent it; the new server sends its own.
        final PlayerStatus status = this.playerStatuses.get(player.getUniqueId());
        if (status != null && !status.server().equals(this.currentServerName(player))) {
            this.playerStatuses.remove(player.getUniqueId(), status);
        }
        this.defaultTablist.removePlayer(player);
        this.defaultTablist.addPlayer(player);
    }


    /**
     * Returns a player's display name as a component.
     *
     * @param uuid the uuid of the player
     * @return the display name
     */
    protected @NonNull Component displayName(final @NonNull UUID uuid) {
        final Optional<Player> opt = this.server.getPlayer(uuid);

        if (opt.isEmpty()) {
            return Component.empty();
        }

        final Player player = opt.get();
        final TagResolver tagResolver = this.tagResolver(player);

        return this.miniMessage.deserialize(this.config.playerNameFormat, tagResolver);
    }

    /**
     * Returns a player's display name as of the last tablist update. Hidden players have one too;
     * their entry is unlisted, so it is never shown.
     *
     * @param uuid the uuid of the player
     * @return the display name, or {@code null} if the player is unknown
     */
    public @Nullable Component cachedDisplayName(final @NonNull UUID uuid) {
        final TabInfo info = this.tabInfo.get(uuid);
        return info == null ? null : info.displayName();
    }

    /**
     * Returns a player's list order as of the last tablist update.
     *
     * @param uuid the uuid of the player
     * @return the list order, or 0 if the player is unknown
     */
    public int cachedListOrder(final @NonNull UUID uuid) {
        final TabInfo info = this.tabInfo.get(uuid);
        return info == null ? 0 : info.listOrder();
    }

    /**
     * Returns a player's list order, working it out if they joined since the last tablist update.
     * Used to protect the order in packets from backend servers.
     *
     * @param uuid the uuid of the player
     * @return the list order
     */
    public int currentListOrder(final @NonNull UUID uuid) {
        final TabInfo info = this.tabInfo.get(uuid);
        return info == null ? this.listOrders().getOrDefault(uuid, 0) : info.listOrder();
    }

    /**
     * Returns the display name bat shows for a player, building it if they joined since the last
     * tablist update. Used to protect names in packets from backend servers. Hidden players get
     * their name too: a backend can show a player before bat hears they are no longer hidden.
     *
     * @param uuid the uuid of the player
     * @return the display name, or {@code null} if the player is not on the proxy
     */
    public @Nullable Component currentDisplayName(final @NonNull UUID uuid) {
        final Component cached = this.cachedDisplayName(uuid);
        if (cached != null) {
            return cached;
        }
        if (this.server.getPlayer(uuid).isEmpty()) {
            return null;
        }
        return this.displayName(uuid);
    }

    /**
     * Returns the index of a player's highest group in {@code groupSortPriorities}, or its size if
     * the player is in none of them. Lower is shown first.
     *
     * @param uuid the uuid of the player
     * @return the group rank
     */
    private int groupRank(final @NonNull UUID uuid) {
        final List<String> priorities = this.config.groupSortPriorities;
        int best = priorities.size();
        for (final String group : this.serverDataProvider.groupProvider().groups(uuid)) {
            final int index = priorities.indexOf(group);
            if (index >= 0 && index < best) {
                best = index;
            }
        }
        return best;
    }

    /**
     * Returns the list order of every online player, by group, then by name. Each value is unique,
     * so the client shows exactly this order.
     *
     * @return each online player's list order
     */
    private @NonNull Map<UUID, Integer> listOrders() {
        final List<Player> online = List.copyOf(this.server.getAllPlayers());
        // Look each player's group up once, not on every comparison.
        final Map<UUID, Integer> ranks = new HashMap<>();
        for (final Player player : online) {
            ranks.put(player.getUniqueId(), this.groupRank(player.getUniqueId()));
        }
        final List<Player> players = online.stream()
                .sorted(Comparator.<Player>comparingInt(player -> ranks.get(player.getUniqueId()))
                        .thenComparing(Player::getUsername, String.CASE_INSENSITIVE_ORDER)
                        .thenComparing(Player::getUniqueId))
                .toList();
        final Map<UUID, Integer> orders = new HashMap<>();
        for (int i = 0; i < players.size(); i++) {
            orders.put(players.get(i).getUniqueId(), players.size() - i);
        }
        return orders;
    }

    /** Rebuilds the display names and list orders of all online players. */
    private void refreshTabInfo() {
        final Map<UUID, TabInfo> info = new HashMap<>();
        for (final Map.Entry<UUID, Integer> order : this.listOrders().entrySet()) {
            info.put(order.getKey(), new TabInfo(this.displayName(order.getKey()), order.getValue()));
        }
        this.tabInfo = Map.copyOf(info);
    }

    /**
     * Updates a player's tablist's header and footer.
     * Only sends the update if the content has changed from what was previously sent.
     *
     * @param player the player
     */
    public void updateText(final @NonNull Player player) {
        final Tablist tablist = this.defaultTablist;

        if (tablist == null) {
            this.logger.warning("Tried to show " + player.getUsername() + " a null tablist: '" + this.config.defaultTablist + "'");
            return;
        }

        final TagResolver tagResolver = this.tagResolver(player);

        final List<String> footerFormatStrings = tablist.footerFormatStrings();
        final TextComponent.Builder footer = Component.text();

        final Iterator<String> footerIt = footerFormatStrings.iterator();

        while (footerIt.hasNext()) {
            footer.append(this.miniMessage.deserialize(footerIt.next(), tagResolver));

            if (footerIt.hasNext()) {
                footer.append(Component.newline());
            }
        }

        final List<String> headerFormatStrings = tablist.headerFormatStrings();
        final TextComponent.Builder header = Component.text();

        final Iterator<String> headerIt = headerFormatStrings.iterator();

        while (headerIt.hasNext()) {
            header.append(this.miniMessage.deserialize(headerIt.next(), tagResolver));

            if (headerIt.hasNext()) {
                header.append(Component.newline());
            }
        }

        final Component headerComponent = header.build();
        final Component footerComponent = footer.build();

        // Only send update if header or footer has changed
        final UUID playerUuid = player.getUniqueId();
        final HeaderFooterCache cached = this.headerFooterCache.get(playerUuid);

        if (cached == null
                || !Objects.equals(cached.header, headerComponent)
                || !Objects.equals(cached.footer, footerComponent)) {
            this.headerFooterCache.put(playerUuid, new HeaderFooterCache(headerComponent, footerComponent));
            player.sendPlayerListHeaderAndFooter(headerComponent, footerComponent);
        }
    }

    /**
     * Generates placeholder tagResolver for the provided player.
     *
     * @param player the player
     * @return the template list
     */
    private @NonNull TagResolver tagResolver(final @NonNull Player player) {
        final Optional<ServerConnection> connectionOpt = player.getCurrentServer();

        int maxPlayers = 0;
        int visibleServerPlayers = 0;
        @NonNull Component motd = Component.empty();
        @NonNull String serverName = "";

        if (connectionOpt.isPresent()) {
            final ServerConnection connection = connectionOpt.get();
            final String name = connection.getServerInfo().getName();

            maxPlayers = this.serverDataProvider.getMaxPlayers(name);
            motd = this.serverDataProvider.getMotd(name);
            serverName = name;
            visibleServerPlayers = this.getVisiblePlayerCount(name);
        }

        final LocalDateTime now = LocalDateTime.now();

        final String groupCodeFormat = this.groupCode(player);
        final String serverCodeFormat = this.serverCode(player);
        final String statusCodeFormat = this.statusCode(player);
        final int visibleProxyPlayers = this.getVisiblePlayerCount();

        return TagResolver.resolver(List.of(
                Placeholder.parsed("groupcode", groupCodeFormat),
                Placeholder.parsed("servercode", serverCodeFormat),
                Placeholder.parsed("statuscode", statusCodeFormat),
                Placeholder.unparsed("proxycount", Integer.toString(visibleProxyPlayers)),
                Placeholder.unparsed("proxymax", Integer.toString(server.getConfiguration().getShowMaxPlayers())),
                Placeholder.component("proxymotd", server.getConfiguration().getMotd()),
                Placeholder.unparsed("servercount", Integer.toString(visibleServerPlayers)),
                Placeholder.unparsed("servermax", Integer.toString(maxPlayers)),
                Placeholder.component("servermotd", motd),
                Placeholder.unparsed("playerping", Long.toString(player.getPing())),
                Placeholder.unparsed("playeruuid", player.getUniqueId().toString()),
                Placeholder.unparsed("playername", player.getUsername()),
                Placeholder.unparsed("playerip", player.getRemoteAddress().getAddress().getHostAddress()),
                Placeholder.unparsed("playerserver", serverName),
                Placeholder.unparsed("time", TIME_FORMAT.format(now)),
                Placeholder.unparsed("date", DATE_FORMAT.format(now)),
                Placeholder.unparsed("datetime", DATETIME_FORMAT.format(now))
        ));
    }

    /**
     * Returns the MiniMessage groupCode string for the player.
     *
     * @param player the player
     * @return the group code (will return "" if there is no groupCode for the player)
     */
    private @NonNull String groupCode(final @NonNull Player player) {
        final Map<String, String> groupCodes = this.config.groupCodes;

        String result = "";
        for (final String group : this.serverDataProvider.groupProvider().groups(player.getUniqueId())) {
            result = groupCodes.getOrDefault(group, "");
            if (!"".equals(result)) {
                return result;
            }
        }
        return result;
    }

    /**
     * Returns the MiniMessage serverCode string for the player.
     *
     * @param player the player
     * @return the server code (will return "" if there is no serverCode for the player)
     */
    private @NonNull String serverCode(final @NonNull Player player) {
        final Map<String, String> serverCodes = this.config.serverCodes;

        final Optional<ServerConnection> opt = player.getCurrentServer();
        if (opt.isEmpty()) {
            return "";
        }

        final ServerConnection serverConnection = opt.get();
        final String serverName = serverConnection.getServerInfo().getName();

        return serverCodes.getOrDefault(serverName, "");
    }

    /** Returns the name of the server the player is on, or "" while they are between servers. */
    private @NonNull String currentServerName(final @NonNull Player player) {
        return player.getCurrentServer().map(connection -> connection.getServerInfo().getName()).orElse("");
    }

    /**
     * Returns the MiniMessage statusCode string for the player.
     *
     * @param player the player
     * @return the status code of the player's status (will return "" if it has no statusCode)
     */
    private @NonNull String statusCode(final @NonNull Player player) {
        final PlayerStatus status = this.playerStatuses.get(player.getUniqueId());
        if (status == null || !status.server().equals(this.currentServerName(player))) {
            return "";
        }
        return this.config.statusCodes.getOrDefault(status.status(), "");
    }

    /**
     * Updates every player's tablist on the network.
     *
     * <p>Entries are never removed for vanished players. Instead, their {@code listed} flag is
     * toggled to {@code false}, which hides them from the displayed tab list while keeping the
     * entry alive. This preserves the gamemode value that the backend manages via
     * {@code UPDATE_GAME_MODE} packets, avoiding the stale-gamemode problem that occurs when an
     * entry is removed and then re-added (ADD_PLAYER) with gamemode 0, which can break spectator
     * no-clip and cause movement desync on the client.
     *
     * <p>Entries are only truly removed when a player disconnects from the proxy.
     */
    private void updateTablists() {
        this.refreshTabInfo();

        for (final Player player : this.server.getAllPlayers()) {
            this.updateText(player);

            final TabList tabList = player.getTabList();

            // All entries: visible players have listed=true, vanished players have listed=false.
            final List<TabListEntry> allEntries = this.defaultTablist.allEntries(tabList);
            final Map<UUID, TabListEntry> existingEntries = new HashMap<>();

            for (final TabListEntry entry : tabList.getEntries()) {
                existingEntries.put(entry.getProfile().getId(), entry);
            }

            // Build the set of all UUIDs that belong in the tab list (connected players).
            final Set<UUID> allUuids = new HashSet<>();
            for (final TabListEntry entry : allEntries) {
                allUuids.add(entry.getProfile().getId());
            }

            // Remove entries only for players who have truly left the proxy.
            for (final UUID uuid : existingEntries.keySet()) {
                if (!allUuids.contains(uuid)) {
                    tabList.removeEntry(uuid);
                }
            }

            // Update or add entries, toggling listed in-place to hide/show vanished players.
            for (final TabListEntry desiredEntry : allEntries) {
                final UUID uuid = desiredEntry.getProfile().getId();
                final TabListEntry existingEntry = existingEntries.get(uuid);

                if (existingEntry != null) {
                    // Update display name in-place to preserve gamemode.
                    final Component desiredDisplayName = desiredEntry.getDisplayNameComponent().orElse(null);
                    final Component existingDisplayName = existingEntry.getDisplayNameComponent().orElse(null);
                    if (!Objects.equals(desiredDisplayName, existingDisplayName)) {
                        existingEntry.setDisplayName(desiredDisplayName);
                    }

                    // Toggle listed without removing/re-adding, so gamemode is never overwritten.
                    if (existingEntry.isListed() != desiredEntry.isListed()) {
                        existingEntry.setListed(desiredEntry.isListed());
                    }

                    if (existingEntry.getListOrder() != desiredEntry.getListOrder()) {
                        existingEntry.setListOrder(desiredEntry.getListOrder());
                    }
                } else {
                    // Entry doesn't exist yet (player just connected). Add it.
                    tabList.addEntry(desiredEntry);
                }
            }
        }
    }

    public int ping(final @NonNull UUID uuid) {
        final Optional<Player> player = server.getPlayer(uuid);
        return player.map(Player::getPing).orElse(-1L).intValue();
    }

    /**
     * Cache record for storing the last sent header and footer for a player.
     *
     * @param header the last sent header component
     * @param footer the last sent footer component
     */
    private record HeaderFooterCache(@NonNull Component header, @NonNull Component footer) {
    }

    /**
     * A status a backend server sent for a player.
     *
     * @param server the name of the server that sent it
     * @param status the status
     */
    private record PlayerStatus(@NonNull String server, @NonNull String status) {
    }


    /**
     * What bat shows for a player in the tablist.
     *
     * @param displayName the display name
     * @param listOrder   the list order; higher is shown first
     */
    private record TabInfo(@NonNull Component displayName, int listOrder) {
    }

}
