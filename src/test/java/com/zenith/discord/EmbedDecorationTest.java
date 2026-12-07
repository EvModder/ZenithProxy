package com.zenith.discord;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EmbedDecorationTest {
    @Test
    void labelsMessagesWithoutChangingTheirTitles() {
        var embed = Embed.builder().title("[AutoFish] Warning");
        DiscordBot.addAccountFooter(embed, "Samuel");
        assertEquals("Account: Samuel", embed.footer().text());
        assertEquals("[AutoFish] Warning", embed.title());
    }

    @Test
    void preservesExistingFooterAndDoesNotDuplicateLabels() {
        var embed = Embed.builder().footer("Executed by: Admin", "https://example.com/icon.png");
        DiscordBot.addAccountFooter(embed, "Samuel");
        DiscordBot.addAccountFooter(embed, "Samuel");
        assertEquals("Account: Samuel | Executed by: Admin", embed.footer().text());
        assertEquals("https://example.com/icon.png", embed.footer().iconUrl());
    }

    @Test
    void replacesZeroWidthFooterTextButKeepsItsIcon() {
        var embed = Embed.builder().footer("\u200b", "https://example.com/head.png");
        DiscordBot.addAccountFooter(embed, "Alice");
        assertEquals("Account: Alice", embed.footer().text());
        assertEquals("https://example.com/head.png", embed.footer().iconUrl());
    }

    @Test
    void omitsLabelWhenTitleNamesTheAccount() {
        var embed = Embed.builder().title("Sam disconnected");
        DiscordBot.addAccountFooter(embed, "Sam");
        assertNull(embed.footer());
        var withFooter = Embed.builder().title("sam connected").footer("Executed by: Admin", null);
        DiscordBot.addAccountFooter(withFooter, "Sam");
        assertEquals("Executed by: Admin", withFooter.footer().text());
    }

    @Test
    void omitsLabelWhenAuthorLineNamesTheAccount() {
        var embed = Embed.builder().author(new Embed.Author("Bob → Alice", null, null));
        DiscordBot.addAccountFooter(embed, "Alice");
        assertNull(embed.footer());
    }

    @Test
    void labelsWhenTitleOnlyContainsTheAccountAsPartOfAnotherName() {
        var embed = Embed.builder().title("Samuel disconnected");
        DiscordBot.addAccountFooter(embed, "Sam");
        assertEquals("Account: Sam", embed.footer().text());
    }

    @Test
    void missingAccountLeavesFooterUntouched() {
        var embed = Embed.builder();
        DiscordBot.addAccountFooter(embed, "");
        DiscordBot.addAccountFooter(embed, null);
        assertNull(embed.footer());
    }
}
