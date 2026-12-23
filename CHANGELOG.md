# Changelog

## [1.0.0+26.3] - 2026-12-23

### Added
- Initial public release for **Minecraft 26.3** (pure client-side Fabric mod, works on vanilla servers).
- Chunk-indexed workstation tracking for all 13 villager professions (16 blocks including all 4 cauldron variants) with palette-based section skipping.
- Multi-signal link detection: work sound packets (with delayed look-vector disambiguation), entity event 14 + profession transitions (including traded-villager reclaim and 48m fallback), and synced bed sleeping position.
- 3D through-wall link renderer with `OitPipelineSet` support, 3 display modes (`Target Only`, `All Nearby`, `Conflicts & Unlinked`), hijack alert highlights, and optional 16m sound / 48m scan range rings.
- Compact hover HUD with friendly source tags, last-worked elapsed time, and far/idle access warnings.
- Persistent per-server/per-dimension JSON storage (supporting singleplayer with Unicode world names, multiplayer, and Realms) with atomic writes and Windows reserved-name protection.
- Settings screen (`/vld config` + optional Mod Menu integration) and `/vld` client commands.
- Full English (`en_us`) and Russian (`ru_ru`) localization.

### Fixed
- Allowed new confirmed sound/profession links to evict stale confirmed owners of dead or unloaded villagers while keeping probable links from overwriting confirmed ones.
- Prevented entities outside the 1.0-block sound matching radius from triggering false ties.
- Prevented 48m fallback linking when a matching workstation with a stale offline owner sits right next to a villager gaining a profession.
- Allowed traded villagers with only a probable link to update on nearby happy-particle events.
- Applied profession filter consistently to hovered bed highlights and `/vld stats`.
- Scoped bed count in `/vld stats` to the configured radius.
- Fixed world-name sanitization so non-ASCII (e.g. Cyrillic) singleplayer save names no longer collide into identical folder names.
- Handled block updates arriving before the tick loop initializes `activeLevel`.
- Made `ModConfig` fields `volatile` with atomic saves.
