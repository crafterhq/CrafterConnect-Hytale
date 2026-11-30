# Changelog

## 1.1.0

- WebSocket protocol 3 (#673): pushes instead of polling, `hello` / `welcome` with resume of unconfirmed acks, `ping`
  every 25 s and dead-socket detection, ack batches confirmed by `response`, replayed commands deduped by the journal
  and an in-flight set, close codes handled as specified (4001 stop, 4003, 4004, 4008, 4009, 4013, 4029), jittered
  backoff.
- Automatic HTTP long-poll fallback (`wait=25`) after 3 failed handshakes or close 4004; the WebSocket is probed every
  5 min and takes over after the running long poll.
- Capabilities `players`, `player_online`, `server_status`: player join / quit / snapshot events (online-only push)
  and answers to `players.list`, `player.online`, `server.status`.
- `/crafter link [code]` for players (#674): in-game link code for the store website, or claim a website code.
- Linked buyers: `hytale_uuid` identity matched by profile UUID, new `{player_uuid}` variable.
- `crafter status` shows the transport. Connect now registers protocol 3 (`transport: ws`).

## 1.0.0

- First release for Hytale servers 0.7.7+ (Java 25): link with `crafter connect <CODE>` on the console, HTTP polling,
  `{player_id}` / `{username}` / `{player_name}` variables, online-only mode by Hytale username, ack / nack with a
  local journal (a command never runs twice), heartbeat, `crafter status`, `crafter reload`.
