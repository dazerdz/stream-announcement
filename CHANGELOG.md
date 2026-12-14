# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed
- Relicensed project from MIT to GNU GPLv3 (`GPL-3.0-or-later`).

## [1.0.0] - 2026-12-14

### Added
- 100% server-side Fabric mod for Minecraft 26.3 (`Fabric Loader >= 0.20.1`, `Fabric API >= 0.169.0+26.3`, Java 25) by Dazer Studios.
- Asynchronous platform clients for **Twitch Helix**, **Kick Public API v1**, and **YouTube** (`hybrid` / `scrape` / `api` without `search.list`, Premiere filtering, pinned `videoId` monitoring, `UULV`/`UU` fallback, and `403 quotaExceeded` circuit breaker).
- Unified HTTP `429` (`Ratelimit-Reset` and `Retry-After`) backoff + jitter and single-retry `401` OAuth token management.
- Anti-spam state machine with confirmed offline grace, `UNKNOWN` pause & 15-minute TTL, independent `allowedGames` grace timer, synthetic Kick session fallback, out-of-order HTTP rejection, and per-world session deduplication (`24h` TTL preserving active marathon streams).
- Hybrid/offline identity resolution with **EasyAuth 3.5.3** authentication checks, `/logout` detection, Floodgate/Bedrock username support, and `/stream admin migrate` / `rebind`.
- Tri-state permissions (`fabric-permission-api-v1` + optional `fabric-permissions-api-v0` + vanilla Op Level 3 / internal whitelist fallback).
- Optional **Patbox Placeholder API** placeholders (`badge`, `is_live`, `platform`, `url`, `title`) and Scoreboard Team `[LIVE]` management (`sa_live`) with startup/shutdown orphan recovery.
- 10 built-in languages (`en_us`, `es_es`, `pt_br`, `fr_fr`, `de_de`, `it_it`, `ru_ru`, `zh_cn`, `ja_jp`, `ko_kr`) with automatic per-client resolution and partial JSON overrides.
- Complete `/stream` Brigadier command suite with anti-TOCTOU confirmations, atomic file writes with POSIX `600` permissions on `config.json`, environment variable support, and full JUnit 5 test suite.
