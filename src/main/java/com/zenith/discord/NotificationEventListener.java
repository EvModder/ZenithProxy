package com.zenith.discord;

import com.zenith.Proxy;
import com.zenith.event.chat.ActionBarTextEvent;
import com.zenith.event.chat.DeathMessageChatEvent;
import com.zenith.event.chat.SystemChatEvent;
import com.zenith.event.client.*;
import com.zenith.event.discord.NotificationSentEvent;
import com.zenith.event.module.*;
import com.zenith.event.player.*;
import com.zenith.event.plugin.PluginLoadFailureEvent;
import com.zenith.event.queue.QueueCompleteEvent;
import com.zenith.event.queue.QueuePositionUpdateEvent;
import com.zenith.event.queue.QueueStartEvent;
import com.zenith.event.server.ServerPlayerConnectedEvent;
import com.zenith.event.server.ServerPlayerDisconnectedEvent;
import com.zenith.event.server.ServerRestartingEvent;
import com.zenith.event.update.UpdateAvailableEvent;
import com.zenith.event.update.UpdateStartEvent;
import com.zenith.feature.api.fileio.FileIOApi;
import com.zenith.feature.player.World;
import com.zenith.feature.player.PearlTeleportTracker.Position;
import com.zenith.feature.queue.Queue;
import com.zenith.module.impl.AntiAFK;
import com.zenith.module.impl.AutoReconnect;
import com.zenith.module.impl.SessionTimeLimit;
import com.zenith.util.ChatUtil;
import com.zenith.util.DisconnectReasonInfo;
import com.zenith.util.math.MathHelper;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.*;
import static com.zenith.command.impl.StatusCommand.getCoordinates;
import static com.zenith.discord.DiscordBot.*;
import static com.zenith.util.DisconnectMessages.*;
import static com.zenith.util.math.MathHelper.formatDuration;
import static java.util.Arrays.asList;
import static java.util.Objects.nonNull;

public class NotificationEventListener {
    private final ServerRestartNotifications restarts = new ServerRestartNotifications(
        () -> ServerRestartNotifications.stateFile(CONFIG.discord.restartNotificationStateDirectory,
            CONFIG.discord.channelId, CONFIG.client.server.address, CONFIG.client.server.port),
        () -> CONFIG.discord.restartCountdownPattern,
        embed -> DISCORD.sendServerRestartNotification(CONFIG.discord.mentionRoleOnServerRestart ? notificationMention() : null, embed),
        System::currentTimeMillis);
    private final DeathNotifications deaths = new DeathNotifications(embed -> {
        if (CONFIG.discord.mentionRoleOnDeath) sendEmbedMessage(notificationMention(), embed);
        else sendEmbedMessage(embed);
    }, System::nanoTime);
    public static final NotificationEventListener INSTANCE = new NotificationEventListener();

    // Why the account's last quit went unannounced; its rejoin then goes unannounced too.
    enum QuietQuit { MANUAL, RESTART }
    // The connect at launch is operator-initiated.
    private volatile QuietQuit quietQuit = QuietQuit.MANUAL;
    private volatile long quietQuitAt = System.currentTimeMillis();
    static final long QUIET_RESTART_REJOIN_MILLIS = TimeUnit.MINUTES.toMillis(15);
    // Disconnect command, reconnect command, and proxy shutdown/restart
    private static final Set<String> MANUAL_DISCONNECT_REASONS = Set.of(MANUAL_DISCONNECT, SYSTEM_DISCONNECT, SERVER_CLOSING_MESSAGE);

    public void subscribeEvents() {
        EVENT_BUS.subscribe(
            this,
            of(ClientConnectEvent.class, this::handleConnectEvent),
            of(ClientOnlineEvent.class, this::handlePlayerOnlineEvent),
            of(ClientConfigurationEvent.Entering.class, this::handleClientConfigurationEnteringEvent),
            of(ClientDisconnectEvent.class, this::handleDisconnectEvent),
            of(QueuePositionUpdateEvent.class, this::handleQueuePositionUpdateEvent),
            of(QueueWarningEvent.class, this::handleQueueWarning),
            of(AutoEatOutOfFoodEvent.class, this::handleAutoEatOutOfFoodEvent),
            of(QueueCompleteEvent.class, this::handleQueueCompleteEvent),
            of(QueueStartEvent.class, this::handleStartQueueEvent),
            of(ClientDeathEvent.class, this::handleDeathEvent),
            of(PearlTeleportEvent.class, this::handlePearlTeleport),
            of(ClientDeathMessageEvent.class, this::handleSelfDeathMessageEvent),
            of(HealthAutoDisconnectEvent.class, this::handleHealthAutoDisconnectEvent),
            of(PlayerConnectedEvent.class, this::handleProxyClientConnectedEvent),
            of(PlayerConnectedEvent.class, this::handleProxyClientConnectedEventCheck2b2tMCVersionMatch),
            of(SpectatorConnectedEvent.class, this::handleProxySpectatorConnectedEvent),
            of(PlayerDisconnectedEvent.class, this::handleProxyClientDisconnectedEvent),
            of(VisualRangeEnterEvent.class, this::handleVisualRangeEnterEvent),
            of(VisualRangeLeaveEvent.class, this::handleVisualRangeLeaveEvent),
            of(VisualRangeLogoutEvent.class, this::handleVisualRangeLogoutEvent),
            of(NonWhitelistedPlayerConnectedEvent.class, this::handleNonWhitelistedPlayerConnectedEvent),
            of(BlacklistedPlayerConnectedEvent.class, this::handleBlacklistedPlayerConnectedEvent),
            of(SpectatorDisconnectedEvent.class, this::handleProxySpectatorDisconnectedEvent),
            of(ActiveHoursConnectEvent.class, this::handleActiveHoursConnectEvent),
            of(DeathMessageChatEvent.class, this::handleDeathMessageChatEventKillMessage),
            of(ServerPlayerConnectedEvent.class, this::handleServerPlayerConnectedEventStalk),
            of(ServerPlayerDisconnectedEvent.class, this::handleServerPlayerDisconnectedEventStalk),
            of(UpdateStartEvent.class, this::handleUpdateStartEvent),
            of(ServerRestartingEvent.class, event -> handleRestartAnnouncement(event.message())),
            of(ActionBarTextEvent.class, event -> handleRestartAnnouncement(event.message())),
            of(SystemChatEvent.class, event -> handleRestartAnnouncement(event.message())),
            of(ClientLoginFailedEvent.class, this::handleProxyLoginFailedEvent),
            // of(ClientStartConnectEvent.class, this::handleStartConnectEvent),
            of(PrioStatusUpdateEvent.class, this::handlePrioStatusUpdateEvent),
            // of(AutoReconnectEvent.class, this::handleAutoReconnectEvent),
            of(MsaDeviceCodeLoginEvent.class, this::handleMsaDeviceCodeLoginEvent),
            of(UpdateAvailableEvent.class, this::handleUpdateAvailableEvent),
            of(ReplayStartedEvent.class, this::handleReplayStartedEvent),
            of(ReplayStoppedEvent.class, this::handleReplayStoppedEvent),
            of(PlayerTotemPopAlertEvent.class, this::handleTotemPopEvent),
            of(NoTotemsEvent.class, this::handleNoTotemsEvent),
            of(PluginLoadFailureEvent.class, this::handlePluginLoadFailure),
            of(SpawnPatrolTargetAcquiredEvent.class, this::handleSpawnPatrolTargetAcquiredEvent),
            of(SpawnPatrolTargetKilledEvent.class, this::handleSpawnPatrolTargetKilledEvent),
            of(SessionTimeLimitWarningEvent.class, this::handleSessionTimeLimitEvent),
            of(TasksCommandExecutedEvent.class, this::handleScheduledTaskCommandExecutedEvent)
        );
    }

    public void handleScheduledTaskCommandExecutedEvent(TasksCommandExecutedEvent event) {
        if (!CONFIG.client.extra.tasks.taskCommandExecutedNotification) return;
        sendEmbedMessage(Embed.builder()
            .title("Scheduled Task Executed")
            .addField("Command", "`" + event.command() + "`")
            .primaryColor());
    }

    public static String notificationMention() {
        return mentionRole(
            CONFIG.discord.notificationMentionRoleId.isEmpty()
                ? CONFIG.discord.accountOwnerRoleId
                : CONFIG.discord.notificationMentionRoleId
        );
    }

    public void handleSessionTimeLimitEvent(SessionTimeLimitWarningEvent event) {
        var embed = Embed.builder()
            .title("Session Time Limit Warning")
            .description(event.sessionTimeLimit().toHoursPart() + "h kick in: " + event.durationUntilKick().toMinutes() + "m")
            .primaryColor();
        if (CONFIG.client.extra.sessionTimeLimit.discordMentionPositions.contains((int) event.durationUntilKick().toMinutes())) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleSpawnPatrolTargetKilledEvent(SpawnPatrolTargetKilledEvent event) {
        var embed = Embed.builder()
            .title(CONFIG.authentication.username + " killed target " + event.profile().getName())
            .addField("Target", "[" + event.profile().getName() + "](https://namemc.com/profile/" + event.profile().getId() + ")", false)
            .addField("Death Message", escape(event.message())  , false)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.profile().getId()).toString())
            .successColor();
        sendEmbedMessage(embed);
    }

    public void handleSpawnPatrolTargetAcquiredEvent(SpawnPatrolTargetAcquiredEvent event) {
        var profile = event.targetProfile();
        var embed = Embed.builder()
            .title("Target Acquired")
            .addField("Target", "[" + profile.getName() + "](https://namemc.com/profile/" + profile.getProfileId() + ")", false)
            .addField("Position",getCoordinates(event.target()), false)
            .addField("Our Position", getCoordinates(CACHE.getPlayerCache().getThePlayer()), false)
            .addField("Distance", String.format("%.2f", Math.sqrt(CACHE.getPlayerCache().distanceSqToSelf(event.target()))), false)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(profile.getProfileId()).toString())
            .primaryColor();
        sendEmbedMessage(embed);
    }

    /** Prio accounts rejoin at once, so their manual quits and rejoins are not announced unless enabled. */
    public static boolean quietsManualConnections() {
        return !CONFIG.discord.prioManualConnectionNotifications && Proxy.getInstance().isPrio();
    }

    private static boolean quietsRestartConnections() {
        return !CONFIG.discord.prioRestartConnectionNotifications && Proxy.getInstance().isPrio();
    }

    /** Called before a connect a user asked for (connect command, controller login). */
    public void expectManualConnect() {
        quietQuit = QuietQuit.MANUAL;
        quietQuitAt = System.currentTimeMillis();
    }

    /** Records why the account quit; returns true when the quit goes unannounced. */
    private boolean recordQuit(final QuietQuit reason) {
        final boolean quiet = reason == QuietQuit.MANUAL ? quietsManualConnections()
            : reason == QuietQuit.RESTART && quietsRestartConnections();
        quietQuit = quiet ? reason : null;
        quietQuitAt = System.currentTimeMillis();
        return quiet;
    }

    static boolean isQuietRejoin(final QuietQuit quit, final long quitAt, final long now,
                                 final boolean manualQuiet, final boolean restartQuiet) {
        return quit == QuietQuit.MANUAL ? manualQuiet
            : quit == QuietQuit.RESTART && restartQuiet && now - quitAt <= QUIET_RESTART_REJOIN_MILLIS;
    }

    public void handleConnectEvent(ClientConnectEvent event) {
        // TODO: config option
        /*var embed = Embed.builder()
            .title(CONFIG.authentication.username+" connected")
            .inQueueColor()
            .addField("Server", CONFIG.client.server.address, true)
            // .addField("Proxy IP", CONFIG.server.getProxyAddress(), false) // TODO: config option
        ;
        if (CONFIG.discord.mentionRoleOnConnect) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }*/
        updatePresence();
    }

    public void handlePlayerOnlineEvent(ClientOnlineEvent event) {
        final QuietQuit quit = quietQuit;
        quietQuit = null;
        if (isQuietRejoin(quit, quietQuitAt, System.currentTimeMillis(), quietsManualConnections(), quietsRestartConnections())) return;
        var embedBuilder = Embed.builder()
            .title(CONFIG.authentication.username+" online")
            .successColor();
        event.queueWait()
            .ifPresent(duration -> embedBuilder.addField("Queue Duration", formatDuration(duration), true));
        if (CONFIG.discord.mentionRoleOnPlayerOnline) {
            sendEmbedMessage(notificationMention(), embedBuilder);
        } else {
            sendEmbedMessage(embedBuilder);
        }
    }

    public void handleClientConfigurationEnteringEvent(ClientConfigurationEvent.Entering event) {
        if (!CONFIG.client.extra.reconfiguringNotification) return;
        var embedBuilder = Embed.builder()
            .title("Reconfiguring...")
            .inQueueColor();
        sendEmbedMessage(embedBuilder);
    }

    public void handleDisconnectEvent(ClientDisconnectEvent event) {
        var reconnect = MODULE.get(AutoReconnect.class);
        handleDisconnectEvent(event, reconnect == null ? null : reconnect.retryFor(event));
    }

    void handleDisconnectEvent(ClientDisconnectEvent event, AutoReconnect.@Nullable Retry retry) {
        var category = DisconnectReasonInfo.getDisconnectCategory(event.reason());
        if (!event.manualDisconnect() && restartNotificationsEnabled()) {
            restarts.disconnected(event.reason(), CONFIG.discord.restartDisconnectPattern);
        }
        boolean quiet = recordQuit(MANUAL_DISCONNECT_REASONS.contains(event.reason()) ? QuietQuit.MANUAL
            : restarts.isRestartDisconnect(event.reason(), CONFIG.discord.restartDisconnectPattern) ? QuietQuit.RESTART : null);
        if (retry != null && retry.stopped()) {
            quietQuit = null;
            var embed = Embed.builder()
                .title(CONFIG.authentication.username + ": AutoReconnect stopped")
                .description(retry.repeatedKicks()
                    ? "2b2t rejected three consecutive logins for the same reason. Check priority status and the non-priority IP limit."
                    : "Reached the retry limit (" + retry.attempts() + ").")
                .addField("Last reason", event.reason(), false)
                .addField("Resume", "Run `connect` to try again.", false)
                .errorColor();
            if (CONFIG.discord.mentionRoleOnDisconnect || (retry.repeatedKicks() && Proxy.getInstance().isPrio()
                && CONFIG.client.extra.prioStatusChangeMention && CONFIG.discord.mentionRoleOnPrioUpdate)) {
                sendEmbedMessage(notificationMention(), embed);
            } else {
                sendEmbedMessage(embed);
            }
            EXECUTOR.execute(this::updatePresence);
            return;
        }
        if (quiet || (retry != null && retry.immediateKicks() > 1)) {
            EXECUTOR.execute(this::updatePresence);
            return;
        }
        var embed = Embed.builder()
            .title(CONFIG.authentication.username+" disconnected")
            .addField(/*Server-given reason*/"Reason", event.reason(), false)
            // .addField("Why?", category.getWikiURL(), false)//TODO: config option
            // .addField("Category", category.toString(), false) //TODO: config option
            .addField("Online Duration", formatDuration(event.onlineDurationWithQueueSkip()), false)
            .errorColor();
        if (Proxy.getInstance().isOn2b2t()) {
            switch (category) {
                case KICK -> {
                    if (!Proxy.getInstance().isPrio()) {
                        if (event.onlineDuration().toSeconds() >= 0L && event.onlineDuration().toSeconds() <= 1L) {
                            embed.description("""
                      You have likely been kicked for reaching the 2b2t non-prio account IP limit.
                      Consider configuring a connection proxy with the `clientConnection` command.
                      Or migrate ZenithProxy instances to multiple hosts/IP's.
                      """);
                        } else if (event.wasInQueue() && event.queuePosition() <= 1) {
                            embed.description("""
                      You have likely been kicked due to being IP banned by 2b2t.
                      To check, try connecting and waiting through queue with the same account from a different IP.
                      """);
                        } else if (!event.wasInQueue()
                            && MathHelper.isInRange( // whether we were kicked at session time limit +- 30s
                            event.onlineDuration().toSeconds(),
                            MODULE.get(SessionTimeLimit.class).getSessionTimeLimit().toSeconds(), 30L)
                        ) {
                            embed.description("""
                        You have likely been kicked for reaching the non-prio session time limit.
                        2b2t kicks non-prio players after %s hours online.
                        """.formatted(MODULE.get(SessionTimeLimit.class).getSessionTimeLimit().toHours()));
                        } else if (!event.wasInQueue()
                            && MathHelper.isInRange( // whether we were kicked at 20 minutes +- 30s
                            event.onlineDuration().toSeconds(),
                            TimeUnit.MINUTES.toSeconds(20),
                            30L)
                        ) {
                            String msg = "You have possibly been kicked by 2b2t's AntiAFK plugin";
                            if (!MODULE.get(AntiAFK.class).isEnabled()) {
                                msg += "\n\nConsider enabling ZenithProxy's AntiAFK module: `antiAFK on`";
                            }
                            embed.description(msg);
                        }
                    }
                }
                case CONNECTION_ISSUE, CONNECTION_ISSUE_PLAYER, CONNECTION_ISSUE_2B2T -> {
                    embed.addField("2b2t Status", "https://status.2b2t.org/");
                }
            }
        }
        if (CONFIG.discord.mentionRoleOnDisconnect) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
        EXECUTOR.execute(this::updatePresence);
    }

    public void handleQueueWarning(QueueWarningEvent event) {
        sendEmbedMessage((event.mention() ? notificationMention() : ""), Embed.builder()
            .title(CONFIG.authentication.username+" Queue Warning")
            .addField("Queue Position", "[" + Queue.queuePositionStr() + "]", false)
            .inQueueColor());
    }

    public void handleQueuePositionUpdateEvent(QueuePositionUpdateEvent event) {
        updatePresence();
    }

    public void handleAutoEatOutOfFoodEvent(final AutoEatOutOfFoodEvent event) {
        var embed = Embed.builder()
            .title("AutoEat Out Of Food")
            .description("AutoEat threshold met but player has no food")
            .errorColor();
        if (CONFIG.client.extra.autoEat.warningMention) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleQueueCompleteEvent(QueueCompleteEvent event) {
        updatePresence();
    }

    public void handleStartQueueEvent(QueueStartEvent event) {
        if (event.wasOnline() && Proxy.getInstance().isOn2b2t() && restartNotificationsEnabled()) restarts.restarted();
        var embed = Embed.builder()
            .title(CONFIG.authentication.username+" started queuing")
            .inQueueColor()
            .addField("Regular Queue", Queue.getQueueStatus().regular(), true)
            .addField("Priority Queue", Queue.getQueueStatus().prio(), true);

        if(!event.wasOnline()) return; // TODO: config option
        if (recordQuit(restarts.isRestartDue() ? QuietQuit.RESTART : null)) {
            updatePresence();
            return;
        }
        if (event.wasOnline()) {
            embed
                .addField("Info", "Kicked to queue", false)
                .addField("Online Duration", formatDuration(event.wasOnlineDuration()), false);
        }
        if (CONFIG.discord.mentionRoleOnStartQueue) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
        updatePresence();
    }

    public void handlePearlTeleport(PearlTeleportEvent event) {
        var settings = CONFIG.client.extra.pearlNotifications;
        if (!settings.enabled || (!settings.whileClientConnected && (Proxy.getInstance().hasActivePlayer()
            || Proxy.getInstance().getSpectatorConnections().stream().anyMatch(s -> s.isLoggedIn())))) return;
        sendEmbedMessage(Embed.builder().title(CONFIG.authentication.username + " was pearled")
            .description(pearlDescription(event))
            .addField("From", teleportLocation(event.from()), false)
            .addField("To", teleportLocation(event.to()), false)
            .primaryColor());
    }

    static String pearlDescription(PearlTeleportEvent event) {
        var from = event.from();
        var to = event.to();
        if (!from.dimension().equals(to.dimension())) return "Cross-dimension teleport.";
        double distance = Math.hypot(Math.hypot(to.x() - from.x(), to.z() - from.z()), to.y() - from.y());
        long rounded = (long) Math.pow(10, Math.floor(Math.log10(distance)));
        return String.format(Locale.ROOT, "Teleported >%,d blocks.", rounded);
    }

    private static String teleportLocation(Position position) {
        return position.dimension() + (CONFIG.discord.reportCoords
            ? " ||[" + MathHelper.floorI(position.x()) + ", " + MathHelper.floorI(position.y()) + ", " + MathHelper.floorI(position.z()) + "]||"
            : " (Coords disabled)");
    }

    public void handleDeathEvent(ClientDeathEvent event) {
        var embed = Embed.builder()
            .title(CONFIG.authentication.username + " died")
            .errorColor()
            .addField("Coordinates", event.coordinates() == null
                ? getCoordinates(CACHE.getPlayerCache().getThePlayer()) : event.coordinates(), false)
            .addField("Dimension", event.dimension() == null
                ? World.getCurrentDimension().name() : event.dimension(), false);
        if (event.message() != null && !event.message().isBlank()) embed.addField("Message", escape(event.message()), false);
        deaths.death(embed);
        EXECUTOR.schedule(() -> deaths.flush(embed), 2, TimeUnit.SECONDS);
    }

    public void handleSelfDeathMessageEvent(ClientDeathMessageEvent event) {
        deaths.message(escape(event.message()));
    }

    public void handleHealthAutoDisconnectEvent(HealthAutoDisconnectEvent event) {
        var embed = Embed.builder()
            .title(CONFIG.authentication.username+" Health AutoDisconnect Triggered")
            .addField("Health", CACHE.getPlayerCache().getThePlayer().getHealth(), true)
            .primaryColor();
        if (CONFIG.client.extra.utility.actions.autoDisconnect.mentionOnDisconnect) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleProxyClientConnectedEvent(PlayerConnectedEvent event) {
        if (!CONFIG.discord.clientConnectionMessages) return;

        //TODO: config setting to enable hiding connection msgs for friend-list/connection-list/other-list
        if (PLAYER_LISTS.getFriendsList().contains(event.clientGameProfile())
            && PLAYER_LISTS.getSpectatorWhitelist().contains(event.clientGameProfile())) return;

        var embed = Embed.builder()
            .title(event.clientGameProfile().getName()+" connected to "+CONFIG.authentication.username+"-Proxy")
            // .title(CONFIG.authentication.username+"-Proxy connected")
            // .addField("Username", escape(event.clientGameProfile().getName()), false)
            // .addField("MC Version", event.session().getMCVersion(), false)//TODO: config field
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.clientGameProfile().getId()).toString())
            .primaryColor();
        if (CONFIG.discord.mentionOnClientConnected) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleProxyClientConnectedEventCheck2b2tMCVersionMatch(PlayerConnectedEvent event) {
        if (!CONFIG.discord.mcVersionMismatchWarning) return;
        if (!Proxy.getInstance().isOn2b2t() || !Proxy.getInstance().isConnected()) return;
        var client = Proxy.getInstance().getClient();
        if (client == null) return;
        var clientProtocolVersion = client.getProtocolVersion();
        var playerProtocolVersion = event.session().getProtocolVersion();
        if (!clientProtocolVersion.equalTo(playerProtocolVersion)) {
            var desc = """
                 **Client MC Version**: %s
                 **ZenithProxy Client MC Version**: %s

                 It is recommended to use the same MC version as the ZenithProxy client.

                 Otherwise you may experience issues with 2b2t's anti-cheat, which changes its checks based on client MC version.

                 Or configure ZenithProxy's client ViaVersion (reconnect after changing):
                 `via zenithToServer version %s`
                 """.formatted(playerProtocolVersion.getName(), clientProtocolVersion.getName(), playerProtocolVersion.getName());
            if (CONFIG.client.viaversion.disableOn2b2t) {
                desc += "`via zenithToServer disableOn2b2t off`\n";
            }
            if (!CONFIG.client.viaversion.enabled) {
                desc += "`via zenithToServer on`\n";
            }
            var embed = Embed.builder()
                .title("MC Version Mismatch")
                .description(desc)
                .errorColor();
            var buttonId = "via-" + ThreadLocalRandom.current().nextInt(1000000);
            var button = Button.primary(buttonId, "Auto-Configure ViaVersion");
            Consumer<ButtonInteractionEvent> mapper = e -> {
                if (e.getComponentId().equals(buttonId)) {
                    CONFIG.client.viaversion.protocolVersion = playerProtocolVersion.getVersion();
                    CONFIG.client.viaversion.disableOn2b2t = false;
                    CONFIG.client.viaversion.enabled = true;
                    saveConfigAsync();
                    e.replyEmbeds(Embed.builder()
                            .title("ViaVersion Configured")
                            .description("Changes will take effect on next connect")
                            .addField("MC Version", playerProtocolVersion.getName())
                            .primaryColor()
                            .toJDAEmbed())
                        .complete();
                }
            };
            sendEmbedMessageWithButtons(embed, List.of(button), mapper, Duration.ofHours(1L));
        }
    }

    public void handleProxySpectatorConnectedEvent(SpectatorConnectedEvent event) {
        if (!CONFIG.discord.clientConnectionMessages) return;
        var embed = Embed.builder()
            .title(event.clientGameProfile().getName()+" is spectating "+CONFIG.authentication.username+"-Proxy")
            // .title("Spectator Connected")
            // .addField("Username", escape(event.clientGameProfile().getName()), false)
            // .addField("MC Version", event.session().getMCVersion(), false)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.clientGameProfile().getId()).toString())
            .primaryColor();
        if (CONFIG.discord.mentionOnSpectatorConnected) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleProxyClientDisconnectedEvent(PlayerDisconnectedEvent event) {
        if (!CONFIG.discord.clientConnectionMessages) return;

        //TODO: config setting to enable hiding connection msgs for friend-list/connection-list/other-list
        if (PLAYER_LISTS.getFriendsList().contains(event.clientGameProfile())
            && PLAYER_LISTS.getSpectatorWhitelist().contains(event.clientGameProfile())) return;

        var embed = Embed.builder()
            .title(
                (nonNull(event.clientGameProfile()) ? event.clientGameProfile().getName() : "null")+" disconnected from "+CONFIG.authentication.username+"-Proxy")
            // .title(CONFIG.authentication.username+"-Proxy disconnected")
            .errorColor();
        // if (nonNull(event.clientGameProfile())) {
        //     embed = embed.addField("Username", escape(event.clientGameProfile().getName()), false);
        // }
        // if (nonNull(event.reason())) {//TODO: config option
        //     embed = embed.addField("Reason", escape(event.reason()), false);
        // }
        if (CONFIG.discord.mentionOnClientDisconnected) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleVisualRangeEnterEvent(VisualRangeEnterEvent event) {
        if(!Proxy.getInstance().getActiveConnections().isEmpty()) return;
        var embedCreateSpec = Embed.builder()
            .title("Player In Visual Range of "+CONFIG.authentication.username)
            .color(event.isFriend() ? CONFIG.theme.success.color() : CONFIG.theme.error.color())
            .addField("Player Name", escape(event.playerEntry().getName()), true)
            .addField("Player UUID", ("[" + event.playerEntry().getProfileId() + "](https://namemc.com/profile/" + event.playerEntry().getProfileId() + ")"), true)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.playerEntry().getProfileId()).toString());

        if (CONFIG.discord.reportCoords) {
            embedCreateSpec.addField("Coordinates", "||["
                + (int) event.playerEntity().getX() + ", "
                + (int) event.playerEntity().getY() + ", "
                + (int) event.playerEntity().getZ()
                + "]||", false);
        }
        final String buttonId = "addFriend" + ThreadLocalRandom.current().nextInt(1000000);
        final List<Button> buttons = asList(Button.primary(buttonId, "Add Friend"));
        final Consumer<ButtonInteractionEvent> mapper = e -> {
            if (e.getComponentId().equals(buttonId)) {
                DISCORD_LOG.info("{} added friend: {} [{}]",
                    Optional.ofNullable(e.getInteraction().getMember())
                        .map(m -> m.getUser().getName())
                        .orElse("Unknown"),
                    event.playerEntry().getName(),
                    event.playerEntry().getProfileId());
                final boolean added = PLAYER_LISTS.getFriendsList().add(event.playerEntry().getName(), event.playerEntry().getProfileId());
                e.replyEmbeds(Embed.builder()
                        .title(added ? "Friend Added" : "Already on Friend List")
                        .successColor()
                        .addField("Player Name", escape(event.playerEntry().getName()), true)
                        .addField("Player UUID", ("[" + event.playerEntry().getProfileId() + "](https://namemc.com/profile/" + event.playerEntry().getProfileId() + ")"), true)
                        .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.playerEntry().getProfileId()).toString())
                        .toJDAEmbed())
                    .complete();
                saveConfigAsync();
            }
        };
        if (CONFIG.client.extra.visualRange.enterAlertMention)
            if (!event.isFriend())
                sendEmbedMessageWithButtons(notificationMention(), embedCreateSpec, buttons, mapper, Duration.ofHours(1));
            else
                sendEmbedMessage(embedCreateSpec);
        else
        if (!event.isFriend())
            sendEmbedMessageWithButtons(embedCreateSpec, buttons, mapper, Duration.ofHours(1));
        else
            sendEmbedMessage(embedCreateSpec);
    }

    public void handleVisualRangeLeaveEvent(final VisualRangeLeaveEvent event) {
        // Entity removals and the upstream disconnect arrive through different async paths.
        EXECUTOR.schedule(() -> sendVisualRangeLeaveEvent(event), 1, TimeUnit.SECONDS);
    }

    static boolean shouldNotifyVisualRangeLeave(VisualRangeLeaveEvent event) {
        var session = event.session();
        return session != null && session == Proxy.getInstance().getClient()
            && session.isConnected() && session.isOnline() && !session.isDisconnecting()
            && !session.isTerminalState() && Proxy.getInstance().getActiveConnections().isEmpty();
    }

    void sendVisualRangeLeaveEvent(final VisualRangeLeaveEvent event) {
        if (!shouldNotifyVisualRangeLeave(event)) return;
        var embedCreateSpec = Embed.builder()
            .title("Player Left Visual Range of "+CONFIG.authentication.username)
            .color(event.isFriend() ? CONFIG.theme.success.color() : CONFIG.theme.error.color())
            .addField("Player Name", escape(event.playerEntry().getName()), true)
            .addField("Player UUID", ("[" + event.playerEntity().getUuid() + "](https://namemc.com/profile/" + event.playerEntry().getProfileId() + ")"), true)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.playerEntity().getUuid()).toString());

        if (CONFIG.discord.reportCoords) {
            embedCreateSpec.addField("Coordinates", "||["
                + (int) event.playerEntity().getX() + ", "
                + (int) event.playerEntity().getY() + ", "
                + (int) event.playerEntity().getZ()
                + "]||", false);
        }
        sendEmbedMessage(embedCreateSpec);
    }

    public void handleVisualRangeLogoutEvent(final VisualRangeLogoutEvent event) {
        if(!Proxy.getInstance().getActiveConnections().isEmpty()) return;
        var embedCreateSpec = Embed.builder()
            .title("Player Logout In Visual Range")
            .color(event.isFriend() ? CONFIG.theme.success.color() : CONFIG.theme.error.color())
            .addField("Player Name", escape(event.playerEntry().getName()), true)
            .addField("Player UUID", ("[" + event.playerEntity().getUuid() + "](https://namemc.com/profile/" + event.playerEntry().getProfileId() + ")"), true)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.playerEntity().getUuid()).toString());

        if (CONFIG.discord.reportCoords) {
            embedCreateSpec.addField("Coordinates", "||["
                + (int) event.playerEntity().getX() + ", "
                + (int) event.playerEntity().getY() + ", "
                + (int) event.playerEntity().getZ()
                + "]||", false);
        }
        sendEmbedMessage(embedCreateSpec);
    }

    public void handleNonWhitelistedPlayerConnectedEvent(NonWhitelistedPlayerConnectedEvent event) {
        var embed = Embed.builder()
            .title("Non-Whitelisted Login Blocked")
            .errorColor();
        if (nonNull(event.remoteAddress()) && CONFIG.discord.showNonWhitelistLoginIP) {
            embed = embed.addField("IP", escape(event.remoteAddress().toString()), false);
        }
        if (nonNull(event.gameProfile()) && nonNull(event.gameProfile().getId()) && nonNull(event.gameProfile().getName())) {
            embed
                .addField("Username", escape(event.gameProfile().getName()), false)
                .addField("Player UUID", ("[" + event.gameProfile().getId().toString() + "](https://namemc.com/profile/" + event.gameProfile().getId().toString() + ")"), true)
                .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.gameProfile().getId()).toString());
            final String buttonId = "whitelist" + ThreadLocalRandom.current().nextInt(10000000);
            final List<Button> buttons = asList(Button.primary(buttonId, "Whitelist Player"));
            final Consumer<ButtonInteractionEvent> mapper = e -> {
                if (e.getComponentId().equals(buttonId)) {
                    if (validateButtonInteractionEventFromAccountOwner(e)) {
                        DISCORD_LOG.info("{} whitelisted {} [{}]",
                            Optional.ofNullable(e.getInteraction().getMember()).map(m -> m.getUser().getName()).orElse("Unknown"),
                            event.gameProfile().getName(),
                            event.gameProfile().getId().toString());
                        final boolean added = PLAYER_LISTS.getWhitelist().add(event.gameProfile().getName(), event.gameProfile().getId());
                        e.replyEmbeds(Embed.builder()
                            .title(added ? "Player Whitelisted" : "Already Whitelisted")
                            .successColor()
                            .addField("Player Name", escape(event.gameProfile().getName()), true)
                            .addField("Player UUID", ("[" + event.gameProfile().getId().toString() + "](https://namemc.com/profile/" + event.gameProfile().getId().toString() + ")"), true)
                            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.gameProfile().getId()).toString())
                            .toJDAEmbed()).complete();
                        saveConfigAsync();
                    } else {
                        DISCORD_LOG.error("{} attempted to whitelist {} [{}] but was not authorized to do so!",
                            Optional.ofNullable(e.getInteraction().getMember()).map(m -> m.getUser().getName()).orElse("Unknown"),
                            event.gameProfile().getName(),
                            event.gameProfile().getId().toString());
                        e.replyEmbeds(Embed.builder()
                            .title("Not Authorized!")
                            .errorColor()
                            .addField("Error",
                                "User: " + Optional.ofNullable(e.getInteraction().getMember()).map(m -> m.getUser().getName()).orElse("Unknown")
                                    + " is not authorized to execute this command! Contact the account owner", true)
                            .toJDAEmbed()).complete();
                    }
                }
            };
            sendEmbedMessageWithButtons(embed, buttons, mapper, Duration.ofHours(1L));
        } else { // shouldn't be possible if verifyUsers is enabled
            if (nonNull(event.gameProfile())) {
                embed
                    .addField("Username", escape(event.gameProfile().getName()), false);
            }
            if (CONFIG.discord.mentionOnNonWhitelistedClientConnected) {
                sendEmbedMessage(notificationMention(), embed);
            } else {
                sendEmbedMessage(embed);
            }
        }
    }

    public void handleBlacklistedPlayerConnectedEvent(BlacklistedPlayerConnectedEvent event) {
        var embed = Embed.builder()
            .title("Blacklisted Player Disconnected")
            .errorColor();
        if (nonNull(event.remoteAddress()) && CONFIG.discord.showNonWhitelistLoginIP) {
            embed = embed.addField("IP", escape(event.remoteAddress().toString()), false);
        }
        if (nonNull(event.gameProfile()) && nonNull(event.gameProfile().getId()) && nonNull(event.gameProfile().getName())) {
            embed
                .addField("Username", escape(event.gameProfile().getName()), false)
                .addField("Player UUID", ("[" + event.gameProfile().getId().toString() + "](https://namemc.com/profile/" + event.gameProfile().getId().toString() + ")"), true)
                .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.gameProfile().getId()).toString());
        }
        if (CONFIG.discord.mentionOnNonWhitelistedClientConnected) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleProxySpectatorDisconnectedEvent(SpectatorDisconnectedEvent event) {
        if (!CONFIG.discord.clientConnectionMessages) return;
        var embed = Embed.builder()
            .title("Spectator Disconnected")
            .errorColor();
        if (nonNull(event.clientGameProfile())) {
            embed = embed.addField("Username", escape(event.clientGameProfile().getName()), false);
        }
        if (CONFIG.discord.mentionOnSpectatorDisconnected) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleActiveHoursConnectEvent(ActiveHoursConnectEvent event) {
        int queueLength;
        if (Proxy.getInstance().isPrio()) {
            queueLength = Queue.getQueueStatus().prio();
        } else {
            queueLength = Queue.getQueueStatus().regular();
        }
        var embed = Embed.builder()
            .title("Active Hours Connect Triggered")
            .addField("ETA", Queue.getQueueEta(queueLength), false)
            .primaryColor();
        if (event.willWait())
            embed.addField("Info", "Waiting 1 minute to avoid 2b2t reconnect queue skip", false);
        sendEmbedMessage(embed);
    }

    public void handleDeathMessageChatEventKillMessage(DeathMessageChatEvent event) {
        if (!CONFIG.client.extra.killMessage) return;
        event.deathMessage().killer().ifPresent(killer -> {
            if (!killer.name().equals(CONFIG.authentication.username)) return;
            sendEmbedMessage(Embed.builder()
                .title(CONFIG.authentication.username + " killed " + event.deathMessage().victim())
                .primaryColor()
                .addField("Message", escape(event.message()), false)
                .thumbnail(Proxy.getInstance().getPlayerHeadURL(event.deathMessage().victim()).toString()));
        });
    }

    public void handleServerPlayerConnectedEventStalk(ServerPlayerConnectedEvent event) {
        if (!CONFIG.client.extra.stalk.enabled || !PLAYER_LISTS.getStalkList().contains(event.playerEntry().getProfile())) return;
        sendEmbedMessage(notificationMention(), Embed.builder()
            .title("Stalked Player Online!")
            .successColor()
            .addField("Player Name", event.playerEntry().getName(), true)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.playerEntry().getProfileId()).toString()));
    }

    public void handleServerPlayerDisconnectedEventStalk(ServerPlayerDisconnectedEvent event) {
        if (!CONFIG.client.extra.stalk.enabled || !PLAYER_LISTS.getStalkList().contains(event.playerEntry().getProfile())) return;
        sendEmbedMessage(notificationMention(), Embed.builder()
            .title("Stalked Player Offline!")
            .errorColor()
            .addField("Player Name", event.playerEntry().getName(), true)
            .thumbnail(Proxy.getInstance().getPlayerBodyURL(event.playerEntry().getProfileId()).toString()));
    }

    public void handleUpdateStartEvent(UpdateStartEvent event) {
        String verString = "Current Version: `" + escape(LAUNCH_CONFIG.version) + "`";
        var newVersion = event.newVersion();
        if (newVersion.isPresent()) verString += "\nNew Version: `" + escape(newVersion.get()) + "`";
        var embed = Embed.builder()
            .title("Updating and restarting...")
            .description(verString)
            .primaryColor();
        if (!LAUNCH_CONFIG.auto_update) {
            embed
                .title("Restarting...")
                .addField("Error", "`autoUpdate` must be enabled for new updates to apply");
        };
        sendEmbedMessage(embed);
    }

    public void handleRestartAnnouncement(String message) {
        restarts.countdown(message, restartNotificationsEnabled());
    }

    private static boolean restartNotificationsEnabled() {
        return CONFIG.discord.enable && CONFIG.discord.serverRestartNotifications;
    }

    public void handleProxyLoginFailedEvent(ClientLoginFailedEvent event) {
        var description = """
        [Help]
        Try waiting and connecting again.

        If that fails, log into the account with the vanilla MC launcher and join a server. Then try again with ZenithProxy.

        Another possible cause is your microsoft account needing to have a password (re)set. Usually only possible if you are using email codes to log in instead of passwords.
        """;
        if (event.exception() != null) {
            description = "Error: " + ChatUtil.constrainChatMessageSize(event.exception().getMessage(), true) + "\n\n" + description;
        }
        var embed = Embed.builder()
            .title("Login Failed")
            .description(description)
            .errorColor();
        if (CONFIG.discord.mentionRoleOnLoginFailed) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleStartConnectEvent(ClientStartConnectEvent event) {
        sendEmbedMessage(Embed.builder()
            .title("Connecting...")
            .inQueueColor());
    }

    public void handlePrioStatusUpdateEvent(PrioStatusUpdateEvent event) {
        if (!CONFIG.client.extra.prioStatusChangeMention) return;
        var embed = Embed.builder();
        if (event.prio()) {
            embed
                .title(CONFIG.authentication.username + " gained Prio Queue")
                .successColor();
        } else {
            embed
                .title(CONFIG.authentication.username + " lost Prio Queue")
                .errorColor();
        }
        if (CONFIG.discord.mentionRoleOnPrioUpdate) {
            sendEmbedMessage(notificationMention(), embed);
        } else {
            sendEmbedMessage(embed);
        }
    }

    public void handleAutoReconnectEvent(final AutoReconnectEvent event) {
        sendEmbedMessage(Embed.builder()
            .title("AutoReconnecting in " + event.delaySeconds() + "s")
            .inQueueColor());
    }

    public void handleMsaDeviceCodeLoginEvent(final MsaDeviceCodeLoginEvent event) {
        final var embed = Embed.builder()
            .title("Microsoft Device Code Login")
            .primaryColor()
            .description("Login Here: " + event.deviceCode().getDirectVerificationUri() + " \nCode: " + event.deviceCode().getUserCode());
        if (CONFIG.discord.mentionRoleOnDeviceCodeAuth)
            sendEmbedMessage(notificationMention(), embed);
        else
            sendEmbedMessage(embed);
    }

    public void handleUpdateAvailableEvent(final UpdateAvailableEvent event) {
        var embed = Embed.builder()
            .title("Update Available!")
            .primaryColor();
        event.getVersion().ifPresent(v -> embed
            .addField("Current", "`" + escape(LAUNCH_CONFIG.version) + "`", false)
            .addField("New", "`" + escape(v) + "`", false));
        embed.addField(
            "Info",
            "Update will be applied after the next disconnect.\nOr apply now: `update`",
            false);
        sendEmbedMessage(embed);
    }

    public void handleReplayStartedEvent(final ReplayStartedEvent event) {
        if (!CONFIG.client.extra.replayMod.notifyRecordingStartStop) return;
        sendEmbedMessage(Embed.builder()
            .title("Replay Recording Started")
            .primaryColor());
    }

    public void handleReplayStoppedEvent(final ReplayStoppedEvent event) {
        boolean notify = CONFIG.client.extra.replayMod.notifyRecordingStartStop;
        var embed = Embed.builder()
            .title(notify ? "Replay Recording Stopped" : "Replay Recording")
            .primaryColor();
        var replayFile = event.replayFile();
        if (replayFile != null && CONFIG.client.extra.replayMod.sendRecordingsToDiscord) {
            try (InputStream in = new BufferedInputStream(new FileInputStream(replayFile))) {
                // 20mb discord file attachment size limit
                long replaySizeMb = replayFile.length() / (1024 * 1024);
                if (replaySizeMb > 20) {
                    if (CONFIG.client.extra.replayMod.fileIOUploadIfTooLarge) {
                        DISCORD_LOG.info("Uploading large replay to file.io with size: {}", replayFile.length());
                        var notiEmbed = Embed.builder()
                            .title("Replay Recording Stopped")
                            .description("Replay file too large to upload directly to discord: " + replaySizeMb + "mb\nUpload to file.io in progress...")
                            .inQueueColor();
                        if (notify) sendEmbedMessage(notiEmbed);
                        var fileIOResponse = FileIOApi.INSTANCE.uploadFile(replayFile.getName(), in);
                        if (fileIOResponse.isEmpty() || !fileIOResponse.get().success()) {
                            embed.description("Failed uploading to file.io and replay too large to upload to discord: " + replaySizeMb + "mb");
                        } else {
                            embed.description("Download `" + replayFile.getName() + "`: " + fileIOResponse.get().link());
                        }
                    } else {
                        embed.description("Replay too large to upload to discord: " + replaySizeMb + "mb");
                    }
                } else {
                    embed.fileAttachment(new Embed.FileAttachment(replayFile.getName(), in.readAllBytes()));
                    if (!notify) embed.title(null);
                }
            } catch (final Exception e) {
                DISCORD_LOG.error("Failed to read replay file", e);
                embed.description("Error reading replay file: " + e.getMessage());
            }
        }
        if (notify || embed.fileAttachment() != null || embed.description() != null) sendEmbedMessage(embed);
    }

    public void handleTotemPopEvent(final PlayerTotemPopAlertEvent event) {
        var embed = Embed.builder()
            .title("Player Totem Popped")
            .addField("Totems Left", event.totemsRemaining(), false)
            .errorColor();
        if (CONFIG.client.extra.autoTotem.totemPopAlertMention)
            sendEmbedMessage(notificationMention(), embed);
        else
            sendEmbedMessage(embed);
    }

    public void handleNoTotemsEvent(final NoTotemsEvent event) {
        var embed = Embed.builder()
            .title("Player Out of Totems")
            .errorColor();
        if (CONFIG.client.extra.autoTotem.noTotemsAlertMention)
            sendEmbedMessage(notificationMention(), embed);
        else
            sendEmbedMessage(embed);
    }

    public void handlePluginLoadFailure(PluginLoadFailureEvent event) {
        String id = event.id() != null ? event.id() : "?";
        var embed = Embed.builder()
            .title("Plugin Load Failure")
            .errorColor()
            .description("Error: " + escape(event.message()))
            .addField("Plugin ID", escape(id), false)
            .addField("Plugin Jar", escape(event.jarPath().getFileName().toString()), false);
        sendEmbedMessage(embed);
    }

    /**
     * Convenience proxy methods
     */
    public void sendEmbedMessage(Embed embed) {
        DISCORD.sendEmbedMessage(embed);
        EVENT_BUS.postAsync(new NotificationSentEvent(embed, null));
    }
    public void sendEmbedMessage(String message, Embed embed) {
        DISCORD.sendEmbedMessage(message, embed);
        EVENT_BUS.postAsync(new NotificationSentEvent(embed, message));
    }
    public void sendMessage(final String message) {
        DISCORD.sendMessage(message);
        EVENT_BUS.postAsync(new NotificationSentEvent(null, message));
    }
    public void sendEmbedMessageWithButtons(String message, Embed embed, List<Button> buttons, Consumer<ButtonInteractionEvent> mapper, Duration timeout) {
        DISCORD.sendEmbedMessageWithButtons(message, embed, buttons, mapper, timeout);
        EVENT_BUS.postAsync(new NotificationSentEvent(embed, message));
    }
    public void sendEmbedMessageWithButtons(Embed embed, List<Button> buttons, Consumer<ButtonInteractionEvent> mapper, Duration timeout) {
        DISCORD.sendEmbedMessageWithButtons(embed, buttons, mapper, timeout);
        EVENT_BUS.postAsync(new NotificationSentEvent(embed, null));
    }
    public void updatePresence(final OnlineStatus onlineStatus, final Activity activity) {
        DISCORD.setPresence(onlineStatus, activity);
    }
    public void updatePresence() {
        DISCORD.tickPresence();
    }
}
