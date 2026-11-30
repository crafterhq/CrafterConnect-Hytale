# Crafter Connector for Hytale

Delivers Crafter store purchases to a Hytale server. Protocol: backend `docs/architecture/game-connectors.md`
(catalog game `hytale`, platform `hytale`, identity type `hytale`; backend flag `GAME_CONNECTOR_HYTALE`). Transport:
**WebSocket protocol 3** (section 9: pushes, ack batches, requests both ways) with automatic **HTTP long-poll
fallback** (sections 4.3-4.5). Account linking: `/crafter link` (#674).

## Requirements

- A Hytale dedicated server **0.7.7 or newer** (built and tested against `com.hypixel.hytale:Server:0.7.7`).
- Java 25 (the Hytale server requirement).
- Outbound HTTPS and WebSocket (`wss://`, same host) to the Crafter API. Without WebSocket (a proxy that blocks it)
  the connector falls back to HTTP by itself.

## Install

1. Take `CrafterConnector-Hytale-<version>.jar` from the CI artifact (`connectors/hytale/`) or build it (see
   *Build*).
2. Copy the jar to the server's `mods/` folder and start (or restart) the server. The console shows
   `[Crafter] Connector 1.1.0, data folder <path>.` and
   `[Crafter] Not linked yet. Create a link code in the Crafter panel and run the connect command.`
   The data folder (`config.json`, `state.json`, `executed-commands.txt`) is the plugin's folder that the server
   creates under `mods/`; its exact path is printed in that first line.
3. In the Crafter panel open *Servers → Connect server*, choose Hytale and copy the link code.
4. On the **server console** (not in game) run:

   ```
   crafter connect K7QM-4XPD
   ```

   Expect `[Crafter] Linked to store "<store>" (token cct_xxxx…)`. The token is saved to `state.json` in the data
   folder (owner-only permissions on Linux). Keep that file private; never share it.
5. `crafter status` shows whether the server is linked and delivering.

## Commands

`connect`, `status` and `reload` are console-only (a player running them gets "Run this command on the server
console"). `link` is for players and needs no permission.

| Command | What it does |
| --- | --- |
| `/crafter link` | Player: shows a 6-character code (valid 10 minutes, only to that player, never logged) to enter on the store website while signed in. Links the player's Hytale account (profile UUID + username) to their store account |
| `/crafter link <CODE>` | Player: claims a code the store website showed, linking the same way |
| `crafter connect <CODE>` | Link this server to a store with a link code from the panel (`XXXX-XXXX`, 15 min, single use). Running it again with a new code relinks; the old token stops working. |
| `crafter status` | Version, linked yes/no, token prefix, whether delivery runs, transport (`websocket`, `http`, `connecting`, `stopped`), API URL |
| `crafter reload` | Re-read `config.json` and restart delivery |

## Config (`config.json` in the data folder)

Created with the defaults on first start. Edit it, then run `crafter reload`.

| Key | Default | Meaning |
| --- | --- | --- |
| `apiUrl` | `https://api.crafter.net.tr` | Crafter API base URL |
| `serverToken` | empty | Optional: paste a token instead of running `crafter connect` (wins over the saved one) |
| `pollIntervalSeconds` | `10` | HTTP fallback: pause after an empty poll the backend answered at once (min 5); normally the long poll (`wait=25`) loops |
| `onlineOnly` | `true` | Deliver only to players who are on the server |
| `commandDelayMs` | `250` | Pause between commands |
| `debug` | `false` | Verbose logs |

## Player identity

Hytale servers use identity type `hytale` (backend game-connectors.md section 3 and #674 section 9.1):

- **Linked buyer** (in-game `/crafter link`, a website code, or "Sign in with Hytale"): `player` is the Hytale
  username, `identity` is `{ "type": "hytale_uuid", "value": "<profile UUID>" }`. The connector matches the online
  player by UUID (a player with the same name but another UUID is not matched).
- **Unlinked buyer**: `player` and `identity.value` are the store username (`identity.type` `hytale`); the connector
  matches online players by username, case-insensitively.

Online usernames are sent as `players=` (HTTP) and as `player.join` / `player.quit` / `players.snapshot` identities
(WebSocket) in online-only mode; the backend's queue key stays the username.

## Product commands

Commands run on the server console exactly as an admin would type them (a leading `/` is allowed). Variables filled
by the connector:

| Variable | Value |
| --- | --- |
| `{player_id}` | `identity.value`: profile UUID for linked buyers, store username otherwise |
| `{username}` | Live Hytale username if online, otherwise `player` |
| `{player_name}` | Live Hytale username (the command waits until the player is online) |
| `{player_uuid}` | Hytale profile UUID (dashed, lower case): from the identity for linked buyers; for unlinked buyers the online player's UUID (the command waits until the player is online) |

`{steamid64}` and `{userid}` do not exist on Hytale; a command using them is nacked as `unknown_variable`. The backend
placeholder `%username%` also works. Unknown `{…}` tokens are left untouched.

Examples (use the commands your server and its plugins actually provide):

- `give {player_id} Weapon_Sword_Iron`
- `perm group add {player_id} vip` (a permissions plugin's command)
- `say Thanks for supporting the server, {player_name}!`

Store rules for Hytale (#648, enforced by the backend): no randomised rewards, no official Hytale / Hypixel branding,
the store needs an age rating and shows refund terms before checkout; the server operator is the merchant of record
(Hytale EULA 7.7).

## Delivery behaviour

Protocol 3 (backend game-connectors.md section 9, conformance checklist section 10):

- **WebSocket first.** `wss://<api>/website/plugin/wss?protocol=3` with `Authorization: Bearer cct_…` (never in the
  URL or logs). `hello` (protocol 3, capabilities, `onlineOnly`, unconfirmed acks as `resume`) → `welcome`; then the
  backend replays unacked commands and pushes new ones as soon as they are queued. `ping` every 25 s with
  `{online, maxPlayers}`; no message for 75 s = dead socket, reconnect. Timers and limits from `welcome` are honoured
  (message size, batch size, 20 messages/s burst 60, request timeout).
- **Capabilities** `players`, `player_online`, `server_status`: `players.snapshot` after every welcome,
  `player.join` / `player.quit` (online list compared every 5 s and right after Hytale's connect / disconnect
  events), answers to `players.list`, `player.online` and `server.status`. `console`, `player_stats`, `connectors`
  and `store` are not declared; other methods get `unknown_method`.
- **Acks** go in `ack` batches (acks ready within 250 ms together, at most 100 + 100) and stay in the outbox until the
  backend's `response` says `ok`; after a disconnect they go in the next `hello.resume` (or `POST /plugin/v2/acks`).
- **Exactly once.** Each run is recorded in `executed-commands.txt` (last 2000 ids) before it is acked, and a command
  that is running right now is not started a second time (in-flight set shared by both transports), so a redelivered
  or replayed id is only acked again, also after a restart or a transport switch.
- **Reconnect.** Backoff 1 s doubling to 60 s with jitter, reset after 60 s of uptime. Close codes: `4001` stops
  everything (run `crafter connect` again); `4003` retry after 5 min; `4004` HTTP fallback, WebSocket retried after
  30 min; `4008` ≥ 30 s; `4009` ≥ 60 s plus a warning (two processes with one token); `4013` ≥ 60 s; `4029` ≥ 5 s;
  everything else backoff.
- **HTTP fallback** after 3 failed handshakes in a row (refused, timeout, non-101 answer, TLS, proxy): `hello` /
  `heartbeat` events, `GET /plugin/v2/commands?wait=25` long poll in a loop, `POST /plugin/v2/acks`, player events.
  The WebSocket is probed every 5 min; once a probe reaches `welcome`, the running long poll finishes, its commands
  run, and HTTP stops.
- Commands run one at a time in creation order on a connector thread (never the socket thread, never a world
  thread). `requireOnline` commands and commands using `{player_name}` (or `{player_uuid}` for unlinked buyers) wait
  without an ack until the player is online; with online-only off they are held in memory and run when the player
  joins.
- Nacks: `unsafe_variable` (a value with `"`, `'`, `;`, `\`, line breaks or control characters), `unknown_variable`,
  `command_failed` (unknown console command or the command threw), `connector_unsupported` (bridge connector actions),
  `player_identity_invalid`.

**How commands run.** The connector calls the server's own console path (`CommandManager.handleCommand` with the
console sender), the same call the server console makes; the command manager runs it on its executor and world-bound
commands move to their world thread themselves. A command name that the server does not know is nacked
(`command_failed`) without dispatching. A command that runs but reports a usage error to the console (wrong
arguments) cannot be told apart from success through the server API and is counted as delivered; check the console
when you set up a product. A command still running after 30 s counts as delivered (it was already dispatched, so it is
never retried).

## Logs

Logs start with `[Crafter]` and show only the first 8 characters of the token. Failed commands are logged by
command id and reason, never with the full command.

## Build

```
cd hytale
gradle build        # Gradle 9.8+, JDK 25
```

- `core/`: game-independent Java core (WebSocket transport on `java.net.http.WebSocket`, transport manager with HTTP
  fallback, HTTP client on `java.net.http.HttpClient`, command processor, templates, journal, account link flow,
  config files, a small bundled JSON reader/writer). No third-party runtime dependencies, so nothing needs
  shading or relocating; everything lives in `tr.net.crafter.connector.*`. JUnit 5 tests run against a fake Crafter
  API on a local HTTP server (`com.sun.net.httpserver`) and an in-process fake WebSocket backend (minimal RFC 6455
  server sharing the fake's command queue): handshake, pushes, ack batches, resume and replay, heartbeat and dead
  sockets, every close code, fallback and return, online-only, requests both ways, account linking.
- `plugin/`: the Hytale plugin. Compiled against `com.hypixel.hytale:Server` (`compileOnly`, version in
  `gradle.properties`) from the official repository `https://maven.hytale.com/release` (anonymous download, about
  110 MB). The jar bundles `core/` and the `manifest.json` the server reads.

CI (`azure-pipelines.yml`) runs `gradle build` in the official `gradle:9.8.2-jdk25` container.

## Hytale API used (pinned: `com.hypixel.hytale:Server:0.7.7`)

Every call was checked against the class signatures in the 0.7.7 server jar (SHA-1
`abf71e749465984d76a4db69f11505d846c66b4a`). Only `CrafterConnectorPlugin` and `CrafterCommand` touch Hytale APIs.

| Need | API |
| --- | --- |
| Plugin entry, lifecycle, data folder, logger | `JavaPlugin(JavaPluginInit)`, `setup()` / `start()` / `shutdown()`, `getDataDirectory()`, `getLogger().at(Level).log(String)` |
| Manifest | `manifest.json` at the jar root: `Group`, `Name`, `Version`, `Description`, `Authors` (`Name`, `Url`), `Website`, `Main`, `ServerVersion` (semver range) |
| Commands | `getCommandRegistry().registerCommand(...)`, `AbstractCommandCollection` + `CommandBase.executeSync(CommandContext)`, `withRequiredArg` / `withOptionalArg(name, description, ArgTypes.STRING)`, `CommandContext.isPlayer()` / `provided(arg)` / `get(arg)` / `sendMessage(Message.raw(...))` / `sender()`, `AbstractCommand.requireNoPermission()` (`/crafter` and `/crafter link` for every player) |
| Link command player | `CommandSender.getUuid()` / `getUsername()`, `CommandSender.sendMessage(Message)` (answer sent from a worker thread) |
| Join / quit hints | `getEventRegistry().register(PlayerDisconnectEvent.class, Consumer)`, `registerAsync(PlayerConnectEvent.class, Function<CompletableFuture<E>, CompletableFuture<E>>)` (`PlayerConnectEvent` is an `IAsyncEvent<Void>`) |
| Run a console command | `CommandManager.get().resolveCommand(name)`, `CommandManager.get().handleCommand(ConsoleSender.INSTANCE, line)` → `CompletableFuture<Void>` (same call as the server console) |
| Online players | `Universe.get().getPlayers()` → `PlayerRef.getUsername()` / `getUuid()` (backed by a concurrent map, safe off the world threads) |
| Server facts | `HytaleServer.get().getConfig().getServerName()` / `getMaxPlayers()`, `isBooted()`, `isShuttingDown()`, `ServerManager.get().getLocalOrPublicAddress()`, `HytaleServer.DEFAULT_PORT` |

Join / quit events only trigger an early comparison of the online list: the player may not be listed yet when
`PlayerConnectEvent` fires, so the core reports joins and quits from `Universe.getPlayers()` (every 5 s and ~1 s
after an event). No Hytale scheduler is used: the transports, command runner and timers are the core's own daemon
threads and never block a world thread.

Not verifiable without a live server (see the smoke test): that `requireNoPermission()` on the collection and on
`link` lets players without operator rights run `/crafter link`, that `PlayerConnectEvent` works with `registerAsync`
as expected, that command descriptions passed as plain text show up
as text in `/help` (built-in commands pass translation keys), and the console output of a command that fails its own
argument parsing.

Sources:

- Hytale Server Manual (official): https://support.hytale.com/hc/en-us/articles/45326769420827 — Java 25, 4 GB RAM
  minimum, UDP 5520 (QUIC), `mods/` folder, `hytale-downloader`, Maven repository `https://maven.hytale.com/release`
- Official Maven metadata: https://maven.hytale.com/release/com/hypixel/hytale/Server/maven-metadata.xml (0.7.7 is
  the latest release as of 2026-11-30)
- The server jar `com.hypixel.hytale:Server:0.7.7` itself (class signatures, `PluginManifest` keys, console command
  dispatch in `ConsoleModule$ConsoleRunnable`)
- Community docs used for orientation only: https://hytale-docs.pages.dev/modding/plugins/plugin-system/,
  https://wiki.hytaleservers.host/Plugin_Manifest

## Manual smoke test (dev)

Run before a release, on a throwaway server. Needs a dev store with the Hytale flag on (`GAME_CONNECTOR_HYTALE`
unset or `on`), a store age rating set, and a buyer account whose store username equals a Hytale account username.

1. **Server.** A machine with Java 25 (Temurin), at least 4 GB RAM (6 GB is comfortable), ~5 GB free disk
   (`Assets.zip` is ~3.3 GB plus worlds), UDP 5520 open. Download the server with the official `hytale-downloader`
   (needs a Hytale account that owns the game, OAuth device login) or copy `Server/` + `Assets.zip` from the launcher
   install. Start `java -XX:AOTCache=HytaleServer.aot -jar HytaleServer.jar --assets Assets.zip --disable-sentry`
   and authenticate with `/auth login device`.
2. **Plugin.** Copy `CrafterConnector-Hytale-1.1.0.jar` from the CI artifact (`connectors/hytale/`) to `mods/`,
   restart. Expect `[Crafter] Connector 1.1.0, data folder …` and `[Crafter] Not linked yet. …`. No warning about
   the plugin's target server version.
3. **Config.** In the data folder's `config.json` set `"apiUrl": "https://dev-api.crafter.net.tr"`, `"debug": true`,
   then `crafter reload`.
4. **Link.** dev-app.crafter.net.tr → the store → *Servers → Connect server* → Hytale → copy the code. On the server
   console: `crafter connect <CODE>`. Expect `[Crafter] Linked to store "<store>" (token cct_xxxx…)` and
   `[Crafter] Delivery started (token cct_xxxx…, transport websocket, online-only true).` and
   `[Crafter] Connected over WebSocket (capabilities [players, player_online, server_status]).` `crafter status`
   shows `transport: websocket`. The server shows as online in the panel within ~30 s. `state.json` exists; the full token appears nowhere in the console or `logs/`.
5. **Help text.** `crafter` without arguments lists `connect`, `status`, `reload` with readable
   descriptions. In game, `/crafter status` answers "Run this command on the server console".
6. **Product.** Create a test product on that server with the command `say crafter test {player_id} {player_name}`.
7. **Purchase.** Join the server with the Hytale account, buy the product on the dev storefront (test payment).
   Within ~2 s (pushed over the WebSocket): the `say` broadcast with your username, `[Crafter] Delivered
   cmd_…`. The order shows as delivered in the panel.
8. **Online-only.** Leave the server, buy again: nothing runs. Join: it runs within a few seconds.
9. **Unknown command.** A product with the command `nosuchcommand {player_id}`: nacked as `command_failed`, the order
   goes to *needs review*.
10. **Exactly once.** Restart the server right after a delivery: the command does not run again.
11. **Revoke.** Delete the server in the panel: one `[Crafter] The server token was revoked …` line, polling stops.
12. **Account link.** In game, `/crafter link`: a 6-character code and its expiry appear only in your chat (not in
    the console). Enter it on the store website while signed in; the account shows as linked. `/crafter link` again
    says the account is already linked. A product with `say {player_uuid}` prints your profile UUID.
13. **Fallback.** Block WebSocket to the API (e.g. a proxy without upgrade support, or point `apiUrl` at an HTTP-only
    reverse proxy): after three attempts `[Crafter] WebSocket unavailable after 3 attempts …`, `crafter status` shows
    `transport: http` and purchases still arrive. Unblock: within ~5 min `[Crafter] WebSocket is back; leaving HTTP
    mode.`
