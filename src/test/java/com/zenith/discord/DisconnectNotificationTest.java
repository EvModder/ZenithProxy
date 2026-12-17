package com.zenith.discord;

import com.zenith.event.client.ClientConnectEvent;
import com.zenith.event.client.ClientDisconnectEvent;
import com.zenith.module.impl.AutoDisconnect;
import com.zenith.module.impl.AutoReconnect;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.CONFIG;
import static com.zenith.Globals.EVENT_BUS;
import static org.junit.jupiter.api.Assertions.*;

class DisconnectNotificationTest {
    private boolean mentionOnDisconnect;

    @BeforeEach void setup() {
        mentionOnDisconnect = CONFIG.discord.mentionRoleOnDisconnect;
        CONFIG.discord.mentionRoleOnDisconnect = false;
    }

    @AfterEach void restore() {
        CONFIG.discord.mentionRoleOnDisconnect = mentionOnDisconnect;
    }

    private static void assertNotified(String reason, Duration online, boolean inQueue) {
        var listener = new TestListener();
        listener.handleDisconnectEvent(new ClientDisconnectEvent(
            reason, Duration.ofDays(2).plus(online), online, inQueue, inQueue ? 10 : 0));
        assertEquals(1, listener.sent.size());
        var embed = listener.sent.getFirst();
        assertEquals(CONFIG.authentication.username + " disconnected", embed.title());
        assertTrue(embed.fields().stream().anyMatch(f -> f.name().equals("Reason") && f.value().equals(reason)));
    }

    @Test void safetyLogoutsAreReportedImmediately() {
        for (String reason : new String[]{"Health: 1.0 <= 5", "Totem Pop - 1 remaining",
            "Thunder", "Unknown Player: visitor", "Auto Client Disconnect"}) {
            for (Duration online : new Duration[]{Duration.ZERO, Duration.ofSeconds(9), Duration.ofSeconds(179)}) {
                assertNotified(AutoDisconnect.AUTODISCONNECT_REASON_PREFIX + reason, online, false);
            }
        }
    }

    @Test void ordinaryDisconnectsAreReportedRegardlessOfDurationOrQueueState() {
        for (Duration online : new Duration[]{Duration.ZERO, Duration.ofSeconds(9), Duration.ofSeconds(179),
            Duration.ofMinutes(3), Duration.ofMinutes(4)}) {
            for (boolean inQueue : new boolean[]{false, true}) {
                assertNotified("Connection reset by peer", online, inQueue);
            }
        }
    }

    @Test void shortDisconnectsStillUseTheMentionSetting() {
        CONFIG.discord.mentionRoleOnDisconnect = true;
        assertNotified("Connection reset by peer", Duration.ZERO, true);
    }

    @Test void repeatedPreQueueKicksStopRetriesAndMentionOnceWithoutChangingPriority() {
        var listener = new TestListener();
        var reconnect = new AutoReconnect() {
            int scheduled;
            @Override public void scheduleAutoReconnect(int delaySeconds) { scheduled++; }
        };
        var server = CONFIG.client.server.address;
        var prio = CONFIG.authentication.prio;
        var role = CONFIG.discord.notificationMentionRoleId;
        var owner = CONFIG.discord.accountOwnerRoleId;
        var limit = CONFIG.client.extra.autoReconnect.maxAttempts;
        try {
            CONFIG.client.server.address = "2b2t.org";
            CONFIG.authentication.prio = true;
            CONFIG.discord.notificationMentionRoleId = "";
            CONFIG.discord.accountOwnerRoleId = "123";
            CONFIG.client.extra.autoReconnect.maxAttempts = 50;
            EVENT_BUS.subscribe(this, of(ClientDisconnectEvent.class, e -> listener.handleDisconnectEvent(e, reconnect.retryFor(e))));
            reconnect.subscribeEvents();
            String kick = "You have lost connection to the server";
            for (var reason : List.of("Connection reset by peer", "You are already connected to this proxy!", kick, kick, kick)) {
                EVENT_BUS.post(new ClientConnectEvent());
                EVENT_BUS.post(new ClientDisconnectEvent(reason, Duration.ofSeconds(1), Duration.ofSeconds(1), false, 0));
            }
            assertEquals(4, reconnect.scheduled);
            assertEquals(4, listener.sent.size()); // reset, already connected, first kick, stop
            assertEquals(List.of("<@&123>"), listener.mentions);
            assertTrue(listener.sent.getLast().title().contains("AutoReconnect stopped"));
            assertTrue(CONFIG.authentication.prio);

            // A new attempt gets a fresh budget. Queue entry resets it; TCP alone does not.
            CONFIG.client.extra.autoReconnect.maxAttempts = 1;
            EVENT_BUS.post(new ClientDisconnectEvent(kick));
            EVENT_BUS.post(new ClientDisconnectEvent(kick, Duration.ZERO, Duration.ZERO, true, 10));
            EVENT_BUS.post(new ClientConnectEvent());
            EVENT_BUS.post(new ClientDisconnectEvent("Connection reset by peer"));
            assertEquals(6, reconnect.scheduled);
            assertTrue(listener.sent.getLast().description().contains("retry limit (1)"));

            CONFIG.client.extra.autoReconnect.maxAttempts = 50;
            for (var reason : List.of("Connection reset by peer", "You are already connected to this proxy!",
                "You are logging in too fast, try again later.")) {
                EVENT_BUS.post(new ClientDisconnectEvent(reason));
            }
            assertEquals(9, reconnect.scheduled);
            CONFIG.client.server.address = "example.invalid";
            for (int i = 0; i < 3; i++) EVENT_BUS.post(new ClientDisconnectEvent(kick));
            assertEquals(12, reconnect.scheduled);
            assertEquals(1, listener.mentions.size());

            CONFIG.client.server.address = "2b2t.org";
            int sent = listener.sent.size();
            for (var suffix : List.of("error 1", "error 2", "error 3", "busy (attempt 3)", "busy (attempt 1)")) {
                EVENT_BUS.post(new ClientDisconnectEvent(kick + ": " + suffix));
            }
            assertEquals(sent + 5, listener.sent.size()); // distinct reasons must remain visible
            assertEquals(17, reconnect.scheduled);
            EVENT_BUS.post(new ClientDisconnectEvent(kick + ": busy (attempt 2)"));
            EVENT_BUS.post(new ClientDisconnectEvent(kick + ": busy (attempt 3)"));
            assertEquals(18, reconnect.scheduled);
            assertEquals(sent + 6, listener.sent.size());
            assertEquals(2, listener.mentions.size());
            assertTrue(listener.sent.getLast().title().contains("AutoReconnect stopped"));
        } finally {
            EVENT_BUS.unsubscribe(this);
            reconnect.unsubscribeEvents();
            CONFIG.client.server.address = server;
            CONFIG.authentication.prio = prio;
            CONFIG.discord.notificationMentionRoleId = role;
            CONFIG.discord.accountOwnerRoleId = owner;
            CONFIG.client.extra.autoReconnect.maxAttempts = limit;
        }
    }

    private static class TestListener extends NotificationEventListener {
        final List<Embed> sent = new ArrayList<>();
        final List<String> mentions = new ArrayList<>();
        @Override public void sendEmbedMessage(Embed embed) { sent.add(embed); }
        @Override public void sendEmbedMessage(String message, Embed embed) { mentions.add(message); sent.add(embed); }
        @Override public void updatePresence() { }
    }
}
