package com.zenith.discord;

import com.zenith.Proxy;
import com.zenith.feature.queue.Queue;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import org.jspecify.annotations.Nullable;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static com.zenith.Globals.*;

/** One editable message per group of local proxies. Never create a message or fall back to another channel. */
final class SharedStatusMessage implements AutoCloseable {
    private final JDA client;
    private final long guildId;
    private final String channelId;
    private final String messageId;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());
    private boolean warned;

    SharedStatusMessage(Guild guild, String channelId, String messageId) {
        this.client = guild.getJDA();
        this.guildId = guild.getIdLong();
        this.channelId = channelId;
        this.messageId = messageId;
        worker.scheduleWithFixedDelay(() -> refresh(false), 3, 30, TimeUnit.SECONDS);
    }

    enum Phase {
        ONLINE(0x2ECC89), QUEUED(0xF2B544), OFFLINE(0x89939F);

        final int color;
        Phase(int color) { this.color = color; }
    }

    record Status(Phase phase, String label, long seconds) {}

    private static Status status() {
        var proxy = Proxy.getInstance();
        if (!proxy.isConnected())
            return new Status(Phase.OFFLINE, "offline", Instant.now().getEpochSecond() - proxy.getDisconnectTime().getEpochSecond());
        if (!proxy.isInQueue())
            return new Status(Phase.ONLINE, "online", proxy.getOnlineTimeSecondsWithQueueSkip());
        int position = proxy.getQueuePosition();
        var queue = Queue.getQueueStatus();
        int total = proxy.isPrio() ? queue.prio() : queue.regular();
        var label = position <= 0 ? "queued" : position + " / " + (total > 0 ? total : "?");
        // The proxy's connection clock tracks elapsed queue time until QueueComplete resets it.
        return new Status(Phase.QUEUED, label, proxy.getOnlineTimeSeconds());
    }

    static List<MessageEmbed> panels(Map<Phase, String> groups) {
        var panels = new ArrayList<MessageEmbed>();
        for (var phase : Phase.values()) {
            if (!groups.containsKey(phase)) continue;
            var panel = new EmbedBuilder().setColor(phase.color).setDescription(groups.get(phase));
            if (panels.isEmpty()) panel.setTitle("ZenithProxy");
            if (panels.size() + 1 == groups.size()) panel.setFooter("Elapsed time").setTimestamp(Instant.now());
            panels.add(panel.build());
        }
        return panels;
    }

    private void refresh(boolean stopping) {
        try {
            var account = CONFIG.authentication.username;
            if (client.getStatus() != JDA.Status.CONNECTED || account.isBlank()) return;
            var channel = client.getTextChannelById(channelId);
            if (channel == null || channel.getGuild().getIdLong() != guildId)
                throw new IllegalStateException("Status channel unavailable in the configured server");
            var directory = Path.of(System.getProperty("user.home"), ".zenithproxy", "status");
            var file = directory.resolve(Long.toUnsignedString(Long.parseUnsignedLong(messageId)) + ".json");
            publish(file, account, stopping ? null : status(), System.currentTimeMillis(),
                groups -> channel.editMessageEmbedsById(messageId, panels(groups)).setReplace(true).setAllowedMentions(List.of())
                    .timeout(4, TimeUnit.SECONDS).submit().get(5, TimeUnit.SECONDS));
            warned = false;
        } catch (Exception e) {
            if (!warned) DISCORD_LOG.warn("Could not update status message: {}", e.getMessage());
            warned = true;
        }
    }

    private record Row(long updated, Status status) {}
    private static final class State {
        final TreeMap<String, Row> rows = new TreeMap<>();
        Map<Phase, String> published = Map.of();
    }

    @FunctionalInterface
    interface Edit {
        void send(Map<Phase, String> groups) throws Exception;
    }

    static void publish(Path file, String name, @Nullable Status status, long now, Edit edit) throws Exception {
        Files.createDirectories(file.getParent());
        // Serialize the edit as well as the merge, on a dedicated worker, never a game event thread.
        try (var channel = FileChannel.open(file.resolveSibling(file.getFileName() + ".lock"),
                 StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            var state = Files.exists(file) ? GSON.fromJson(Files.readString(file), State.class) : new State();
            state.rows.values().removeIf(row -> now - row.updated > 120_000);
            if (status == null) state.rows.remove(name);
            else state.rows.put(name, new Row(now, status));
            var content = new EnumMap<Phase, String>(Phase.class);
            state.rows.forEach((account, row) -> {
                var current = row.status;
                long elapsed = Math.max(0, current.seconds + (now - row.updated) / 1000);
                String line = "**" + DiscordBot.escape(account) + "**: " + current.label + " - `"
                    + Queue.getEtaStringFromSeconds(elapsed) + "`";
                content.merge(current.phase, line, (previous, next) -> previous + "\n" + next);
            });
            if (content.isEmpty()) content.put(Phase.OFFLINE, "No active proxies.");
            if (!content.equals(state.published)) {
                edit.send(content);
                state.published = content;
            }
            var temp = Files.createTempFile(file.getParent(), "status-", ".tmp");
            try {
                Files.writeString(temp, GSON.toJson(state));
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    @Override public void close() {
        try {
            worker.submit(() -> refresh(true)).get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // A peer will expire this row if Discord is unavailable during shutdown.
        } finally {
            worker.shutdownNow();
        }
    }
}
