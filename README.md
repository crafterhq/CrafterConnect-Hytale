# Crafter Connector for Hytale

Delivers Crafter store purchases to a Hytale server. Protocol: backend `docs/architecture/game-connectors.md`
(catalog game `hytale`, platform `hytale`, identity type `hytale`, transport `http_poll`; backend flag
`GAME_CONNECTOR_HYTALE`).

## Requirements

- A Hytale dedicated server **0.7.7 or newer** (built and tested against `com.hypixel.hytale:Server:0.7.7`).
- Java 25 (the Hytale server requirement).
- Outbound HTTPS to the Crafter API.

## Install

1. Take `CrafterConnector-Hytale-<version>.jar` from the CI artifact (`connectors/hytale/`) or build it (see
   *Build*).
2. Copy the jar to the server's `mods/` folder and start (or restart) the server. The console shows
   `[Crafter] Connector 1.0.0, data folder <path>.` and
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

## Console commands

All of them are console-only (a player running them gets "Run this command on the server console").

| Command | What it does |
| --- | --- |
| `crafter connect <CODE>` | Link this server to a store with a link code from the panel (`XXXX-XXXX`, 15 min, single use). Running it again with a new code relinks; the old token stops working. |
| `crafter status` | Version, linked yes/no, token prefix, whether delivery runs, API URL |
| `crafter reload` | Re-read `config.json` and restart delivery |

## Config (`config.json` in the data folder)

Created with the defaults on first start. Edit it, then run `crafter reload`.

| Key | Default | Meaning |
| --- | --- | --- |
| `apiUrl` | `https://api.crafter.net.tr` | Crafter API base URL |
| `serverToken` | empty | Optional: paste a token instead of running `crafter connect` (wins over the saved one) |
| `pollIntervalSeconds` | `10` | Seconds between polls (min 5) |
| `onlineOnly` | `true` | Deliver only to players who are on the server |
| `commandDelayMs` | `250` | Pause between commands |
| `debug` | `false` | Verbose logs |

## Player identity

Hytale servers use identity type `hytale`: the command's player is the **buyer's Crafter store username**
(backend `player-identity.ts`; until Hytale exposes a stable account id the store does not link Hytale accounts).
Buyers must therefore use their Hytale username as their store username. The connector matches online players by
username, case-insensitively, and sends the online usernames as `players=` in online-only mode.

## Product commands

Commands run on the server console exactly as an admin would type them (a leading `/` is allowed). Variables filled
by the connector:

| Variable | Value |
| --- | --- |
| `{player_id}` | The buyer's identity (store username) |
| `{username}` | Live Hytale username if online, otherwise the identity |
| `{player_name}` | Live Hytale username (the command waits until the player is online) |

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

Same protocol behaviour as the C# connectors (`shared/Crafter.Connectors.Core`):

- `hello` on start, `heartbeat` every 30 s; polls `GET /plugin/v2/commands?limit=50&wait=0` every
  `pollIntervalSeconds`, with `players=<online usernames>` in online-only mode (empty when nobody is online).
- Commands run one at a time in creation order. Each run is recorded in `executed-commands.txt` (last 2000 ids)
  before it is acked, so a command never runs twice, also after a restart or a lost ack (a redelivered id is only
  acked again).
- Acks that fail to send are kept and sent before the next poll; API errors and `429` back off 5 s, doubling, up to
  5 min.
- `requireOnline` commands and commands using `{player_name}` wait (no ack) until the player is online.
- Nacks: `unsafe_variable` (a value with `"`, `'`, `;`, `\`, line breaks or control characters), `unknown_variable`,
  `command_failed` (unknown console command or the command threw), `connector_unsupported` (bridge connector actions),
  `player_identity_invalid`.
- `401` (server deleted or relinked elsewhere) stops polling after one error line; run `crafter connect` with a new
  code.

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

- `core/`: game-independent Java core (protocol client on `java.net.http.HttpClient`, delivery loop, templates,
  journal, config files, a small bundled JSON reader/writer). No third-party runtime dependencies, so nothing needs
  shading or relocating; everything lives in `tr.net.crafter.connector.*`. JUnit 5 tests run against a fake Crafter
  API on a local HTTP server (`com.sun.net.httpserver`) and mirror the C# core tests plus Hytale identity cases.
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
| Console commands | `getCommandRegistry().registerCommand(...)`, `AbstractCommandCollection` + `CommandBase.executeSync(CommandContext)`, `withRequiredArg(name, description, ArgTypes.STRING)`, `CommandContext.isPlayer()` / `sendMessage(Message.raw(...))` |
| Run a console command | `CommandManager.get().resolveCommand(name)`, `CommandManager.get().handleCommand(ConsoleSender.INSTANCE, line)` → `CompletableFuture<Void>` (same call as the server console) |
| Online players | `Universe.get().getPlayers()` → `PlayerRef.getUsername()` (backed by a concurrent map, safe off the world threads) |
| Server facts | `HytaleServer.get().getConfig().getServerName()` / `getMaxPlayers()`, `isBooted()`, `isShuttingDown()`, `ServerManager.get().getLocalOrPublicAddress()`, `HytaleServer.DEFAULT_PORT` |

Player join / quit events (`PlayerConnectEvent`, `PlayerDisconnectEvent` via `getEventRegistry()`) exist but are not
needed: the online list is read live every cycle, and the optional `player_join` / `player_left` protocol events are
not sent (same as the C# connectors). No scheduler is needed either: the delivery loop runs on its own daemon thread
and never blocks a world thread.

Not verifiable without a live server (see the smoke test): that command descriptions passed as plain text show up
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
2. **Plugin.** Copy `CrafterConnector-Hytale-1.0.0.jar` from the CI artifact (`connectors/hytale/`) to `mods/`,
   restart. Expect `[Crafter] Connector 1.0.0, data folder …` and `[Crafter] Not linked yet. …`. No warning about
   the plugin's target server version.
3. **Config.** In the data folder's `config.json` set `"apiUrl": "https://dev-api.crafter.net.tr"`, `"debug": true`,
   then `crafter reload`.
4. **Link.** dev-app.crafter.net.tr → the store → *Servers → Connect server* → Hytale → copy the code. On the server
   console: `crafter connect <CODE>`. Expect `[Crafter] Linked to store "<store>" (token cct_xxxx…)` and
   `[Crafter] Delivery started (token cct_xxxx…, poll every 10s, online-only true).` The server shows as online in the
   panel within ~30 s. `state.json` exists; the full token appears nowhere in the console or `logs/`.
5. **Help text.** `crafter` without arguments lists `connect`, `status`, `reload` with readable
   descriptions. In game, `/crafter status` answers "Run this command on the server console".
6. **Product.** Create a test product on that server with the command `say crafter test {player_id} {player_name}`.
7. **Purchase.** Join the server with the Hytale account, buy the product on the dev storefront (test payment).
   Within ~10 s: `[Crafter] 1 command(s) received.`, the `say` broadcast with your username, `[Crafter] Delivered
   cmd_…`. The order shows as delivered in the panel.
8. **Online-only.** Leave the server, buy again: nothing runs. Join: it runs within one poll.
9. **Unknown command.** A product with the command `nosuchcommand {player_id}`: nacked as `command_failed`, the order
   goes to *needs review*.
10. **Exactly once.** Restart the server right after a delivery: the command does not run again.
11. **Revoke.** Delete the server in the panel: one `[Crafter] The server token was revoked …` line, polling stops.
