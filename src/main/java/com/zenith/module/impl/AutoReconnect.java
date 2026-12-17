package com.zenith.module.impl;

import com.github.rfresh2.EventConsumer;
import com.google.common.collect.Sets;
import com.zenith.Proxy;
import com.zenith.event.client.ClientConnectEvent;
import com.zenith.event.client.ClientDisconnectEvent;
import com.zenith.event.module.AutoReconnectDecisionEvent;
import com.zenith.event.module.AutoReconnectEvent;
import com.zenith.module.api.Module;
import com.zenith.util.DisconnectReasonInfo;
import com.zenith.util.Wait;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.regex.Pattern;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.*;
import static com.zenith.util.DisconnectMessages.*;

public class AutoReconnect extends Module {
    private static final Pattern KICK_COUNTER = Pattern.compile("(?i)\\b(?:attempt|retry|kick|count)\\b\\s*[:#=]?\\s*(\\d{1,9})\\b");
    private @Nullable Future<?> autoReconnectFuture;
    private volatile @Nullable Retry retry;

    // A TCP connection is not a successful login. Count retries until we reach queue or play.
    public record Retry(ClientDisconnectEvent disconnect, int attempts, int immediateKicks, int maxAttempts) {
        public boolean repeatedKicks() {
            return immediateKicks >= 3;
        }

        public boolean stopped() {
            return repeatedKicks() || attempts >= maxAttempts;
        }
    }

    public @Nullable Retry retryFor(ClientDisconnectEvent event) {
        var current = retry;
        return current != null && current.disconnect() == event ? current : null;
    }

    @Override
    public List<EventConsumer<?>> registerEvents() {
        return List.of(
            // Decide before Proxy clears the session and Discord reports this disconnect.
            of(ClientDisconnectEvent.class, 20, this::handleDisconnectEvent),
            of(ClientConnectEvent.class, this::handleConnectEvent),
            of(AutoReconnectDecisionEvent.class, this::defaultAutoReconnectCancelHandler)
        );
    }

    @Override
    public boolean enabledSetting() {
        return CONFIG.client.extra.autoReconnect.enabled;
    }

    public synchronized boolean cancelAutoReconnect() {
        if (autoReconnectIsInProgress()) {
            retry = null;
            var future = this.autoReconnectFuture;
            this.autoReconnectFuture = null;
            if (future != null) future.cancel(true);
            return true;
        }
        return false;
    }

    public synchronized boolean autoReconnectIsInProgress() {
        return this.autoReconnectFuture != null && !this.autoReconnectFuture.isDone();
    }

    @Override
    public void onDisable() {
        cancelAutoReconnect();
        retry = null;
    }

    public synchronized void handleDisconnectEvent(ClientDisconnectEvent event) {
        var autoReconnectEvent = new AutoReconnectDecisionEvent(event, CONFIG.client.extra.autoReconnect.delaySeconds);
        EVENT_BUS.post(autoReconnectEvent);
        if (autoReconnectEvent.isCancelled()) {
            retry = null;
            info("Cancelling AutoReconnect because disconnect reason is not reconnectable");
            return;
        }
        var proxy = Proxy.getInstance();
        var session = proxy.getClient();
        boolean joined = event.wasInQueue() || (session != null && (session.isInQueue() || session.isWasOnline()));
        var next = nextRetry(retry, event, joined, proxy.isOn2b2t(), CONFIG.client.extra.autoReconnect.maxAttempts);
        if (next.stopped()) {
            cancelAutoReconnect();
            retry = next;
            warn("AutoReconnect stopped after {} retries ({} consecutive immediate 2b2t kicks). Use connect to retry.",
                next.attempts(), next.immediateKicks());
            return;
        }
        retry = next;
        scheduleAutoReconnect(autoReconnectEvent.getDelaySeconds());
    }

    private static Retry nextRetry(@Nullable Retry previous, ClientDisconnectEvent event, boolean joined, boolean on2b2t, int maxAttempts) {
        boolean continuing = !joined && previous != null && !previous.stopped();
        int attempts = continuing ? previous.attempts() + 1 : 0;
        // The shared-IP kick can arrive before the tab footer tells us whether priority expired.
        boolean immediateKick = on2b2t && !joined && event.onlineDuration().toSeconds() <= 1
            && DisconnectReasonInfo.getDisconnectCategory(event.reason()) == DisconnectReasonInfo.DisconnectCategory.KICK;
        int kicks = 0;
        if (immediateKick) {
            boolean sameReason = continuing && previous.immediateKicks() > 0
                && sameKickReason(previous.disconnect().reason(), event.reason());
            kicks = sameReason ? previous.immediateKicks() + 1 : 1;
        }
        return new Retry(event, attempts, kicks, maxAttempts);
    }

    private static boolean sameKickReason(String previous, String current) {
        if (previous.equals(current)) return true;
        // Only an explicit counter may advance. Error codes and other numbers are significant.
        var before = KICK_COUNTER.matcher(previous);
        var after = KICK_COUNTER.matcher(current);
        return before.find() && after.find()
            && previous.substring(0, before.start(1)).equals(current.substring(0, after.start(1)))
            && previous.substring(before.end(1)).equals(current.substring(after.end(1)))
            && Integer.parseInt(after.group(1)) == Integer.parseInt(before.group(1)) + 1;
    }

    public synchronized void scheduleAutoReconnect(final int delaySeconds) {
        if (autoReconnectIsInProgress()) {
            info("AutoReconnect already in progress, not starting another");
            return;
        }
        this.autoReconnectFuture = EXECUTOR.submit(() -> autoReconnectRunnable(delaySeconds));
    }

    public synchronized void handleConnectEvent(ClientConnectEvent event) {
        // The async TCP event can arrive after a rapid kick has scheduled the next retry.
        var session = Proxy.getInstance().getClient();
        if (session != null && !session.isDisconnecting()) cancelAutoReconnect();
    }

    private void autoReconnectRunnable(int delaySeconds) {
        try {
            delayBeforeReconnect(delaySeconds);
            synchronized (this) {
                if (Thread.currentThread().isInterrupted()) return;
                this.autoReconnectFuture = null;
            }
            Proxy.getInstance().connectAndCatchExceptions();
        } catch (final Exception e) {
            if (e instanceof InterruptedException) info("AutoReconnect stopped");
            else DEFAULT_LOG.error("Error reconnecting", e);
        }
    }

    private void delayBeforeReconnect(int delaySeconds) {
        EVENT_BUS.postAsync(new AutoReconnectEvent(delaySeconds));
        // random jitter to help prevent multiple clients from logging in at the same time
        Wait.waitRandomMs(1000);
        for (int i = delaySeconds; i > 0; i-=10) {
            info("Reconnecting in {}s", i);
            Wait.wait(Math.min(10, i));
        }
    }

    private static final Set<String> NON_RECONNECTABLE_DISCONNECT_REASONS = Sets.newHashSet(
        SYSTEM_DISCONNECT,
        MANUAL_DISCONNECT,
        SERVER_CLOSING_MESSAGE,
        LOGIN_FAILED,
        AUTH_REQUIRED,
        MAX_PT_DISCONNECT
    );

    public void defaultAutoReconnectCancelHandler(AutoReconnectDecisionEvent event) {
        if (NON_RECONNECTABLE_DISCONNECT_REASONS.contains(event.getDisconnectEvent().reason())) {
            event.setCancelled(true);
        }
    }
}
