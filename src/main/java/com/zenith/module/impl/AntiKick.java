package com.zenith.module.impl;

import com.github.rfresh2.EventConsumer;
import com.zenith.Proxy;
import com.zenith.event.client.ClientTickEvent;
import com.zenith.event.module.ClientSwingEvent;
import com.zenith.event.module.EntityFishHookSpawnEvent;
import com.zenith.event.player.PlayerConnectedEvent;
import com.zenith.module.api.Module;
import com.zenith.network.server.ServerSession;
import com.zenith.util.math.MathHelper;
import com.zenith.util.timer.Timer;
import com.zenith.util.timer.Timers;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.Hand;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.ServerboundSwingPacket;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.CACHE;
import static com.zenith.Globals.CONFIG;

public class AntiKick extends Module {
    private double lastPosX = 0;
    private double lastPosZ = 0;
    private Instant lastPosTime = Instant.now();
    private Instant lastFishingTime = Instant.now();
    private Instant lastSwingTime = Instant.now();
    private final Timer timer = Timers.timer();

    @Override
    public List<EventConsumer<?>> registerEvents() {
        return List.of(
            of(PlayerConnectedEvent.class, this::onProxyClientConnectedEvent),
            of(ClientTickEvent.class, this::onClientTick),
            of(EntityFishHookSpawnEvent.class, this::onEntityFishHookSpawnEvent),
            of(ClientSwingEvent.class, this::onClientSwingEvent)
        );
    }

    @Override
    public boolean enabledSetting() {
        return CONFIG.client.extra.antiKick.enabled;
    }

    @Override
    public void onEnable() {
        reset();
    }

    private synchronized void reset() {
        this.lastPosX = CACHE.getPlayerCache().getX();
        this.lastPosZ = CACHE.getPlayerCache().getZ();
        this.lastPosTime = this.lastFishingTime = this.lastSwingTime = Instant.now();
    }

    public void onProxyClientConnectedEvent(final PlayerConnectedEvent event) {
        reset();
    }

    protected void kick(final ServerSession player) {
        player.disconnect("[AntiKick] Kicked for inactivity");
    }

    protected void sendSwing() {
        sendClientPacketAsync(new ServerboundSwingPacket(Hand.MAIN_HAND));
    }

    private boolean walkedSince(final Instant cutoff, final Instant now) {
        final var distance = MathHelper.manhattanDistance2d(lastPosX, lastPosZ, CACHE.getPlayerCache().getX(), CACHE.getPlayerCache().getZ());
        if (distance >= CONFIG.client.extra.antiKick.minWalkDistance) {
            lastPosX = CACHE.getPlayerCache().getX();
            lastPosZ = CACHE.getPlayerCache().getZ();
            lastPosTime = now;
            return true;
        }
        return lastPosTime.isAfter(cutoff);
    }

    synchronized void checkInactivity(final ServerSession player, final Instant now) {
        final var cutoff = now.minus(Duration.ofMinutes(CONFIG.client.extra.antiKick.playerInactivityKickMins));
        // Walk is checked first because it also advances the walk checkpoint.
        if (walkedSince(cutoff, now) || lastFishingTime.isAfter(cutoff) || lastSwingTime.isAfter(cutoff)) return;
        switch (CONFIG.client.extra.antiKick.idleAction) {
            case KICK -> kick(player);
            case SWING -> {
                lastSwingTime = now;
                sendSwing();
                info("Swung to reset the server idle timer for the inactive player");
            }
        }
    }

    public void onClientTick(final ClientTickEvent event) {
        if (!timer.tick(10 * 1000)) return; // process event every 10 seconds
        if (!Proxy.getInstance().hasActivePlayer()) return;
        final var currentPlayer = Proxy.getInstance().getCurrentPlayer().get();
        if (currentPlayer == null) return;
        checkInactivity(currentPlayer, Instant.now());
    }

    public void onEntityFishHookSpawnEvent(final EntityFishHookSpawnEvent event) {
        if (event.getOwnerEntityId() == CACHE.getPlayerCache().getEntityId())
            lastFishingTime = Instant.now();
    }

    public void onClientSwingEvent(final ClientSwingEvent event) {
        lastSwingTime = Instant.now();
    }
}
