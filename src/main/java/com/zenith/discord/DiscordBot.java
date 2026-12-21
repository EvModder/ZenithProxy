package com.zenith.discord;

import com.github.rfresh2.SimpleEventBus;
import com.zenith.Proxy;
import com.zenith.command.api.CommandContext;
import com.zenith.command.api.CommandOutputHelper;
import com.zenith.command.api.DiscordCommandContext;
import com.zenith.event.discord.DiscordMainChannelCommandReceivedEvent;
import com.zenith.event.discord.DiscordRelayChannelMessageReceivedEvent;
import com.zenith.event.discord.MainChannelMessageSentEvent;
import com.zenith.feature.autoupdater.AutoUpdater;
import com.zenith.feature.queue.Queue;
import com.zenith.module.impl.AutoReconnect;
import com.zenith.util.MentionUtil;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.OnlineStatus;
import net.dv8tion.jda.api.components.ActionComponent;
import net.dv8tion.jda.api.components.actionrow.ActionRow;
import net.dv8tion.jda.api.components.buttons.Button;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.ISnowflake;
import net.dv8tion.jda.api.entities.Icon;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.events.StatusChangeEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.*;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.exceptions.PermissionException;
import net.dv8tion.jda.api.hooks.SimpleEventBusListener;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.requests.RestConfig;
import net.dv8tion.jda.api.utils.FileUpload;
import net.dv8tion.jda.api.utils.ShutdownException;
import net.dv8tion.jda.api.utils.messages.MessageCreateBuilder;
import net.dv8tion.jda.api.utils.messages.MessageCreateData;
import net.dv8tion.jda.internal.utils.ShutdownReason;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.*;
import static java.util.Arrays.asList;

@Accessors(fluent = true)
public class DiscordBot {
    private TextChannel mainChannel; // Null if not running
    private TextChannel relayChannel; // Null if not running or relay disabled
    private ScheduledFuture<?> presenceUpdateFuture;
    private @Nullable SharedStatusMessage statusMessage;
    private final AtomicReference<JDA> descriptionUpdatePending = new AtomicReference<>();
    private static final DateTimeFormatter DESCRIPTION_TIME =
        DateTimeFormatter.ofPattern("MMM d HH:mm 'UTC'", Locale.ENGLISH).withZone(ZoneOffset.UTC);
    private static final long DESCRIPTION_QUEUE_REFRESH_MS = TimeUnit.MINUTES.toMillis(10);
    private static final long DESCRIPTION_DEADLINE_MS = TimeUnit.SECONDS.toMillis(10);
    private volatile long descriptionWriteTime;
    @Getter private volatile JDA jda; // Null if not running
    @Getter private final SimpleEventBus jdaEventBus = new SimpleEventBus();
    public Optional<Instant> lastRelayMessage = Optional.empty();

    public DiscordBot() {
        jdaEventBus.subscribe(
            this,
            of(MessageReceivedEvent.class, this::onMessageReceived),
            of(SessionRecreateEvent.class, e -> DISCORD_LOG.info("Session recreated")),
            of(SessionResumeEvent.class, e -> DISCORD_LOG.info("Session resumed")),
            of(ReadyEvent.class, e -> DISCORD_LOG.info("JDA ready")),
            of(SessionDisconnectEvent.class, e -> DISCORD_LOG.info("Session disconnected")),
            of(SessionInvalidateEvent.class, e -> DISCORD_LOG.info("Session invalidated")),
            of(StatusChangeEvent.class, e -> DISCORD_LOG.debug("JDA Status: {}", e.getNewStatus()))
        );
        EVENT_BUS.subscribe(
            this,
            of(DiscordMainChannelCommandReceivedEvent.class, this::executeDiscordCommand)
        );
    }

    public synchronized void start() {
        if (isRunning()) return;
        stopStatusMessage();
        try {
            initializeJda();
        } catch (Throwable e) {
            if (this.jda != null) {
                jda.shutdownNow();
            }
            this.mainChannel = null;
            this.relayChannel = null;
            jda = null;
            throw e;
        }

        if (CONFIG.discord.isUpdating) {
            handleProxyUpdateComplete();
        }
        this.presenceUpdateFuture = EXECUTOR.scheduleWithFixedDelay(
            this::tickPresence, 0L,
            51L, // discord rate limit
            TimeUnit.SECONDS);
        if (!CONFIG.discord.statusChannelId.isBlank() && !CONFIG.discord.statusMessageId.isBlank()) {
            statusMessage = new SharedStatusMessage(mainChannel.getGuild(), CONFIG.discord.statusChannelId,
                CONFIG.discord.statusMessageId);
        }
    }

    private void stopStatusMessage() {
        if (statusMessage != null) {
            statusMessage.close();
            statusMessage = null;
        }
    }

    public synchronized void stop(boolean clearQueue) {
        stopStatusMessage();
        if (!isRunning()) return;
        if (presenceUpdateFuture != null) presenceUpdateFuture.cancel(true);
        try {
            if (clearQueue) {
                jda.shutdownNow();
            } else {
                jda.shutdown();
            }
            jda.awaitShutdown(Duration.ofSeconds(20));
        } catch (final Exception e) {
            DISCORD_LOG.warn("Exception during JDA shutdown", e);
        }
    }

    public boolean isRunning() {
        var status = getJdaStatus();
        return status != JDA.Status.SHUTDOWN && status != JDA.Status.FAILED_TO_LOGIN;
    }

    public JDA.Status getJdaStatus() {
        var jda = this.jda;
        if (jda == null) return JDA.Status.SHUTDOWN;
        return jda.getStatus();
    }

    /** The relay posts to the main channel unless a separate relay channel is set. */
    public static String relayChannelId() {
        return CONFIG.discord.chatRelay.channelId.isEmpty() ? CONFIG.discord.channelId : CONFIG.discord.chatRelay.channelId;
    }

    private void initializeJda() {
        if (CONFIG.discord.channelId.isEmpty()) throw new RuntimeException("Discord bot is enabled but channel id is not set");
        if (CONFIG.discord.accountOwnerRoleId.isEmpty()) throw new RuntimeException("Discord account owner role id is not set");
        try {
            Long.parseUnsignedLong(CONFIG.discord.accountOwnerRoleId);
        } catch (final Exception e) {
            throw new RuntimeException("Invalid account owner role ID set: " + CONFIG.discord.accountOwnerRoleId);
        }

        JDABuilder builder = JDABuilder.createLight(
                CONFIG.discord.token,
                asList(GatewayIntent.MESSAGE_CONTENT, GatewayIntent.GUILD_MESSAGES))
            .setRestConfig(new RestConfig().setMaxQueuedRequestsPerBucket(CONFIG.discord.maxQueuedRequestsPerBucket))
            .addEventListeners(new SimpleEventBusListener(jdaEventBus));
        this.jda = builder.build();
        try {
            jda.awaitReady();
        } catch (ShutdownException e) {
            if (e.getShutdownReason() == ShutdownReason.DISALLOWED_INTENTS) {
                throw new RuntimeException("You must enable MESSAGE CONTENT INTENT on the Discord developer website: https://wiki.2b2t.vc/_assets/img/discord-setup/DiscordSetup2.png");
            }
            throw e;
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
        this.mainChannel = Objects.requireNonNull(
            jda.getChannelById(TextChannel.class, CONFIG.discord.channelId),
            "Discord channel not found with ID: " + CONFIG.discord.channelId);
        if (CONFIG.discord.chatRelay.enable) {
            this.relayChannel = Objects.requireNonNull(
                jda.getChannelById(TextChannel.class, relayChannelId()),
                "Discord relay channel not found with ID: " + relayChannelId());
        }
    }

    static boolean isRelayInput(final String channelId, final boolean prefixed, final boolean replyToRelayedChat) {
        if (!CONFIG.discord.chatRelay.enable || !channelId.equals(relayChannelId())) return false;
        // A relay channel shared with the main channel takes only replies to relayed chat (sent back as whispers);
        // everything else, prefixed replies included, is handled as a command.
        return !channelId.equals(CONFIG.discord.channelId) || (replyToRelayedChat && !prefixed);
    }

    private boolean isReplyToRelayedChat(final Message message) {
        final Message referenced = message.getReferencedMessage();
        return referenced != null
            && referenced.getAuthor().getIdLong() == jda.getSelfUser().getIdLong()
            && !referenced.getEmbeds().isEmpty()
            && ChatRelayEventListener.isReplyableRelayColor(referenced.getEmbeds().getFirst().getColor());
    }

    private void onMessageReceived(MessageReceivedEvent event) {
        var author = event.getAuthor();
        if (author.getId().equals(jda.getSelfUser().getId())) return;
        if (author.isBot()) {
            if (event.isWebhookMessage()) {
                if (CONFIG.discord.ignoreWebhooks) {
                    return;
                }
            } else if (CONFIG.discord.ignoreOtherBots) {
                return;
            }
        }
        final String channelId = event.getMessage().getChannelId();
        final String message = event.getMessage().getContentRaw();
        final boolean prefixed = message.startsWith(CONFIG.discord.prefix);
        final boolean replyToRelayedChat = isReplyToRelayedChat(event.getMessage());
        if (isRelayInput(channelId, prefixed, replyToRelayedChat)) {
            EVENT_BUS.postAsync(new DiscordRelayChannelMessageReceivedEvent(event));
            return;
        }
        if (!channelId.equals(CONFIG.discord.channelId)) return;
        if (!prefixed) return;
        EVENT_BUS.postAsync(new DiscordMainChannelCommandReceivedEvent(event));
    }

    private void executeDiscordCommand(final DiscordMainChannelCommandReceivedEvent event) {
        try {
            var jdaEvent = event.event();
            var author = event.event().getAuthor();
            var inputMessage = event.message().substring(CONFIG.discord.prefix.length());
            DISCORD_LOG.info("{} ({}) executed discord command: {}", author.getName(), author.getId(), inputMessage);
            final CommandContext context = DiscordCommandContext.create(inputMessage, jdaEvent);
            COMMAND.execute(context);
            final MessageCreateData request = commandEmbedOutputToMessage(context);
            if (request != null) {
                mainChannel.sendMessage(request).queue();
                CommandOutputHelper.logEmbedOutputToTerminal(context.getEmbed());
            }
            if (!context.getMultiLineOutput().isEmpty()) {
                for (final String line : context.getMultiLineOutput()) {
                    mainChannel.sendMessage(line).queue();
                }
                CommandOutputHelper.logMultiLineOutputToTerminal(context.getMultiLineOutput());
            }
        } catch (final Exception e) {
            DISCORD_LOG.error("Failed processing discord command: {}", event.message(), e);
        }
    }

    private MessageCreateData commandEmbedOutputToMessage(final CommandContext context) {
        var embed = context.getEmbed();
        if (embed.title() == null) return null;
        var msgBuilder = new MessageCreateBuilder()
            .addEmbeds(embed.toJDAEmbed());
        if (embed.fileAttachment() != null) {
            msgBuilder.addFiles(FileUpload.fromData(new ByteArrayInputStream(embed.fileAttachment.data()), embed.fileAttachment.name()));
        }
        return msgBuilder
            .build();
    }

    public static String mentionAccountOwner() {
        return mentionRole(CONFIG.discord.accountOwnerRoleId);
    }

    public static String mentionRole(final String roleId) {
        try {
            return MentionUtil.forRole(roleId);
        } catch (final NumberFormatException e) {
            DISCORD_LOG.error("Unable to generate mention for role ID: {}", roleId, e);
            return "";
        }
    }

    public void setBotNickname(final String nick) {
        if (!isRunning()) return;
        try {
            if (nick.equals(mainChannel.getGuild().getSelfMember().getNickname())) return;
            mainChannel.getGuild().getSelfMember().modifyNickname(nick).complete();
        } catch (PermissionException e) {
            DISCORD_LOG.warn("Failed updating bot's nickname. Check that the bot has correct permissions: {}", e.getMessage());
            DISCORD_LOG.debug("Failed updating bot's nickname. Check that the bot has correct permissions", e);
        } catch (final Exception e) {
            DISCORD_LOG.warn("Failed updating bot's nickname: {}", e.getMessage());
            DISCORD_LOG.debug("Failed updating bot's nickname", e);
        }
    }

    public void setBotDescription(String description) {
        var client = jda;
        if (!CONFIG.discord.manageDescription || client == null || !isRunning() || client.getStatus() == JDA.Status.SHUTTING_DOWN) return;
        try {
            client.getApplicationManager().setDescription(description).queue(null, e -> {
                DISCORD_LOG.warn("Failed updating bot's description: {}", e.getMessage());
                DISCORD_LOG.debug("Failed updating bot's description", e);
            });
        } catch (final Exception e) {
            DISCORD_LOG.warn("Failed updating bot's description: {}", e.getMessage());
            DISCORD_LOG.debug("Failed updating bot's description", e);
        }
    }

    private void handleProxyUpdateComplete() {
        CONFIG.discord.isUpdating = false;
        saveConfigAsync();
        var embed = Embed.builder()
            .title("Update complete!")
            .description("Current Version: `" + escape(LAUNCH_CONFIG.version) + "`")
            .successColor();
        if (!LAUNCH_CONFIG.auto_update) {
            embed
                .title("Restart complete!");
        }
        sendEmbedMessage(embed);
    }

    public static String escape(String message) {
        return message.replace("_", "\\_").replace("*", "\\*").replace("`", "\\`");
    }

    public static String unescape(String message) {
        return message.replace("\\_", "_").replace("\\*", "*").replace("\\`", "`");
    }

    void tickPresence() {
        if (!isRunning()) return;
        if (!CONFIG.discord.managePresence) return;
        try {
            if (LAUNCH_CONFIG.auto_update) {
                final AutoUpdater autoUpdater = Proxy.getInstance().getAutoUpdater();
                if (autoUpdater.getUpdateAvailable() && ThreadLocalRandom.current().nextDouble() < 0.25) {
                    setPresence(
                        Proxy.getInstance().isConnected()
                            ? Proxy.getInstance().isInQueue() || MODULE.get(AutoReconnect.class).autoReconnectIsInProgress()
                                ? OnlineStatus.IDLE
                                : OnlineStatus.ONLINE
                            : OnlineStatus.DO_NOT_DISTURB,
                        Activity.customStatus("Update Available" + autoUpdater.getNewVersion().map(v -> ": " + v).orElse(""))
                    );
                }
            }
            if (MODULE.get(AutoReconnect.class).autoReconnectIsInProgress()) {
                setPresence(OnlineStatus.IDLE, Activity.customStatus("AutoReconnecting..."));
                return;
            }
            if (Proxy.getInstance().isInQueue()) {
                setPresence(OnlineStatus.IDLE, Activity.customStatus(Queue.queuePositionStr()));
            } else if (Proxy.getInstance().isConnected()) {
                setPresence(
                    OnlineStatus.ONLINE,
                    Activity.customStatus((Proxy.getInstance().isOn2b2t() ? "2b2t" : CONFIG.client.server.address)
                                              + " [" + Proxy.getInstance().getOnlineTimeString() + "]"));
            } else {
                setPresence(OnlineStatus.DO_NOT_DISTURB, Activity.customStatus("Disconnected"));
            }
            updateBotDescription(descriptionStatus());
        } catch (final Throwable e) {
            DISCORD_LOG.error("Failed updating discord presence. Check that the bot has correct permissions: {}", e.getMessage());
            DISCORD_LOG.debug("Failed updating discord presence. Check that the bot has correct permissions.", e);
        }
    }

    public synchronized void setManagePresence(boolean enabled) {
        CONFIG.discord.managePresence = enabled;
        if (!enabled && isRunning()) jda.getPresence().setPresence(OnlineStatus.ONLINE, null);
    }

    public synchronized void setPresence(final OnlineStatus onlineStatus, final Activity activity) {
        if (!CONFIG.discord.managePresence || !isRunning()) return;
        jda.getPresence().setPresence(onlineStatus, activity);
    }

    public static boolean validateButtonInteractionEventFromAccountOwner(final ButtonInteractionEvent event) {
        return Optional.ofNullable(event.getInteraction().getMember())
            .map(m -> m.getRoles().stream()
                .map(ISnowflake::getId)
                .anyMatch(roleId -> roleId.equals(CONFIG.discord.accountOwnerRoleId)))
            .orElse(false);
    }

    public void updateBotNickname() {
        if (CONFIG.discord.manageNickname)
            DISCORD.setBotNickname(CONFIG.authentication.username + " | ZenithProxy");
    }

    /**
     * This account's status in the shared bot description, or null while a state is too new to be worth an edit.
     * Discord allows the whole bot only a few description edits per five minutes, so the text has no running
     * timers and changes only with the state.
     */
    static @Nullable String descriptionStatus() {
        var proxy = Proxy.getInstance();
        if (proxy.isInQueue()) {
            int position = proxy.getQueuePosition();
            if (position == 0) return null; // not reported yet
            var queue = Queue.getQueueStatus();
            return "Queue " + position + " / " + (proxy.isPrio() ? queue.prio() : queue.regular())
                + ", ETA " + DESCRIPTION_TIME.format(Instant.now().plusSeconds(Queue.getQueueWait(position)));
        }
        if (proxy.isConnected()) {
            return (proxy.isOn2b2t() ? "2b2t" : CONFIG.client.server.address) + " since "
                + DESCRIPTION_TIME.format(Instant.now().minusSeconds(proxy.getOnlineTimeSecondsWithQueueSkip()));
        }
        // Restarts and reconnects leave this state within a minute.
        return Duration.between(proxy.getDisconnectTime(), Instant.now()).toSeconds() < 60 ? null : "Disconnected";
    }

    /**
     * Returns the shared description with this account's line set to status (removed when status is null),
     * or null when no edit is needed. Accounts are listed by full name, since name prefixes can collide.
     */
    static @Nullable String mergeDescription(String oldDesc, String name, @Nullable String status, boolean refreshQueue, boolean clearOthers) {
        String lineStart = "  " + name + " ";
        int idx = oldDesc.indexOf('\n');
        String[] lines = idx == -1 || clearOthers ? new String[0] : oldDesc.substring(idx + 1).split("\\n");
        var builder = new StringBuilder("**Online**:");
        boolean added = status == null;
        for (String line : lines) {
            if (line.startsWith(lineStart)) {
                if (!added) {
                    // Queue positions move constantly; refreshQueue spaces those edits out.
                    if (!refreshQueue && status.startsWith("Queue ") && line.startsWith(lineStart + "Queue ")) return null;
                    builder.append('\n').append(lineStart).append(status);
                    added = true;
                }
                continue;
            }
            // Insert into correct alphabetical position
            if (!added && line.compareTo(lineStart) > 0) {
                builder.append('\n').append(lineStart).append(status);
                added = true;
            }
            builder.append('\n').append(line);
        }
        if (!added) builder.append('\n').append(lineStart).append(status);
        String description = builder.toString();
        return description.equals(oldDesc) ? null : description;
    }

    void updateBotDescription(@Nullable String status) {
        // Discord rate limits must not block game events or accumulate periodic description updates.
        var client = jda;
        if (status == null || !CONFIG.discord.manageDescription || client == null || !isRunning()
            || client.getStatus() == JDA.Status.SHUTTING_DOWN) return;
        var pendingClient = descriptionUpdatePending.get();
        if (jda == client && pendingClient != client && descriptionUpdatePending.compareAndSet(pendingClient, client)) {
            try {
                client.retrieveApplicationInfo().submit().thenCompose(info -> {
                    if (jda != client || !isRunning() || client.getStatus() == JDA.Status.SHUTTING_DOWN
                        || !CONFIG.discord.manageDescription)
                        return CompletableFuture.<Void>completedFuture(null);
                    String oldDesc = info.getDescription();
                    long now = System.currentTimeMillis();
                    // Stopped accounts take themselves off the list; this clears the ones that crashed,
                    // about once a day across all proxies.
                    long names = oldDesc.chars().filter(c -> c == '\n').count();
                    boolean clearOthers = names > 0 && ThreadLocalRandom.current().nextLong(1700 * names) == 0;
                    String description = mergeDescription(oldDesc, CONFIG.authentication.username, status,
                        now - descriptionWriteTime >= DESCRIPTION_QUEUE_REFRESH_MS, clearOthers);
                    if (description == null) return CompletableFuture.<Void>completedFuture(null);
                    // A rate-limited edit is dropped: landing minutes later, it would put back other accounts' old lines.
                    return client.getApplicationManager().setDescription(description)
                        .deadline(now + DESCRIPTION_DEADLINE_MS).submit()
                        .thenRun(() -> descriptionWriteTime = now);
                }).whenComplete((ignored, e) -> {
                    descriptionUpdatePending.compareAndSet(client, null);
                    if (e != null && jda == client && isRunning()) {
                        var cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
                        if (!(cause instanceof TimeoutException))
                            DISCORD_LOG.warn("Failed updating bot's description: {}", cause.getMessage());
                        DISCORD_LOG.debug("Failed updating bot's description", e);
                    }
                });
            } catch (final Exception e) {
                descriptionUpdatePending.compareAndSet(client, null);
                DISCORD_LOG.warn("Failed updating bot's description: {}", e.getMessage());
                DISCORD_LOG.debug("Failed updating bot's description", e);
            }
        }
    }

    /** Takes this account off the shared description on shutdown, so a stopped proxy is not listed as online. */
    public void removeBotDescriptionLine() {
        var client = jda;
        if (!CONFIG.discord.manageDescription || client == null || !isRunning()) return;
        if (presenceUpdateFuture != null) presenceUpdateFuture.cancel(false);
        try {
            // Bounded waits: a rate-limited edit must not hold up the shutdown.
            String description = mergeDescription(
                client.retrieveApplicationInfo().submit().get(2, TimeUnit.SECONDS).getDescription(),
                CONFIG.authentication.username, null, true, false);
            if (description != null)
                client.getApplicationManager().setDescription(description).submit().get(2, TimeUnit.SECONDS);
        } catch (final Exception e) {
            DISCORD_LOG.debug("Failed removing this account from the bot's description", e);
        }
    }

    public void updateBotInfo() {
        updateBotNickname();
        updateBotDescription(descriptionStatus());
    }

    public void updateBotAvatar() {
        if (CONFIG.discord.manageProfileImage)
            DISCORD.setProfileImage(Proxy.getInstance().getServerIcon());
    }

    public void setProfileImage(final byte[] imageBytes) {
        if (!isRunning()) return;
        try {
            jda.getSelfUser().getManager().setAvatar(Icon.from(imageBytes)).complete();
        } catch (ErrorResponseException e) {
            if (e.getErrorResponse() == ErrorResponse.INVALID_FORM_BODY) {
                DISCORD_LOG.debug("Rate limited while updating discord profile image.", e);
                return;
            }
            DISCORD_LOG.warn("Failed updating discord profile image: {}", e.getMessage());
            DISCORD_LOG.debug("Failed updating discord profile image", e);
        } catch (final Exception e) {
            DISCORD_LOG.warn("Failed updating discord profile image: {}", e.getMessage());
            DISCORD_LOG.debug("Failed updating discord profile image", e);
        }
    }

    public void defaultEmbedDecoration(Embed embed) {
        addAccountFooter(embed, CONFIG.authentication.username);
        //TODO: add config option for this
        // if (embed.timestamp() == null) embed.timestamp(Instant.now());
    }

    static void addAccountFooter(Embed embed, String account) {
        if (account == null || account.isBlank()) return;
        // The title or author line already identifies the account
        var accountName = Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(account) + "(?![A-Za-z0-9_])", Pattern.CASE_INSENSITIVE);
        if (embed.title() != null && accountName.matcher(embed.title()).find()) return;
        if (embed.author() != null && accountName.matcher(embed.author().name()).find()) return;
        var label = "Account: " + account;
        var footer = embed.footer();
        if (footer != null && (footer.text().equals(label) || footer.text().startsWith(label + " | "))) return;
        // Relay embeds use a zero-width space as footer text so the footer can carry an icon.
        embed.footer(footer == null || footer.text().replace("\u200b", "").isBlank() ? label : label + " | " + footer.text(),
            footer == null ? null : footer.iconUrl());
    }

    public void sendEmbedMessageTo(TextChannel channel, @Nullable String message, Embed embed) {
        defaultEmbedDecoration(embed);
        if (isRunning()) {
            try {
                channel.sendMessage(notificationMessage(message, embed)).queue();
            } catch (final Exception e) {
                DISCORD_LOG.error("Failed sending embed message", e);
            }
        }
        if (message != null) TERMINAL_LOG.info(message);
    }

    public void sendEmbedMessage(Embed embed) {
        sendEmbedMessage(null, embed);
    }

    CompletableFuture<?> sendServerRestartNotification(@Nullable String message, Embed embed) {
        var channel = mainChannel;
        if (!isRunning() || channel == null) return CompletableFuture.failedFuture(new IllegalStateException("Discord is offline"));
        // This is server-wide, so intentionally bypass per-account embed decoration.
        return channel.sendMessage(notificationMessage(message, embed)).timeout(30, TimeUnit.SECONDS).submit()
            .thenAccept(sent -> {
                try {
                    CommandOutputHelper.logEmbedOutputToTerminal(embed);
                    EVENT_BUS.postAsync(new MainChannelMessageSentEvent(embed, message));
                } catch (Exception e) {
                    DISCORD_LOG.warn("Restart notice delivered, but local logging failed", e);
                }
            });
    }

    static MessageCreateData notificationMessage(@Nullable String message, Embed embed) {
        var builder = new MessageCreateBuilder().setContent(message);
        // A titleless attachment is intentionally sent without a redundant notification embed.
        if (embed.title() != null || embed.fileAttachment() == null || embed.description() != null || !embed.fields().isEmpty()) {
            builder.addEmbeds(embed.toJDAEmbed());
        }
        if (embed.fileAttachment() != null) {
            builder.addFiles(FileUpload.fromData(embed.fileAttachment().data(), embed.fileAttachment().name()));
        }
        return builder.build();
    }

    public void sendEmbedMessage(@Nullable String message, Embed embed) {
        sendEmbedMessageTo(mainChannel, message, embed);
        CommandOutputHelper.logEmbedOutputToTerminal(embed);
        EVENT_BUS.postAsync(new MainChannelMessageSentEvent(embed, message));
    }

    public void sendRelayEmbedMessage(Embed embed) {
        sendRelayEmbedMessage(null, embed);
    }

    public void sendRelayEmbedMessage(@Nullable String message, Embed embed) {
        if (!CONFIG.discord.chatRelay.enable) return;
        sendEmbedMessageTo(relayChannel, message, embed);
    }

    public void sendMessageTo(TextChannel channel, String message) {
        if (isRunning()) {
            try {
                channel.sendMessage(
                    new MessageCreateBuilder()
                        .setContent(message)
                        .build())
                    .queue();
            } catch (Exception e) {
                DISCORD_LOG.error("Failed sending message: {}", e.getMessage());
            }
        }
    }

    public void sendMessage(final String message) {
        sendMessageTo(mainChannel, message);
        TERMINAL_LOG.info(message);
        EVENT_BUS.postAsync(new MainChannelMessageSentEvent(null, message));
    }

    public void sendRelayMessage(final String message) {
        if (!CONFIG.discord.chatRelay.enable) return;
        sendMessageTo(relayChannel, message);
    }

    public void sendEmbedMessageWithButtonsTo(TextChannel channel, @Nullable String message, Embed embed, List<Button> buttons, Consumer<ButtonInteractionEvent> eventConsumer, Duration timeout) {
        defaultEmbedDecoration(embed);
        if (isRunning()) {
            try {
                var buttonIds = buttons.stream().map(ActionComponent::getCustomId).collect(Collectors.toSet());
                channel.sendMessage(
                        new MessageCreateBuilder()
                            .setEmbeds(embed.toJDAEmbed())
                            .setContent(message)
                            .addComponents(ActionRow.of(buttons))
                            .build())
                    .queue(sent -> {
                        long channelId = sent.getChannelIdLong();
                        long messageId = sent.getIdLong();
                        sent.getJDA().listenOnce(ButtonInteractionEvent.class)
                            .filter(e -> e.getChannelIdLong() == channelId && e.getMessageIdLong() == messageId
                                && buttonIds.contains(e.getComponentId()))
                            .timeout(timeout)
                            .subscribe(eventConsumer);
                    });
            } catch (final Exception e) {
                DISCORD_LOG.error("Failed sending embed message with buttons to discord", e);
            }
        }
    }

    public void sendEmbedMessageWithButtons(@Nullable String message, Embed embed, List<Button> buttons, Consumer<ButtonInteractionEvent> eventConsumer, Duration timeout) {
        sendEmbedMessageWithButtonsTo(mainChannel, message, embed, buttons, eventConsumer, timeout);
        TERMINAL_LOG.info(message);
        CommandOutputHelper.logEmbedOutputToTerminal(embed);
        EVENT_BUS.postAsync(new MainChannelMessageSentEvent(embed, message));
    }

    public void sendEmbedMessageWithButtons(Embed embed, List<Button> buttons, Consumer<ButtonInteractionEvent> mapper, Duration timeout) {
        sendEmbedMessageWithButtons(null, embed, buttons, mapper, timeout);
    }
}
