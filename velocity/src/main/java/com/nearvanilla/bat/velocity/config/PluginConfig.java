package com.nearvanilla.bat.velocity.config;

import org.checkerframework.checker.nullness.qual.NonNull;
import org.spongepowered.configurate.objectmapping.meta.Comment;

import java.util.Map;
import java.util.List;

/**
 * Contains the plugin's configuration.
 */
public class PluginConfig {

    @Comment("""
            Controls how many milliseconds should pass between tablist updates.
            """)
    public long updateFrequency = 1000;

    @Comment("""
            Stores tablist configuration.
            """)
    public @NonNull Map<String, TablistConfig> tablists = Map.of(
            "default", new TablistConfig()
    );

    @Comment("""
            Names of servers (as registered in Velocity, case-insensitive). Players connected to one of these
            servers are hidden from every tablist and excluded from every player count (<proxycount>,
            <servercount> and the server list ping). On any other server they are shown as normal.
            If empty, nobody is hidden.
            """)
    public @NonNull List<String> hiddenServers = List.of();

    @Comment("""
            The default tablist to show players.
            """)
    public @NonNull String defaultTablist = "default";

    @Comment("""
            The format of a player's name in the tablist. Supports MiniMessage and every bat placeholder.
            """)
    public @NonNull String playerNameFormat = "<groupcode><statuscode> <playername><servercode>";

    @Comment("""
            The plugin messaging channel to use for spectator mode updates.
            """)
    public @NonNull String spectatorChannel = "icecream:spectator";

    @Comment("""
            The plugin messaging channel to use for player status updates.
            """)
    public @NonNull String statusChannel = "icecream:status";

    @Comment("""
            If a player has a status defined in this map, then the template "<statuscode>" will return its
            value in this map. Statuses not in this map show nothing.
            """)
    public @NonNull Map<String, String> statusCodes = Map.of(
            "afk", " <gray>⬤</gray>",
            "do_not_disturb", " <red>⛔</red>",
            "streaming", " <green>⬤</green>"
    );

    @Comment("""
            If a player is in a LuckPerms group defined in this map, then the template "<groupcode>" will return it's
            value in this map. Otherwise, "<groupcode>" will return nothing ("").
            """)
    public @NonNull Map<String, String> groupCodes = Map.of(
            "admin", "<red><bold>A</bold></red> "
    );

    @Comment("""
            LuckPerms groups in the order they are shown in the tablist, first group at the top. A player in several
            groups is placed by the highest one. Players in none of these groups come last. Within a group, players
            are sorted by name. Needs Minecraft 1.21.2 or newer; older clients sort by name only.
            """)
    public @NonNull List<String> groupSortPriorities = List.of(
            "admin", "technically-vanilla", "moderator", "staff", "veteran", "donator"
    );

    @Comment("""
            If a player is present on a server defined in this map, then the template "<servercode>" will return it's
            value in this map. Otherwise, "<servercode>" will return nothing ("").
            """)
    public @NonNull Map<String, String> serverCodes = Map.of(
            "survival", " <dark_gray>[<gray>S</gray>]</dark_gray>"
    );

}
