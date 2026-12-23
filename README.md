# Villager Link Detector

Client-side Fabric mod for **Minecraft 26.3** that reconstructs and visualizes villager links to their **workstations** and **beds** in 3D — working on any vanilla server without a server-side mod.

- **Minecraft:** `26.3` (Fabric)
- **Changelog:** [CHANGELOG.md](CHANGELOG.md)
- **License:** [MIT](LICENSE)

![Confirmed Link & Hover HUD](docs/link_hud.jpg)

## Supported Versions & Loaders

| Minecraft | Fabric Branch | NeoForge Branch |
| --- | --- | --- |
| `26.4.1` | [`fabric-26.4`](../../tree/fabric-26.4) (`1.0.0+26.4.1`) | [`neoforge-26.4`](../../tree/neoforge-26.4) (`1.0.0+26.4.1-neoforge`) |
| `26.3` | [`main`](../../tree/main) (`1.0.0+26.3`) | [`neoforge-26.3`](../../tree/neoforge-26.3) (`1.0.0+26.3-neoforge`) |
| `26.2` | [`fabric-26.2`](../../tree/fabric-26.2) (`1.0.0+26.2`) | [`neoforge-26.2`](../../tree/neoforge-26.2) (`1.0.0+26.2-neoforge`) |
| `1.21.1` | [`fabric-1.21.1`](../../tree/fabric-1.21.1) (`1.0.0+1.21.1`) | [`neoforge-1.21.1`](../../tree/neoforge-1.21.1) (`1.0.0+1.21.1-neoforge`) |

> Note: `26.4.1` NeoForge targets the `26.4.1-beta` release (`26.4.1.5-beta`).

## Features

- **3D Through-Wall Link Rendering** — Translucent lines from villager eyes to linked workstations and beds, rendered cleanly even behind blocks:
  - Green — Confirmed workstation link
  - Yellow — Probable workstation link
  - Cyan — Bed link
  - Red — Conflict (multiple villagers linked to the same station)
  - Orange / Pink — Unlinked workstation / working villager with no known station (in Conflicts & Unlinked mode)
  - Magenta — Newly placed station hijack alert highlight (8 seconds)
- **Three Display Modes (`B`)** — Cycle between **Target Only**, **All Nearby**, and **Conflicts & Unlinked**.
- **Compact Hover HUD** — Shows coordinates, distance, detection source tag (`[Sound]`, `[Profession]`, `[Particles]`, `[Likely]`, `[Sleep]`), time since last work sound, and warnings when a villager is far from their station or idle for too long.
- **Hijack Alerts** — Optional chat + actionbar alert (with direction & distance) when a newly placed workstation is claimed by a villager you aren't looking at.
- **Range Rings** — Optional `16m` work-sound range ring and `48m` POI scan range ring.
- **Per-World & Per-Dimension Persistence** — Saves links as JSON under `config/villager-link-detector/<server>/<dimension>.json` (supports singleplayer including non-ASCII world names, multiplayer, and Realms).
- **In-Game Settings GUI & Mod Menu** — Configure toggles, radius, line width/opacity, HUD corner, and profession filter via `/vld config` or Mod Menu.
- **Bilingual Localization** — Full English (`en_us`) and Russian (`ru_ru`) translations.

![Workstation Claim & Hijack Alerts](docs/hijack_alerts.jpg)

## How Detection Works (Vanilla Limitations)

Vanilla servers do **not** sync villager brain memories (`JOB_SITE`, `HOME`, `POTENTIAL_JOB_SITE`) or `PoiManager` state to the client. This mod never cheats or reads server internals — it infers links solely from data the server already sends:

1. **Work Sound (`[Sound]`)** — Intercepts `ClientboundSoundPacket` for the 13 `VILLAGER_WORK_*` sounds (audible within ~16 blocks). Single nearby candidate = confirmed; multiple candidates = short delay to score villager head look direction.
2. **Entity Event 14 + Profession (`[Profession]` / `[Particles]` / `[Likely]`)** — Tracks happy-particle entity events alongside `VillagerData` profession changes (including traded villagers reclaiming a station and a 48-block fallback for natural villagers).
3. **Sleeping (`[Sleep]`)** — Captures the bed head position from the synced sleeping position when a villager enters `Pose.SLEEPING`.

Because the client cannot know with certainty whether a workstation is free on the server, unlinked stations are always reported as **No known link** rather than "free".

## Controls

| Key | Action |
| --- | --- |
| `V` | Toggle 3D overlay and HUD on/off |
| `B` | Cycle display mode (`Target Only` → `All Nearby` → `Conflicts & Unlinked`) |
| `N` | Clear links on targeted villager, workstation, or bed |
| `Shift + N` | Clear all links within 16 blocks |

All keybinds can be rebound in Minecraft Controls.

## Commands

| Command | Description |
| --- | --- |
| `/vld` | Show command summary |
| `/vld stats` | Show worker, workstation, conflict, and bed counts in current radius |
| `/vld config` | Open the settings screen |
| `/vld filter <profession\|all>` | Filter overlay, HUD, and stats to one profession |
| `/vld beds` | Toggle bed links |
| `/vld stations` | Toggle workstation links |
| `/vld range <sound\|scan>` | Toggle 16m sound ring or 48m scan ring |
| `/vld clear <probable\|all\|radius <blocks>>` | Clear probable links, all links, or links in a radius |

## Requirements

- **Minecraft:** `26.3`
- **Mod Loader:** Fabric Loader `>=0.19.5`
- **Required:** [Fabric API](https://modrinth.com/mod/fabric-api)
- **Optional:** [Mod Menu](https://modrinth.com/mod/modmenu)
- **Java:** 25+

## Building from Source

```bash
./gradlew build
```

Compiled JARs are output to `build/libs/`.
