package run.anx.bridge;

import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyPingEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Plugin(id = "anx-network-bridge", name = "ANX Network Bridge", version = Agent.VERSION, url = "https://anx.run/plugins/anx-network-bridge",
        description = "Player counts, ownership checks and vote rewards for anx.run", authors = {"anx.run"},
        dependencies = {@Dependency(id = "floodgate", optional = true), @Dependency(id = "geyser", optional = true)})
public final class VelocityBridge implements Platform {
    private final ProxyServer proxy;
    private final Logger log;
    private final Path dir;
    private Agent agent;

    @Inject
    public VelocityBridge(ProxyServer proxy, Logger log, @DataDirectory Path dir) {
        this.proxy = proxy;
        this.log = log;
        this.dir = dir;
    }

    @Subscribe
    public void onInit(ProxyInitializeEvent event) {
        agent = new Agent(this);
        agent.start();
        proxy.getCommandManager().register(proxy.getCommandManager().metaBuilder("anx").plugin(this).build(), new SimpleCommand() {
            @Override public void execute(Invocation invocation) {
                Commands.run(agent, invocation.arguments(), message -> invocation.source().sendMessage(Component.text(message)));
            }
            @Override public boolean hasPermission(Invocation invocation) { return invocation.source().hasPermission("anx.admin"); }
            @Override public List<String> suggest(Invocation invocation) { return Commands.complete(invocation.arguments()); }
        });
    }

    @Subscribe
    public void onShutdown(ProxyShutdownEvent event) { if (agent != null) agent.stop(); }

    /** Appends pending anx.run proof codes to the proxy ping response, after other plugins, without changing backend MOTDs. */
    @Subscribe(priority = Short.MIN_VALUE)
    public void onPing(ProxyPingEvent event) {
        if (agent == null) return;
        String suffix = agent.motdSuffix();
        if (suffix.isEmpty()) return;
        Component own = event.getPing().getDescriptionComponent();
        event.setPing(event.getPing().asBuilder().description((own == null ? Component.empty() : own).append(Component.text(suffix))).build());
    }

    @Override public String id() { return "velocity"; }
    @Override public String software() { return proxy.getVersion().getName(); }
    @Override public String softwareVersion() { return proxy.getVersion().getVersion(); }
    @Override public Path dataDir() { return dir; }
    @Override public void info(String message) { log.info(message); }
    @Override public void warn(String message) { log.warn(message); }
    @Override public void dispatchConsole(String command) { proxy.getCommandManager().executeAsync(proxy.getConsoleCommandSource(), command); }

    @Override
    public CompletableFuture<Stats> stats() {
        List<UUID> ids = new ArrayList<>();
        for (Player player : proxy.getAllPlayers()) ids.add(player.getUniqueId());
        Map<String, Integer> players = new LinkedHashMap<>();
        Map<String, Boolean> backendUp = new ConcurrentHashMap<>();
        List<CompletableFuture<?>> pings = new ArrayList<>();
        for (RegisteredServer server : proxy.getAllServers()) {
            String name = server.getServerInfo().getName();
            players.put(name, server.getPlayersConnected().size());
            pings.add(server.ping().orTimeout(3, TimeUnit.SECONDS).handle((ping, error) -> backendUp.put(name, error == null)));
        }
        return CompletableFuture.allOf(pings.toArray(CompletableFuture[]::new)).handle((ignored, error) ->
                new Stats(proxy.getPlayerCount(), proxy.getConfiguration().getShowMaxPlayers(), ids, players,
                        Map.copyOf(backendUp), List.of(software() + " " + softwareVersion())));
    }
}
