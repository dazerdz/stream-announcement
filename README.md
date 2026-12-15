# Stream Announcement

**By Dazer Studios** · GNU GPLv3 License (`GPL-3.0-or-later`) · Server-side Fabric Mod for **Minecraft 26.3** (`Fabric Loader >= 0.20.1`, `Fabric API >= 0.169.0+26.3`, `Java 25`)

[English](#english) | [Español](#espa%C3%B1ol)

---

<a id="english"></a>
## English

### Overview
**Stream Announcement** is a 100% server-side Fabric mod that detects when connected players go live on **Twitch**, **Kick**, or **YouTube**, displays a customizable `[LIVE]` badge in Chat/DisplayName and the Tab List (plus Placeholder API placeholders) with **100% `/team` compatibility**, and broadcasts clean, single-line interactive announcements in chat without requiring any client-side mod or resource pack.

### Key Features
- **Zero client requirements:** Pure server-side execution (`"environment": "*"`), compatible with dedicated servers and local Singleplayer/LAN worlds.
- **Anti-spam state machine:**
  - Confirmed offline grace period (`offlineGraceSeconds`, paused during `UNKNOWN` network/429 windows, 15-minute `UNKNOWN` TTL).
  - Minimum 2 confirmed `OFFLINE` cycles when `platformPollInterval >= offlineGraceSeconds`.
  - Session deduplication persisted per world (`<world>/data/stream_announcement_runtime.json`, 24h TTL without purging active marathon streams >24h).
  - Coordinated multistream grouping and staggered multistream suppression.
  - Optional game/category filter (`allowedGames`) with independent mid-stream grace period.
- **Hybrid / Offline & EasyAuth Safe:**
  - Supports `online-mode`, offline servers, Floodgate/Bedrock usernames (`.`, `*`), and **EasyAuth 3.5.3** (binds UUIDs, applies badges, and starts polling only after authentication; detects `/logout` transitions immediately).
  - *Note:* EasyAuth compatibility was specifically added because a personal project required it.
- **10 Built-in Server-Side Languages:** `en_us`, `es_es`, `pt_br`, `fr_fr`, `de_de`, `it_it`, `ru_ru`, `zh_cn`, `ja_jp`, `ko_kr` with automatic per-player locale detection (`language: "auto"`) and partial JSON overrides (`config/stream-announcement/lang/<code>.json` and `messages_override.json`).
- **Security:** Restrictive POSIX `600` permissions on `config.json`, optional `STREAM_ANNOUNCEMENT_*` environment variables (never written to disk), strict channel/URL sanitization, and safe mode on malformed JSON.

### Installation
1. Install **Fabric Loader `>= 0.20.1`**, **Fabric API `>= 0.169.0+26.3`**, and **Java 25**.
2. Drop `stream-announcement-1.1.0.jar` into `mods/`.
3. Start the server once to generate `config/stream-announcement/config.json` and restart or run `/stream reload` after configuring credentials.

### Platform Credentials & YouTube Modes
Configure `config/stream-announcement/config.json` or set environment variables:
- `STREAM_ANNOUNCEMENT_TWITCH_CLIENT_ID` / `STREAM_ANNOUNCEMENT_TWITCH_CLIENT_SECRET`
- `STREAM_ANNOUNCEMENT_KICK_CLIENT_ID` / `STREAM_ANNOUNCEMENT_KICK_CLIENT_SECRET`
- `STREAM_ANNOUNCEMENT_YOUTUBE_API_KEY`

1. **Twitch Helix:** Create an application in the [Twitch Developer Console](https://dev.twitch.tv/console/apps) (Client Credentials flow). Uses batch `/helix/streams` (up to 100 channels/call).
2. **Kick Public API v1:** Create an application in the Kick Developer Portal (`id.kick.com/oauth/token` Client Credentials). Uses batched `/public/v1/channels` (`20` channels/call).
3. **YouTube (`"hybrid" | "scrape" | "api"`):**
   - `"hybrid"` *(recommended default)*: Uses `channels.list` (`1` quota unit) for `@handle` resolution during `/stream link`, tries zero-quota `/channel/<UC...>/live` scraping first, and automatically degrades to the official quota-efficient API (`UULV`/`UU` + `videos.list`, **never** `search.list`) if scraping hits a consent/bot wall (`scrapeBlockedUntil` backoff).
   - **Important note on `UULV`/`UU` vs `/live` and `search.list`:** To protect your daily YouTube Data API v3 quota (avoiding `100`-unit `search.list` calls), the official API fallback inspects the channel's live-uploads playlist (`UULV<id>` with automatic `404` fallback to `UU<id>`) and filters out recorded Premieres (`duration != "P0D"`). Occasionally, YouTube takes a few minutes to index a newly started stream into `UULV`/`UU` (or omits unlisted/restricted streams), whereas `/live` scraping detects them immediately. While a stream is `LIVE`, `YouTubeClient` pins and monitors its `videoId` directly via `videos.list` (`1` unit per 50 streamers).

### Commands & Permissions
| Command | Permission (`v1` / `v0`) | Fallback | Description |
| :--- | :--- | :--- | :--- |
| `/stream link <platform> <channel>` | `stream-announcement:use` / `stream-announcement.use` | `!requireWhitelist \|\| allowed` | Look up and request linking a channel (2 min confirmation) |
| `/stream confirm` / `/stream cancel` | `use` | `!requireWhitelist \|\| allowed` | Confirm or cancel a pending channel link |
| `/stream unlink [platform]` | `use` | `!requireWhitelist \|\| allowed` | Unlink one or all streaming accounts |
| `/stream status` | `use` | `!requireWhitelist \|\| allowed` | Show cached live/offline/filter status |
| `/stream quiet` | `use` | `!requireWhitelist \|\| allowed` | Toggle personal badge & announcement suppression |
| `/stream allow <player>` | `stream-announcement:admin` / `stream-announcement.admin` | Op Level 3 | Authorize a player in internal whitelist |
| `/stream disallow <player>` | `admin` | Op Level 3 | Revoke & remove all accounts (requires 60s confirmation) |
| `/stream list` | `admin` | Op Level 3 | List authorized/linked streamers |
| `/stream admin unlink <player> [platform]` | `admin` | Op Level 3 | Unlink accounts without revoking access |
| `/stream admin migrate <src> <dst>` | `admin` | Op Level 3 | Migrate record between offline/online UUIDs or usernames |
| `/stream admin rebind <player>` | `admin` | Op Level 3 | Rebind to authenticated online UUID or reset to `uuid: null` |
| `/stream check [player]` | `stream-announcement:admin/check` / `.admin.check` | `admin` → Op Level 3 | Trigger immediate coordinated live check (10s cooldown) |
| `/stream reload` | `stream-announcement:admin/reload` / `.admin.reload` | `admin` → Op Level 3 | Reload config, streamers, translations, OAuth & circuit breakers |

### Live Badge & Scoreboard Teams (`liveBadge`)
Instead of moving players into a dedicated scoreboard team (which in vanilla Minecraft overrides existing `/team` prefixes, suffixes, colors, and PvP/visibility rules), **Stream Announcement** renders the `[LIVE]` badge dynamically in **Chat/DisplayName** (`Player.getDisplayName()`) and **Tab List** (`ServerPlayer.getTabListDisplayName()`), leaving `/team` completely untouched.

- `liveBadge.enabled` *(default: `true`)* — Enables/disables automatic `[LIVE]` rendering in **Chat** and **Tab List**. Setting this to `false` **does not** disable `%stream-announcement:badge%` or `{badge}` in stream announcements.
- `liveBadge.showInChat` *(default: `true`)* — Decorates `Player.getDisplayName()` / `%player:displayname%`, which affects vanilla chat, join/leave/death messages, `/me`, `/say`, and `/list`.
- `liveBadge.showInTabList` *(default: `true`)* — Decorates `ServerPlayer.getTabListDisplayName()` and syncs `ClientboundPlayerInfoUpdatePacket` (`UPDATE_DISPLAY_NAME`).
- `liveBadge.position` *(default: `"before_prefix"`)* — Placement relative to vanilla `/team` formatting:
  - `"before_prefix"`: `[LIVE] [VIP] Player`
  - `"after_prefix"`: `[VIP] [LIVE] Player` *(falls back to `before_prefix` if another mod replaces the vanilla team component structure)*
  - `"suffix"`: `[VIP] Player [LIVE]`
- **Note on 3D overhead nametags:** Because vanilla Minecraft stores only one `PlayerTeam` per player and does not expose a separate server-side nametag packet without replacing teams or spawning entities, the `[LIVE]` badge is shown in Chat, Tab List, announcements, and Placeholder API rather than in the 3D nametag above heads.

### Placeholders (Patbox Placeholder API)
- `%stream-announcement:badge%` — Formatted `[LIVE] ` component or empty
- `%stream-announcement:is_live%` — `true` / `false`
- `%stream-announcement:platform%` — Active platform list (e.g. `Twitch, Kick`)
- `%stream-announcement:url%` — Primary live URL respecting `platformPriority`
- `%stream-announcement:title%` — Sanitized live title respecting `platformPriority`

**Compatibility with Chat / Tab mods:**
- **Styled Chat:** If your chat format places `%stream-announcement:badge%` alongside `%player:displayname%`, set `liveBadge.showInChat: false` (or `liveBadge.enabled: false`) to prevent duplicate badges.
- **Styled Player List:** Compatible out of the box; if your header/footer or player format inserts `%stream-announcement:badge%` manually, set `liveBadge.showInTabList: false`.
- **NEZNAMY TAB:** If you manage Tab List formatting and `[LIVE]` via TAB using `%stream-announcement:badge%`, set `liveBadge.showInTabList: false` (or `liveBadge.enabled: false`).

---

<a id="espa%C3%B1ol"></a>
## Español

### Descripción
**Stream Announcement** es un mod **100% server-side** para Fabric que detecta cuándo los jugadores conectados están en vivo en **Twitch**, **Kick** o **YouTube**, muestra un badge `[LIVE]` personalizable en el Chat/DisplayName y en la Tab List (además de placeholders para TAB/Styled Chat) con **100% de compatibilidad con `/team`**, y envía anuncios interactivos de una sola línea en el chat sin requerir mods ni Resource Pack en el cliente.

### Características Principales
- **Sin instalación en el cliente:** `"environment": "*"`, compatible con servidores dedicados y mundos locales Singleplayer/LAN.
- **Máquina de estados anti-spam:**
  - Periodo de gracia offline confirmado (`offlineGraceSeconds`, pausado durante errores/rate-limits `UNKNOWN` y con TTL continuo de `15 min`).
  - Mínimo 2 ciclos `OFFLINE` confirmados cuando `platformPollInterval >= offlineGraceSeconds`.
  - Deduplicación de sesiones persistida por mundo (`<world>/data/stream_announcement_runtime.json`, TTL 24h sin purgar directos maratón activos >24h).
  - Agrupación coordinada en multistream inicial y supresión inteligente de multistream escalonado.
  - Filtro opcional de juegos/categorías (`allowedGames`) con gracia independiente en vivo.
- **Compatible con Offline / Híbrido / EasyAuth:**
  - Soporta `online-mode`, offline, prefijos Floodgate/Bedrock (`.`, `*`) y **EasyAuth 3.5.3** (vincula UUIDs y activa monitoreo únicamente tras autenticarse; detecta `/logout` en vivo).
  - *Nota:* La compatibilidad con EasyAuth fue agregada originalmente debido a que un proyecto personal la requería.
- **10 Idiomas Integrados:** `en_us`, `es_es`, `pt_br`, `fr_fr`, `de_de`, `it_it`, `ru_ru`, `zh_cn`, `ja_jp`, `ko_kr` con detección automática por jugador (`language: "auto"`) y overrides parciales (`config/stream-announcement/lang/<codigo>.json` y `messages_override.json`).
- **Seguridad:** `config.json` creado con permisos POSIX `600`, variables de entorno opcionales `STREAM_ANNOUNCEMENT_*` nunca escritas en disco, sanitización estricta de canales/títulos/URLs y modo seguro ante JSON malformado.

### Credenciales y Modos de YouTube
Puedes configurar `config/stream-announcement/config.json` o usar variables de entorno (`STREAM_ANNOUNCEMENT_TWITCH_CLIENT_ID`, `STREAM_ANNOUNCEMENT_TWITCH_CLIENT_SECRET`, `STREAM_ANNOUNCEMENT_KICK_CLIENT_ID`, `STREAM_ANNOUNCEMENT_KICK_CLIENT_SECRET`, `STREAM_ANNOUNCEMENT_YOUTUBE_API_KEY`).

- **Twitch Helix:** Crea una app en [Twitch Developer Console](https://dev.twitch.tv/console/apps) (OAuth *Client Credentials*). Consulta `/helix/streams` en lotes de hasta 100 canales.
- **Kick Public API v1:** Crea una app en el portal de desarrolladores de Kick (`id.kick.com/oauth/token`). Consulta `/public/v1/channels` en lotes conservadores de `20` canales.
- **YouTube (`"hybrid" | "scrape" | "api"`):**
  - `"hybrid"` *(recomendado)*: Usa `channels.list` (`1` unidad) en `/stream link` para resolver `@handle`, intenta scraping de `/channel/<UC...>/live` (`0` cuota) y degrada automáticamente a la API oficial (`UULV`/`UU` + `videos.list`, **sin** `search.list`) si el servidor recibe bloqueo/consentimiento (`scrapeBlockedUntil`).
  - **Nota sobre `UULV`/`UU` vs `/live` y `search.list`:** Para no agotar la cuota diaria de YouTube Data API v3 (`search.list` cuesta `100` unidades por consulta), la ruta API consulta la playlist de directos del canal (`UULV<id>` con fallback `404` a `UU<id>`) y excluye Premieres pregrabadas (`duration != "P0D"`). En ocasiones YouTube puede tardar unos minutos en indexar un directo recién iniciado en `UULV`/`UU` (o omitir directos no listados), a diferencia del scraping `/live` que es inmediato. Mientras un directo sigue activo en modo API, se monitorea su `videoId` directamente en lote con `videos.list`.

### Badge `[LIVE]` y compatibilidad con `/team` (`liveBadge`)
En lugar de mover jugadores a un equipo de Scoreboard propio (lo que en Minecraft vanilla reemplaza prefijos, sufijos, colores y reglas de `/team`), **Stream Announcement** renderiza el badge `[LIVE]` dinámicamente en **Chat/DisplayName** (`Player.getDisplayName()`) y **Tab List** (`ServerPlayer.getTabListDisplayName()`), dejando todos tus `/team` intactos.

- `liveBadge.enabled` *(por defecto: `true`)* — Activa o desactiva el renderizado automático en **Chat** y **Tab List**. Ponerlo en `false` **no** desactiva `%stream-announcement:badge%` ni `{badge}` en los anuncios.
- `liveBadge.showInChat` *(por defecto: `true`)* — Decora `Player.getDisplayName()` / `%player:displayname%` (afecta chat vanilla, mensajes de entrada/salida/muerte, `/me`, `/say` y `/list`).
- `liveBadge.showInTabList` *(por defecto: `true`)* — Decora `ServerPlayer.getTabListDisplayName()` y sincroniza la Tab List mediante `ClientboundPlayerInfoUpdatePacket` (`UPDATE_DISPLAY_NAME`).
- `liveBadge.position` *(por defecto: `"before_prefix"`)* — Posición respecto al `/team` vanilla:
  - `"before_prefix"`: `[LIVE] [VIP] Jugador`
  - `"after_prefix"`: `[VIP] [LIVE] Jugador` *(hace fallback a `before_prefix` si otro mod sustituyó la estructura vanilla del equipo)*
  - `"suffix"`: `[VIP] Jugador [LIVE]`
- **Nota sobre el nametag 3D sobre la cabeza:** Como Minecraft vanilla solo permite un `PlayerTeam` por jugador en `Scoreboard`, para mantener 100% de compatibilidad con `/team` y cero mods en cliente, el badge `[LIVE]` se muestra en Chat, Tab List, anuncios y Placeholder API (no en el nametag 3D flotante sobre la cabeza).
- **Guía para mods externos:**
  - **Styled Chat:** Si insertas `%stream-announcement:badge%` junto a `%player:displayname%`, configura `liveBadge.showInChat: false` (o `liveBadge.enabled: false`).
  - **Styled Player List:** Si tu formato ya incluye `%stream-announcement:badge%`, configura `liveBadge.showInTabList: false`.
  - **NEZNAMY TAB:** Si gestionas la Tab List desde TAB usando `%stream-announcement:badge%`, configura `liveBadge.showInTabList: false` (o `liveBadge.enabled: false`).

### Construcción desde el código fuente
```bash
./gradlew test build
```
El archivo compilado se genera en `build/libs/stream-announcement-<version>.jar`.

---

## Engineering & AI Disclosure / Ingeniería y Uso de IA

While **Google Antigravity** handled code generation, this project was not built on autopilot. Every architectural choice, integration constraint, failure-recovery strategy, and real-environment test was intentionally directed, verified, and refined by the author—prioritizing reliability and maintainability over speed.

*(Aunque **Google Antigravity** se encargó de la generación del código, este proyecto no fue construido en piloto automático. Cada decisión de arquitectura, restricción de compatibilidad, estrategia ante fallos y prueba en entorno real fue dirigida, verificada y refinada intencionalmente por el autor, priorizando la fiabilidad y el mantenimiento por encima de la velocidad.)*
