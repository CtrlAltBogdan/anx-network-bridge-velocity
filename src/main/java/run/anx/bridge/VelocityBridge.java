package run.anx.bridge;

import com.google.inject.Inject;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyPingEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Dependency;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.util.GameProfile;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    /** What the last measurement has seen behind this proxy. */
    private volatile Map<String, Boolean> backends = Map.of();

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
                Commands.run(agent, invocation.arguments(), !(invocation.source() instanceof Player), message -> invocation.source().sendMessage(Component.text(message)));
            }
            @Override public boolean hasPermission(Invocation invocation) { return invocation.source().hasPermission("anx.admin"); }
            @Override public List<String> suggest(Invocation invocation) { return Commands.complete(invocation.arguments()); }
        });
        proxy.getCommandManager().register(proxy.getCommandManager().metaBuilder("anxlink").plugin(this).build(), new SimpleCommand() {
            @Override public void execute(Invocation invocation) {
                if (invocation.source() instanceof Player p) Commands.link(agent, p.getUniqueId(), p.getUsername(), invocation.arguments(), message -> p.sendMessage(Component.text(message)));
                else invocation.source().sendMessage(Component.text(Commands.playersOnly(agent)));
            }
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

    /** The first server of a player is a join, every next one a move inside the network. */
    @Subscribe
    public void onServer(ServerPostConnectEvent event) {
        if (agent == null) return;
        Player p = event.getPlayer();
        if (event.getPreviousServer() == null) agent.joined(person(p)); else p.getCurrentServer().ifPresent(s -> agent.moved(p.getUniqueId(), s.getServerInfo().getName()));
    }

    @Subscribe
    public void onLeave(DisconnectEvent event) { if (agent != null) agent.left(event.getPlayer().getUniqueId(), false); }

    private static Person person(Player p) {
        Skin skin = null;
        for (GameProfile.Property x : p.getGameProfileProperties()) if (x.getName().equals("textures")) skin = Platform.skinOf(x.getValue());
        return new Person(p.getUniqueId(), p.getUsername(), p.getCurrentServer().map(s -> s.getServerInfo().getName()).orElse(null), 0, false, -1, skin == null ? null : skin.url(), skin != null && skin.slim());
    }

    @Override public Set<String> abilities() { return Set.of("players", "switches", "skins", "link"); }

    @Override
    public CompletableFuture<Collection<Person>> people() {
        List<Person> all = new ArrayList<>();
        for (Player p : proxy.getAllPlayers()) all.add(person(p));
        return CompletableFuture.completedFuture(all);
    }

    @Override
    public CompletableFuture<Game> game(boolean detailed) {
        long ping = 0; int n = 0, known = 0;
        for (Player p : proxy.getAllPlayers()) { n++; if (p.getPing() >= 0) { known++; ping += p.getPing(); } }
        Map<String, Boolean> b = backends;
        return CompletableFuture.completedFuture(new Game(n, proxy.getConfiguration().getShowMaxPlayers(), null, null, null, null, known == 0 ? null : (int) (ping / known), null, null, b.isEmpty() ? null : b.size(), b.isEmpty() ? null : (int) b.values().stream().filter(x -> x).count(), List.of()));
    }

    @Override
    public List<Extension> extensions() {
        List<Extension> all = new ArrayList<>();
        for (PluginContainer p : proxy.getPluginManager().getPlugins()) if (!p.getDescription().getId().equals("velocity")) all.add(new Extension(false, p.getDescription().getName().orElse(p.getDescription().getId()), p.getDescription().getVersion().orElse(null), true));
        return all;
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
        return CompletableFuture.allOf(pings.toArray(CompletableFuture[]::new)).handle((ignored, error) -> {
            backends = Map.copyOf(backendUp);
            return new Stats(proxy.getPlayerCount(), proxy.getConfiguration().getShowMaxPlayers(), ids, players, backends, List.of(software() + " " + softwareVersion()));
        });
    }
}
