package com.zenith.discord;

import com.zenith.discord.SharedStatusMessage.Phase;
import com.zenith.discord.SharedStatusMessage.Status;
import com.zenith.util.config.Config;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.ApplicationInfo;
import net.dv8tion.jda.api.managers.ApplicationManager;
import net.dv8tion.jda.api.requests.RestAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.zenith.Globals.*;
import static org.junit.jupiter.api.Assertions.*;

class DiscordDescriptionTest {
    private final DiscordBot bot = new DiscordBot();
    private final boolean previousManageDescription = CONFIG.discord.manageDescription;
    private final boolean previousManagePresence = CONFIG.discord.managePresence;
    private final boolean previousManageNickname = CONFIG.discord.manageNickname;
    private final String previousUsername = CONFIG.authentication.username;

    @BeforeEach void configure() {
        CONFIG.discord.manageDescription = true;
        CONFIG.discord.manageNickname = false;
        CONFIG.authentication.username = "Bob";
    }

    @AfterEach void restore() {
        CONFIG.discord.manageDescription = previousManageDescription;
        CONFIG.discord.managePresence = previousManagePresence;
        CONFIG.discord.manageNickname = previousManageNickname;
        CONFIG.authentication.username = previousUsername;
        EVENT_BUS.unsubscribe(bot);
    }

    @Test void profileUpdatesAreOptIn() throws Exception {
        var defaults = new Config.Discord();
        assertFalse(defaults.manageDescription);
        assertFalse(defaults.managePresence);
        CONFIG.discord.manageDescription = defaults.manageDescription;
        CONFIG.discord.managePresence = defaults.managePresence;
        var session = new Session();
        use(session);
        bot.tickPresence();
        bot.setPresence(OnlineStatus.IDLE, Activity.customStatus("Queue"));
        bot.setBotDescription("Account status");
        update();
        bot.removeBotDescriptionLine();
        assertEquals(0, session.reads);
        assertEquals(0, session.writes);
    }

    @Test void sharedStatusKeepsDistinctRowsAndExpiresStaleAccounts(@TempDir Path dir) throws Exception {
        var file = dir.resolve("state.json");
        var edits = new ArrayList<Map<Phase, String>>();
        var queue = new Status(Phase.QUEUED, "353 / 561", 27 * 3600 + 30 * 60 + 52);
        SharedStatusMessage.publish(file, "Samuel", queue, 0, edits::add);
        SharedStatusMessage.publish(file, "Sam", new Status(Phase.ONLINE, "online", 3603), 1, edits::add);
        SharedStatusMessage.publish(file, "Samuel", queue, 2, edits::add);
        assertEquals(2, edits.size());
        var panels = SharedStatusMessage.panels(edits.getLast());
        assertEquals("**Sam**: online - `01:00:03`", panels.getFirst().getDescription());
        assertEquals("**Samuel**: 353 / 561 - `27:30:52`", panels.getLast().getDescription());
        assertNotEquals(panels.getFirst().getColorRaw(), panels.getLast().getColorRaw());
        SharedStatusMessage.publish(file, "Sam", new Status(Phase.OFFLINE, "offline", 5), 121_000, edits::add);
        assertEquals(Map.of(Phase.OFFLINE, "**Sam**: offline - `00:00:05`"), edits.getLast());
        SharedStatusMessage.publish(file, "Sam", null, 121_001, edits::add);
        assertEquals(Map.of(Phase.OFFLINE, "No active proxies."), edits.getLast());
    }

    @Test void sharedStatusRetriesUnconfirmedEdits(@TempDir Path dir) throws Exception {
        var file = dir.resolve("state.json");
        var edits = new ArrayList<Map<Phase, String>>();
        var online = new Status(Phase.ONLINE, "online", 12);
        assertThrows(IllegalStateException.class, () ->
            SharedStatusMessage.publish(file, "Sam", online, 0, text -> { throw new IllegalStateException(); }));
        SharedStatusMessage.publish(file, "Sam", online, 1, edits::add);
        assertEquals(List.of(Map.of(Phase.ONLINE, "**Sam**: online - `00:00:12`")), edits);
    }

    @Test void delayedRestCallsNeverBlockOrAccumulate() throws Exception {
        var session = new Session();
        use(session);
        try (var executor = Executors.newSingleThreadExecutor()) {
            executor.submit(this::update).get(1, TimeUnit.SECONDS);
            for (int i = 0; i < 100; i++) update();
            assertEquals(1, session.reads);
            session.retrieve.complete(info("previous description"));
            assertEquals(1, session.writes);
            assertFalse(session.update.isDone());
            for (int i = 0; i < 100; i++) update();
            assertEquals(1, session.reads);
            session.update.complete(null);
            update();
            assertEquals(2, session.reads);
        }
    }

    @Test void failuresReleaseTheGate() throws Exception {
        var session = new Session();
        use(session);
        update();
        session.retrieve.completeExceptionally(new IllegalStateException("test retrieval failure"));
        session.retrieve = new CompletableFuture<>();
        update();
        assertEquals(2, session.reads);
        session.retrieve.complete(info("previous description"));
        session.update.completeExceptionally(new IllegalStateException("test update failure"));
        session.retrieve = new CompletableFuture<>();
        update();
        assertEquals(3, session.reads);
        session.retrieve.complete(info("**Online**:\n  Bob 2b2t"));
        session.submissionFailure = true;
        update();
        assertEquals(4, session.reads);
        session.submissionFailure = false;
        update();
        assertEquals(5, session.reads);
    }

    @Test void staleSessionCannotWriteOrReleaseNewSessionsGate() throws Exception {
        var old = new Session();
        use(old);
        update();
        var current = new Session();
        use(current);
        update();
        assertEquals(1, current.reads);
        old.retrieve.complete(info("old description"));
        assertEquals(0, old.writes);
        assertEquals(0, current.writes);
        update();
        assertEquals(1, current.reads);
        current.retrieve.complete(info("current description"));
        assertEquals(1, current.writes);
        current.update.complete(null);
        update();
        assertEquals(2, current.reads);
    }

    @Test void shutdownAndDisabledManagementDiscardPendingRetrieval() throws Exception {
        var session = new Session();
        use(session);
        update();
        session.status = JDA.Status.SHUTTING_DOWN;
        session.retrieve.complete(info("previous description"));
        assertEquals(0, session.writes);
        session.status = JDA.Status.CONNECTED;
        session.retrieve = new CompletableFuture<>();
        update();
        CONFIG.discord.manageDescription = false;
        session.retrieve.complete(info("previous description"));
        assertEquals(0, session.writes);
    }

    @Test void unchangedDescriptionSkipsWriteAndDirectSetterIsAsync() throws Exception {
        var session = new Session();
        use(session);
        session.retrieve.complete(info("**Online**:\n  Bob 2b2t"));
        update();
        assertEquals(0, session.writes);
        update();
        assertEquals(2, session.reads);
        bot.setBotDescription("manual description");
        assertEquals(1, session.writes);
        assertFalse(session.update.isDone());
    }

    @Test void accountsWithTheSamePrefixKeepTheirOwnLines() {
        String description = DiscordBot.mergeDescription("**Online**:\n  Sam Queue 49 / 609, ETA Dec 13 09:38 UTC",
            "Samuel", "2b2t since Dec 13 04:58 UTC", true, false);
        assertEquals("**Online**:\n  Sam Queue 49 / 609, ETA Dec 13 09:38 UTC\n  Samuel 2b2t since Dec 13 04:58 UTC", description);
        assertEquals("**Online**:\n  Sam 2b2t since Dec 13 09:40 UTC\n  Samuel 2b2t since Dec 13 04:58 UTC",
            DiscordBot.mergeDescription(description, "Sam", "2b2t since Dec 13 09:40 UTC", false, false));
    }

    @Test void queueLinesRefreshOnlyWhenDue() {
        String description = "**Online**:\n  Alice 2b2t since Dec 13 04:58 UTC\n  Bob Queue 202 / 610, ETA Dec 13 21:33 UTC";
        assertNull(DiscordBot.mergeDescription(description, "Bob", "Queue 201 / 610, ETA Dec 13 21:31 UTC", false, false));
        assertEquals("**Online**:\n  Alice 2b2t since Dec 13 04:58 UTC\n  Bob Queue 201 / 610, ETA Dec 13 21:31 UTC",
            DiscordBot.mergeDescription(description, "Bob", "Queue 201 / 610, ETA Dec 13 21:31 UTC", true, false));
        // leaving the queue is a state change, written at once
        assertEquals("**Online**:\n  Alice 2b2t since Dec 13 04:58 UTC\n  Bob 2b2t since Dec 13 21:30 UTC",
            DiscordBot.mergeDescription(description, "Bob", "2b2t since Dec 13 21:30 UTC", false, false));
    }

    @Test void linesAreInsertedInOrderRemovedAndCleared() {
        String description = "**Online**:\n  Alice Disconnected\n  Zoe 2b2t since Dec 13 04:59 UTC\n  Bob stale duplicate";
        assertEquals("**Online**:\n  Alice Disconnected\n  Bob Disconnected\n  Zoe 2b2t since Dec 13 04:59 UTC",
            DiscordBot.mergeDescription(description, "Bob", "Disconnected", false, false));
        assertEquals("**Online**:\n  Alice Disconnected\n  Zoe 2b2t since Dec 13 04:59 UTC",
            DiscordBot.mergeDescription(description, "Bob", null, true, false));
        assertEquals("**Online**:\n  Bob Disconnected",
            DiscordBot.mergeDescription(description, "Bob", "Disconnected", false, true));
        assertNull(DiscordBot.mergeDescription("**Online**:\n  Alice Disconnected", "Bob", null, true, false));
    }

    private void update() {
        bot.updateBotDescription("2b2t");
    }

    private void use(Session session) throws Exception {
        var field = DiscordBot.class.getDeclaredField("jda");
        field.setAccessible(true);
        field.set(bot, session.jda);
    }

    private static ApplicationInfo info(String description) {
        return stub(ApplicationInfo.class, (p, m, a) -> {
            if (m.getName().equals("getDescription")) return description;
            throw new AssertionError(m);
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    private static final class Session {
        private CompletableFuture<ApplicationInfo> retrieve = new CompletableFuture<>();
        private final CompletableFuture<Void> update = new CompletableFuture<>();
        private int reads;
        private int writes;
        private boolean submissionFailure;
        private JDA.Status status = JDA.Status.CONNECTED;
        private final RestAction<?> retrieval = stub(RestAction.class, (p, m, a) -> {
            if (m.getName().equals("submit")) {
                if (submissionFailure) throw new IllegalStateException("test submission failure");
                return retrieve;
            }
            throw new AssertionError(m);
        });
        private final ApplicationManager manager = stub(ApplicationManager.class, (p, m, a) -> switch (m.getName()) {
            case "setDescription" -> { writes++; yield p; }
            case "deadline" -> p;
            case "submit" -> update;
            case "queue" -> {
                @SuppressWarnings("unchecked") var failure = (Consumer<Throwable>) a[1];
                update.whenComplete((ignored, error) -> { if (error != null) failure.accept(error); });
                yield null;
            }
            default -> throw new AssertionError(m);
        });
        private final JDA jda = stub(JDA.class, (p, m, a) -> switch (m.getName()) {
            case "getStatus" -> status;
            case "retrieveApplicationInfo" -> { reads++; yield retrieval; }
            case "getApplicationManager" -> manager;
            default -> throw new AssertionError(m);
        });
    }
}
