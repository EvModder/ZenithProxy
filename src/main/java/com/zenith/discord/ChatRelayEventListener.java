package com.zenith.discord;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.zenith.Proxy;
import com.zenith.event.chat.DeathMessageChatEvent;
import com.zenith.event.chat.PublicChatEvent;
import com.zenith.event.chat.SystemChatEvent;
import com.zenith.event.chat.WhisperChatEvent;
import com.zenith.event.discord.DiscordRelayChannelMessageReceivedEvent;
import com.zenith.event.message.PrivateMessageSendEvent;
import com.zenith.event.server.ServerPlayerConnectedEvent;
import com.zenith.event.server.ServerPlayerDisconnectedEvent;
import com.zenith.feature.deathmessages.DeathMessageParseResult;
import com.zenith.feature.deathmessages.KillerType;
import com.zenith.util.ChatUtil;
import com.zenith.util.ComponentSerializer;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.utils.Color;
import org.geysermc.mcprotocollib.protocol.data.game.PlayerListEntry;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static com.github.rfresh2.EventConsumer.of;
import static com.zenith.Globals.*;
import static com.zenith.discord.DiscordBot.escape;
import static com.zenith.discord.NotificationEventListener.notificationMention;
import static java.util.Objects.isNull;

public class ChatRelayEventListener {
    public static final ChatRelayEventListener INSTANCE = new ChatRelayEventListener();

    public void subscribeEvents() {
        EVENT_BUS.subscribe(
            this,
            of(DiscordRelayChannelMessageReceivedEvent.class, this::handleRelayInputMessage),
            of(WhisperChatEvent.class, this::handleWhisperChatEvent),
            of(SystemChatEvent.class, this::handleSystemChatEvent),
            of(PublicChatEvent.class, this::handlePublicChatEvent),
            of(PrivateMessageSendEvent.class, this::handlePrivateMessageSendEvent),
            of(DeathMessageChatEvent.class, this::handleDeathMessageChatEvent),
            of(ServerPlayerConnectedEvent.class, this::handleServerPlayerConnectedEvent),
            of(ServerPlayerDisconnectedEvent.class, this::handleServerPlayerDisconnectedEvent)
        );
    }

    // A whisper sent for a Discord reply, waiting for the server to echo it
    record PendingReply(String target, String text, Message discordMessage) { }
    private final Queue<PendingReply> pendingReplies = new ConcurrentLinkedQueue<>();
    private static final long REPLY_ECHO_TIMEOUT_SECONDS = 5;
    private static final String REPLY_DELIVERED = "\u2705", REPLY_NOT_ECHOED = "\u26A0\uFE0F";

    // The echo may be cut short where the server truncated the whisper.
    static boolean isEchoOf(final String target, final String text, final String echoTarget, final String echoText) {
        final String echoed = echoText.strip();
        return target.equalsIgnoreCase(echoTarget) && !echoed.isEmpty() && text.strip().startsWith(echoed);
    }

    private static void react(final Message message, final String emoji) {
        message.addReaction(Emoji.fromUnicode(emoji)).queue(null,
            e -> DISCORD_LOG.warn("Failed reacting to Discord reply: {}", e.getMessage()));
    }

    private void sendReplyWhisper(final String target, final String text, final Message discordMessage) {
        final var pending = new PendingReply(target, text, discordMessage);
        pendingReplies.add(pending);
        Proxy.getInstance().getClient().sendAsync(ChatUtil.getWhisperChatPacket(target, text));
        EXECUTOR.schedule(() -> {
            if (!pendingReplies.remove(pending)) return;
            DISCORD_LOG.info("Whisper to {} was not echoed (2b2t's chat lock holds until the account moves)", target);
            react(discordMessage, REPLY_NOT_ECHOED);
        }, REPLY_ECHO_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    void handleRelayInputMessage(DiscordRelayChannelMessageReceivedEvent event) {
        if (!CONFIG.discord.chatRelay.enable) return;
        if (!CONFIG.discord.chatRelay.sendMessages) return;
        if (!Proxy.getInstance().isConnected() || event.message().isEmpty()) return;
        // determine if this message is a reply
        if (event.event().getMessage().getReferencedMessage() != null) {
            // we could do a bunch of if statements checking everything's in order and in expected format
            // ...or we could just throw an exception wherever it fails and catch it
            try {
                var messageData = event.event().getMessage().getReferencedMessage();
                // abort if reply is not to a message sent by us
                if (DISCORD.jda().getSelfUser().getIdLong() != messageData.getAuthor().getIdLong()) return;
                final MessageEmbed embed = messageData.getEmbeds().getFirst();
                // proxies sharing a bot all receive the reply: only the account that relayed the message answers it
                if (!isOwnRelayEmbed(embed.getAuthor() == null ? null : embed.getAuthor().getName(),
                    embed.getFooter() == null ? null : embed.getFooter().getText(), CONFIG.authentication.username)) return;
                if (embed.getColor() != null && embed.getColor().getRGB() == PRIVATE_MESSAGE_EMBED_COLOR.getRGB()) {
                    // replying to private message
                    sendPrivateMessage(event.message(), event.event());
                } else {
                    final String sender = extractRelayEmbedSenderUsername(embed);
                    boolean pm = false;
                    var connections = Proxy.getInstance().getActiveConnections().getArray();
                    for (int i = 0; i < connections.length; i++) {
                        var connection = connections[i];
                        var name = connection.getName();
                        if (sender.equals(name)) {
                            sendPrivateMessage(event.message(), event.event());
                            pm = true;
                            break;
                        }
                    }
                    if (!pm) {
                        DISCORD_LOG.info("Sending Discord reply from {} as a whisper to {}", event.event().getAuthor().getName(), sender);
                        sendReplyWhisper(sender, event.message(), event.event().getMessage());
                    }
                }
            } catch (final Exception e) {
                DISCORD_LOG.error("Error performing chat relay reply", e);
            }
        } else {
            if (event.message().startsWith(CONFIG.discord.prefix)) { // send as private message
                sendPrivateMessage(event.message().substring(CONFIG.discord.prefix.length()), event.event());
            } else {
                Proxy.getInstance().getClient().sendAsync(new ServerboundChatPacket(event.message()));
            }
        }
        DISCORD.lastRelayMessage = Optional.of(Instant.now());
    }

    // Relayed whispers and public chats are the embeds a reply can answer with a whisper.
    static boolean isReplyableRelayColor(@Nullable final Color color) {
        return color != null && (color.equals(Color.MAGENTA) || color.equals(Color.BLACK));
    }

    private static final String WHISPER_ARROW = " → ";

    static String whisperAuthorLine(final String sender, final String receiver) {
        return sender + WHISPER_ARROW + receiver;
    }

    // An embed names its account in a whisper author line or an "Account: <name>" footer; embeds naming neither are treated as ours.
    static boolean isOwnRelayEmbed(@Nullable final String authorLine, @Nullable final String footer, final String account) {
        if (authorLine != null && authorLine.contains(WHISPER_ARROW))
            return Arrays.stream(authorLine.split(WHISPER_ARROW)).anyMatch(account::equalsIgnoreCase);
        if (footer != null && footer.startsWith("Account: "))
            return footer.equals("Account: " + account) || footer.startsWith("Account: " + account + " | ");
        return true;
    }

    // The reply target is the other party: the sender of an incoming whisper, the receiver of an outgoing one.
    static String whisperReplyTarget(final String authorLine, final String self) {
        final String[] names = authorLine.split(WHISPER_ARROW, 2);
        return names[0].equalsIgnoreCase(self) && names.length > 1 ? names[1] : names[0];
    }

    String extractRelayEmbedSenderUsername(final MessageEmbed embed) {
        final Color color = embed.getColor();
        final String msgContent = embed.getDescription();
        final String sender;
        if (color != null && color.equals(Color.MAGENTA) && embed.getAuthor() != null) {
            sender = whisperReplyTarget(embed.getAuthor().getName(), CACHE.getProfileCache().getProfile().getName());
        } else if (color != null && color.equals(Color.MAGENTA)) {
            // whisper relayed before the author-line format
            sender = msgContent.split("\\*\\*")[1].replace("\\", "");
        } else if (color != null && color.equals(Color.BLACK)) {
            // extract public chat sender
            sender = msgContent.split("\\*\\*")[1].replace(":", "").replace("\\", "");
            // todo: we could support death messages here if we remove any bolded discord formatting and feed the message content into the parser
        } else {
            throw new RuntimeException("Unhandled message being replied to, aborting relay");
        }
        return sender;
    }

    // The echo of a whisper sent for a Discord reply is confirmed with a reaction instead of being relayed again.
    private boolean confirmReplyWhisper(final WhisperChatEvent event) {
        for (final PendingReply pending : pendingReplies) {
            if (isEchoOf(pending.target(), pending.text(), event.receiver().getName(), event.message())
                && pendingReplies.remove(pending)) {
                react(pending.discordMessage(), REPLY_DELIVERED);
                return true;
            }
        }
        return false;
    }

    void handleWhisperChatEvent(WhisperChatEvent event) {
        if (event.outgoing() && confirmReplyWhisper(event)) return;
        if (!CONFIG.discord.chatRelay.whispers) return;
        if (!CONFIG.discord.chatRelay.enable) return;
        if (CONFIG.discord.chatRelay.ignoreQueue && Proxy.getInstance().isInQueue()) return;
        if (!CONFIG.discord.chatRelay.whispersWhilePlayerConnected && Proxy.getInstance().hasActivePlayer()) return;
        try {
            String message = ComponentSerializer.serializePlain(event.component());
            if (ignoreRegexFilter(message)) return;
            String ping = "";
            if (CONFIG.discord.chatRelay.mentionWhileConnected || isNull(Proxy.getInstance().getCurrentPlayer().get())) {
                if (CONFIG.discord.chatRelay.mentionRoleOnWhisper && !event.outgoing()) {
                    if (!message.toLowerCase(Locale.ROOT).contains("discord.gg/")
                        && !message.toLowerCase(Locale.ROOT).contains("discord.com/invite/")
                        && !PLAYER_LISTS.getIgnoreList().contains(event.sender().getName())) {
                        ping = notificationMention();
                    }
                }
            }
            UUID senderUUID = event.sender().getProfileId();
            final String avatarURL = Proxy.getInstance().getPlayerHeadURL(senderUUID).toString();
            var embed = Embed.builder()
                .author(new Embed.Author(whisperAuthorLine(event.sender().getName(), event.receiver().getName()), null, avatarURL))
                .description(escape(event.message()))
                .color(Color.MAGENTA);
            if (ping.isEmpty()) {
                sendRelayEmbedMessage(embed);
            } else {
                sendRelayEmbedMessage(ping, embed);
            }
        } catch (final Throwable e) {
            DISCORD_LOG.error("Error processing WhisperChatEvent", e);
        }
    }

    void handleSystemChatEvent(SystemChatEvent event) {
        if (!CONFIG.discord.chatRelay.serverMessages) return;
        if (!CONFIG.discord.chatRelay.enable) return;
        if (CONFIG.discord.chatRelay.ignoreQueue && Proxy.getInstance().isInQueue()) return;
        try {
            String message = event.message();
            if (ignoreRegexFilter(message)) return;
            final String avatarURL = Proxy.getInstance().isOn2b2t() ? Proxy.getInstance().getPlayerHeadURL("Hausemaster").toString() : null;
            var embed = Embed.builder()
                .description(escape(message))
                .footer("\u200b", avatarURL)
                .color(Color.MOON_YELLOW);
            sendRelayEmbedMessage(embed);
        } catch (final Throwable e) {
            DISCORD_LOG.error("Error processing SystemChatEvent", e);
        }
    }

    void handlePublicChatEvent(PublicChatEvent event) {
        if (!CONFIG.discord.chatRelay.publicChats) return;
        if (!CONFIG.discord.chatRelay.enable) return;
        if (CONFIG.discord.chatRelay.ignoreQueue && Proxy.getInstance().isInQueue()) return;
        try {
            String message = event.message();
            if (ignoreRegexFilter(message)) return;
            Color color = message.startsWith(">") ? Color.MEDIUM_SEA_GREEN : Color.BLACK;
            String ping = "";
            if (CONFIG.discord.chatRelay.mentionWhileConnected || isNull(Proxy.getInstance().getCurrentPlayer().get())) {
                if (CONFIG.discord.chatRelay.mentionRoleOnNameMention
                    && event.sender().getName().equals(CONFIG.authentication.username)
                    && !PLAYER_LISTS.getIgnoreList().contains(event.sender().getName())
                    && Arrays.asList(message.toLowerCase().split(" ")).contains(CONFIG.authentication.username.toLowerCase())) {
                    ping = notificationMention();
                }
            }
            message = "**" + escape(event.sender().getName()) + ":** " + escape(message);
            UUID senderUUID = event.sender().getProfileId();
            final String avatarURL = Proxy.getInstance().getPlayerHeadURL(senderUUID).toString();
            var embed = Embed.builder()
                .description(message)
                .footer("\u200b", avatarURL)
                .color(color);
            if (ping.isEmpty()) {
                sendRelayEmbedMessage(embed);
            } else {
                sendRelayEmbedMessage(ping, embed);
            }
        } catch (final Throwable e) {
            DISCORD_LOG.error("Error processing PublicChatEvent", e);
        }
    }

    private static final Color PRIVATE_MESSAGE_EMBED_COLOR = Color.RED;

    void handlePrivateMessageSendEvent(final PrivateMessageSendEvent event) {
        var embed = Embed.builder()
            .description("**" + escape(event.getSenderName()) + "**: " + escape(event.getStringContents()))
            .color(PRIVATE_MESSAGE_EMBED_COLOR);
        if (event.getSenderUUID() != null) {
            embed.footer("Private Message", Proxy.getInstance().getPlayerHeadURL(event.getSenderUUID()).toString());
        } else {
            embed.footer("Private Message", null);
        }
        sendRelayEmbedMessage(embed);
    }

    void handleDeathMessageChatEvent(DeathMessageChatEvent event) {
        if (!CONFIG.discord.chatRelay.deathMessages) return;
        if (!CONFIG.discord.chatRelay.enable) return;
        if (CONFIG.discord.chatRelay.ignoreQueue && Proxy.getInstance().isInQueue()) return;
        try {
            String message = event.message();
            if (ignoreRegexFilter(message)) return;
            DeathMessageParseResult death = event.deathMessage();
            message = escape(message);
            message = message.replace(escape(death.victim()), "**" + escape(death.victim()) + "**");
            var k = death.killer().filter(killer -> killer.type() == KillerType.PLAYER);
            if (k.isPresent()) message = message.replace(escape(k.get().name()), "**" + escape(k.get().name()) + "**");
            String senderName = death.victim();
            UUID senderUUID = CACHE.getTabListCache().getFromName(death.victim())
                .or(() -> CACHE.getTabListCache().getRecentlyRemovedPlayer(death.victim()))
                .map(PlayerListEntry::getProfileId).orElse(null);
            final String avatarURL = senderUUID != null
                ? Proxy.getInstance().getPlayerHeadURL(senderUUID).toString()
                : Proxy.getInstance().getPlayerHeadURL(senderName).toString();
            var embed = Embed.builder()
                .description(message)
                .footer("\u200b", avatarURL)
                .color(Color.RUBY);
            sendRelayEmbedMessage(embed);
        } catch (final Throwable e) {
            DISCORD_LOG.error("Error processing DeathMessageChatEvent", e);
        }
    }

    void handleServerPlayerConnectedEvent(ServerPlayerConnectedEvent event) {
        if (!CONFIG.discord.chatRelay.enable || !CONFIG.discord.chatRelay.connectionMessages) return;
        if (!Proxy.getInstance().isOnlineForAtLeastDuration(Duration.ofSeconds(3))) return;
        if (CONFIG.discord.chatRelay.ignoreQueue && Proxy.getInstance().isInQueue()) return;
        sendRelayEmbedMessage(Embed.builder()
            .description("**" + escape(event.playerEntry().getName()) + "** connected")
            .successColor()
            .footer("\u200b", Proxy.getInstance().getPlayerHeadURL(event.playerEntry().getProfileId()).toString()));
    }

    void handleServerPlayerDisconnectedEvent(ServerPlayerDisconnectedEvent event) {
        if (!CONFIG.discord.chatRelay.enable || !CONFIG.discord.chatRelay.connectionMessages) return;
        if (!Proxy.getInstance().isOnlineForAtLeastDuration(Duration.ofSeconds(3))) return;
        if (CONFIG.discord.chatRelay.ignoreQueue && Proxy.getInstance().isInQueue()) return;
        sendRelayEmbedMessage(Embed.builder()
            .description("**" + escape(event.playerEntry().getName()) + "** disconnected")
            .errorColor()
            .footer("\u200b", Proxy.getInstance().getPlayerHeadURL(event.playerEntry().getProfileId()).toString()));
    }

    final Cache<String, Pattern> ignoreRegexCache = CacheBuilder.newBuilder()
        .expireAfterAccess(Duration.ofMinutes(1))
        .build();

    boolean ignoreRegexFilter(String contents) {
        for (int i = 0; i < CONFIG.discord.chatRelay.ignoreRegex.size(); i++) {
            var regex = CONFIG.discord.chatRelay.ignoreRegex.get(i);
            Pattern pattern;
            try {
                pattern = ignoreRegexCache.get(regex, () -> Pattern.compile(regex));
            } catch (Exception e) {
                CONFIG.discord.chatRelay.ignoreRegex.remove(i);
                i--;
                continue;
            }
            if (pattern.matcher(contents).find()) {
                DISCORD_LOG.debug("Filtering relay message: '{}' matched regex: '{}'", contents, regex);
                return true;
            }
        }
        return false;
    }

    void sendPrivateMessage(String message, MessageReceivedEvent event) {
        EVENT_BUS.postAsync(new PrivateMessageSendEvent(
            event.getMessage().getAuthor().getName(),
            message));
    }

    public void sendRelayEmbedMessage(Embed embed) {
        DISCORD.sendRelayEmbedMessage(embed);
    }
    public void sendRelayEmbedMessage(String message, Embed embed) {
        DISCORD.sendRelayEmbedMessage(message, embed);
    }
    public void sendRelayMessage(final String message) {
        DISCORD.sendRelayMessage(message);
    }
}
