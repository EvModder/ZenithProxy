# ZenithProxy

<p align="center">
  <img src="https://img.shields.io/badge/MC-1.21.4-brightgreen.svg" alt="Minecraft"/>
  <img src="https://img.shields.io/endpoint?url=https%3A%2F%2Ftokei.kojix2.net%2Fbadge%2Fgithub%2Frfresh2%2FZenithProxy%2Flines" alt="Lines of Code"/>
</p>

ZenithProxy is a Minecraft bot that players can also log in to and control in-game.<br>Control it through Discord, a terminal, or in-game commands.<br>It's designed for use on [2b2t.org](https://www.2b2t.org/) but works on any MC server.

This is [EvModder](https://github.com/EvModder)'s personal fork of [ZenithProxy](https://github.com/rfresh2/ZenithProxy) by [rfresh2](https://github.com/rfresh2). Not an official release.<br>For full usage, docs, license, and attribution details, see the [original README](https://github.com/rfresh2/ZenithProxy#readme).

### [Download latest jar](https://github.com/EvModder/ZenithProxy/releases/download/latest-1.21.4/ZenithProxy.jar)
^ Manual download; this fork does not use the upstream's auto-update protocol.

## Changes in this fork

### Discord

- **Shared bot:** Use one bot for multiple accounts, with account labels on alerts.
- **Live status:** Local proxies can share one message showing queue positions and elapsed times.
- **Privacy:** Public bio and activity updates are off by default. Command logging is optional.
- **Chat relay:** Reply to relayed chat in the main channel to whisper from the right account.
- **Visual range:** Logging out no longer triggers false leave notices.
- **Death notices:** One alert shows the cause and location of death.
- **Replay notices:** Start/stop notices are off by default; uploads and failures remain visible.
- **Pearl alerts:** When unattended, the proxy reports teleports linked to ender pearl damage.

### Proxy and automation

- **Periodic clicks:** Left- and right-click intervals can exceed 100 ticks.
- **Player lists:** Add/remove replies say when a player was already listed or not listed.
- **Item selection:** Keeps hotbar items in place and prefers empty slots for inventory items.
- **Autofishing:** Reliable bite detection, two tries to reel in hooked loot, and clearer warnings.
- **AutoEat:** Uses offhand/hotbar food in place and restores the previous item after eating.
- **Totem disconnect:** Checks pops and inventory updates without the one-second delay.
- **Non-priority accounts:** After a low-health logout, checks resume on recovery or new damage.
- **AntiKick:** `antiKick idleAction swing` swings instead of kicking an idle controller.
- **AutoReconnect:** Enforces the retry limit and alerts after three matching immediate 2b2t kicks.
- **Spectator inventory:** Live, read-only inventory. Use `spectator inventory off` to hide it.
- **Spectator cats:** Better head alignment and synced movement. Your own cat is hidden by default.

To [rfresh2](https://github.com/rfresh2):<br>Feel free to copy anything you like or DM me for a PR.
