# LocalServer Architecture

A layered, responsibility-oriented walkthrough of the HTTP server in
[`src/httpserver/`](../src/httpserver/). The server is a **single-threaded,
event-driven (Java NIO) HTTP/1.1 server**: one thread touches every socket, and
the class design splits the work into five layers, each with one clear job.

---

## 1. Layered Responsibility Breakdown

```
┌─────────────────────────────────────────────────────────┐
│ BOOTSTRAP   Main → ConfigLoader/AppConfig → Server      │  runs once at startup
├─────────────────────────────────────────────────────────┤
│ EVENT CORE  EventLoop (Selector, accept, sweep)         │  the heart, 1 thread
├─────────────────────────────────────────────────────────┤
│ CONNECTION  Connection → RequestParser                  │  per-client state machine
├─────────────────────────────────────────────────────────┤
│ DOMAIN      HttpRequest / HttpResponse / HttpStatus     │  pure data, no I/O
├─────────────────────────────────────────────────────────┤
│ DISPATCH    Router → RouteConfig/ServerConfig           │  decides what to do
│             CGIHandler / error / Session* / Cookie      │  actually does it
└─────────────────────────────────────────────────────────┘
```

The OOP "contract" of every class — what it owns and what it must never do:

| Class | Owns | Must never |
|---|---|---|
| [`Main`](../src/httpserver/Main.java) | object wiring, lifecycle | do any request work |
| [`ConfigLoader`](../src/httpserver/ConfigLoader.java) | JSON → typed config + validation | run after startup |
| [`Server`](../src/httpserver/Server.java) | binding N ports of one logical server | handle requests |
| [`EventLoop`](../src/httpserver/EventLoop.java) | thread scheduling, accept, idle/session sweeps | parse or serve HTTP |
| [`Connection`](../src/httpserver/Connection.java) | per-client byte buffers + state machine | know HTTP semantics |
| [`RequestParser`](../src/httpserver/RequestParser.java) | bytes → request (or verdict) | touch sockets |
| [`HttpRequest`](../src/httpserver/HttpRequest.java) / [`HttpResponse`](../src/httpserver/HttpResponse.java) | request/response data + (de)serialization | do I/O or routing |
| [`Router`](../src/httpserver/Router.java) | strategy choice + all guards (403/404/405/413) | throw to the caller |
| [`ServerConfig`](../src/httpserver/ServerConfig.java) / [`RouteConfig`](../src/httpserver/RouteConfig.java) | declarative behavior per server/location | change at runtime (all fields `final`) |
| [`CGIHandler`](../src/httpserver/CGIHandler.java) | subprocess lifecycle + CGI protocol | block forever (hard 5s timeout) |
| [`error`](../src/httpserver/error.java) | always produce a valid error page | fail (falls back to built-in HTML) |
| [`SessionManager`](../src/httpserver/utils/SessionManager.java) / [`Session`](../src/httpserver/utils/Session.java) / [`Cookie`](../src/httpserver/utils/Cookie.java) | session state, cookie parse/build | know about routes |

Two invariants the whole design protects:

1. **One thread touches all sockets** — no locks in the request path
   (`ConcurrentHashMap` in the session store is used only as insurance, as the
   subject's tips advise).
2. **Every failure path still returns a valid HTTP response** — per-key
   exception isolation in the `EventLoop` loop, plus a catch-all in
   `Router.handle()` that answers 500.

---

## 2. Startup Flow (Bootstrap Layer)

```
main(args)
   │
   ├─► ConfigLoader.load(config.json)          fail fast → exit(1) on bad config
   │       └─► AppConfig → [ServerConfig → [RouteConfig…]]
   │
   ├─► new SessionManager()                    shared across all servers
   ├─► new Router(config, sessions)            shared across all servers
   │
   ├─► new EventLoop(router, sessions, 15s)    the ONLY thread, ONE Selector
   │
   ├─► for each ServerConfig:
   │       new Server(loop, sc)                binds one ServerSocketChannel
   │                                           per port, registers OP_ACCEPT
   │
   ├─► Runtime.addShutdownHook(...)            close servers → loop.stop()
   │
   └─► loop.run()                              blocks forever; the server "is" this call
```

Responsibility notes:

- [`Main`](../src/httpserver/Main.java) owns no logic itself; it only assembles
  objects. The idle timeout constant (15 s) is defined here and passed into the
  loop.
- [`ConfigLoader`](../src/httpserver/ConfigLoader.java) turns raw JSON into
  typed objects with defaults (`host=0.0.0.0`, `index=index.html`,
  `client_max_body_size=1 MB`) and startup validation: ports within 1–65535,
  redirect codes limited to 301/302, at most one `default: true` server.
- [`Server`](../src/httpserver/Server.java) is deliberately thin: for each port
  in `config.ports` it calls `loop.listen(host:port, config)`, so **one logical
  server can listen on many ports** and all of them are just channels in the
  same shared selector ("listen on multiple ports and instantiate multiple
  servers").
- Server selection is **port-based**: the `ServerConfig` is captured on the
  listening channel's key attachment, no Host-header virtual hosts.

---

## 3. The EventLoop Reactor

[`EventLoop`](../src/httpserver/EventLoop.java) implements the classic
**reactor pattern** — non-blocking scheduling of every socket on one thread.

Key mechanism — the **attachment trick**: every `SelectionKey` carries an object
describing what it is:

- a private `Listener` wrapper (this channel is a listening socket, tied to a
  `ServerConfig`), or
- a `Connection` (this channel is an accepted client socket).

```java
while (running) {
    selector.select(1000)              // block ≤1s until some socket is ready
    for each ready key:
        dispatch(key)                  // route by attachment type;
                                       // any exception → close just that key
    sweep()                            // every tick:
}                                      //   close connections idle > 15s,
                                       //   evict sessions idle > 4×15s
```

- `dispatch(key)`
  - attachment is `Listener` and `key.isAcceptable()` → `accept(...)`
  - attachment is `Connection` → `onReadable()` or `onWritable()`
- `accept(...)`: `serverSocketChannel.accept()`, set the client socket
  **non-blocking**, create `new Connection(client, listener.config, router)`,
  register it with `OP_READ` and the connection as attachment, then
  `conn.bindKey(clientKey)` so the connection can later change its own interest
  set.
- **Fault isolation**: an exception while dispatching one key only closes that
  connection's channel; the loop keeps serving everything else. Even an
  `OutOfMemoryError` triggers closing one connection to survive. A plain
  `IOException` from `select()` is logged and retried.
- `stop()` sets `running = false` and calls `selector.wakeup()` so the shutdown
  hook isn't blocked for the full 1 s select timeout.

---

## 4. The Connection Read/Write State Machine

[`Connection`](../src/httpserver/Connection.java) is the per-client state
machine. It buffers bytes; it never parses HTTP itself (`RequestParser` does)
and never decides what to serve (`Router` does).

State diagram (the interest-op set *is* the state):

```
                    bytes arrive / peer sends FIN
      ┌──────────────────────────────────────────────────┐
      │                                                  │
      ▼                                                  │
 ┌─────────┐  onReadable(): append to inbound,           │
 │ OP_READ │── RequestParser.parse(inbound) ──┬─ INCOMPLETE ── stay in OP_READ
 └─────────┘                                  │            (wait for more bytes)
      ▲                    COMPLETE ──────────┤
      │                                       │  Router.handle() → HttpResponse
      │                    ERROR ─────────────┤  → outbound.enqueue(toBuffer)
      │                    (400/413: enqueue  │  consume(bytesUsed) — keep any
      │                     error page too)   │  pipelined remainder, loop again
      │                                       ▼
      │                            outbound non-empty
      │                                       │
      │                                       ▼
      │                                 ┌──────────┐  onWritable(): channel.write(buf)
      │                                 │ OP_WRITE │── if buf.hasRemaining() → stay, wait
      │                                 └──────────┘     for next notification (no block)
      │                                       │
      │            all flushed, still keep-alive│      all flushed, closeAfterWrite
      └─────────────────────────────────────────┘                │
                                                                 ▼
                                                            close(): cancel key,
                                                            socket.close()
```

Transitions are recomputed by
[`updateInterest()`](../src/httpserver/Connection.java):

| Condition | Next interest |
|---|---|
| outbound queue non-empty | `OP_WRITE` (only now — registering it always would spin the selector) |
| outbound empty + `closeAfterWrite` | `close()` |
| outbound empty, clean | back to `OP_READ` |

Notable behaviors:

- **Keep-alive & HTTP pipelining**: `processBuffered()` is a *loop* — parse one
  complete request, route it, enqueue the response, `consume(res.consumedBytes)`
  from the inbound buffer, and try again — so several requests arriving in one
  read are all answered, and later requests on a kept-alive socket reuse the
  same `Connection` object.
- **Backpressure without blocking**: `onWritable()` returns as soon as a kernel
  send buffer is full; the selector re-notifies when the socket drains.
- **Hard input cap**: more than `client_max_body_size + 64 KB` in the inbound
  buffer short-circuits to a 413 and schedules close-after-write.
- `closeAfterWrite` is set when the client asked `Connection: close`, when the
  request was malformed/too large, or when router handling threw.

---

## 5. Router Dispatch Decision Order

[`Router`](../src/httpserver/Router.java) turns a `(ServerConfig, HttpRequest)`
pair into an `HttpResponse`. `handle()` wraps `route()` in a catch-all → 500,
so the event thread is never killed by dispatch logic.

Decision order inside `route()` — this exact sequence matters:

```
 1. path contains ".."                 → 403    (traversal guard on request target)
 2. server.matchRoute(path) == null    → 404
 3. method not in route.methods        → 405 + Allow header    (HEAD rides on GET;
                                                                 OPTIONS always ok;
                                                                 empty methods = GET/HEAD)
 4. route.isRedirect()                 → 301/302 + Location (+ tiny HTML body,
                                                                 empty for HEAD)
 5. resolveUnder(root, stripped path)  → 403 if the resolved file escapes the
                                         route's root (filesystem traversal guard)
 6. route.session                      → session response: Cookie.parseRequest →
                                         SessionManager.resolve → Set-Cookie if new
                                         → visit counter from Session.increment
 7. route.isCgi() && path ends cgiExt  → CGIHandler.run(script, PATH_INFO, req)
 8. switch (method):
      GET / HEAD  → serveStatic():
                      regular file          → 200 + Content-Type by extension
                      directory + index     → serve index (must stay under dir)
                      directory + directoryResponse → serve that file
                      directory + directoryListing  → generated HTML listing
                      otherwise             → 403 (listing denied) / 404
      POST        → route.upload ? handleUpload() : 405
                      multipart/form-data   → parse parts, sanitize filenames,
                                              write under dir, 201 {"saved":[…]}
                      raw body              → name from ?name= or "upload-<ts>", 201
      DELETE      → handleDelete(): regular file → delete, 201 {"deleted":…}
                      directory → 403; missing → 404
      other       → 501 Not Implemented
```

Supporting responsibilities:

- **Route matching** lives in
  [`ServerConfig.matchRoute()`](../src/httpserver/ServerConfig.java): nginx-style
  **longest-prefix** matching, boundary-safe (`/uploadx` does *not* match
  `/upload`; `/` is the catch-all).
- **Request framing** lives in
  [`RequestParser`](../src/httpserver/RequestParser.java): a pure static
  function `parse(data, maxBody) → Result`, where `Result` is a sum type
  (`INCOMPLETE` / `COMPLETE` + `consumedBytes` / `ERROR` + status code). It
  handles `\r\n\r\n` header termination, `Content-Length` bodies, and chunked
  transfer-encoding decoding, all enforced against `client_max_body_size`.
- **CGI** lives in
  [`CGIHandler`](../src/httpserver/CGIHandler.java): `ProcessBuilder("python3",
  script)` — no shell, so no command injection — with `PATH_INFO`,
  `QUERY_STRING`, `REQUEST_METHOD`, `CONTENT_LENGTH`, etc. in the environment,
  request body piped to stdin, output re-parsed (headers block + body,
  optional `Status:` header), CWD set to the script's directory, and a **5 s
  hard timeout** so a hanging script cannot freeze the single event thread.
- **Error pages** live in [`error`](../src/httpserver/error.java): a configured
  custom page (with `{{message}}` / `{{code}}` placeholder substitution) if
  present, otherwise built-in HTML — for 400/403/404/405/413/500.
- **Sessions** live in
  [`utils/`](../src/httpserver/utils/): `SessionManager` keeps an in-memory
  `ConcurrentHashMap` of `Session` objects keyed by a 32-hex-char `SecureRandom`
  id; `Cookie` is only header parse/serialize. Eviction is driven by the
  EventLoop's sweep, not by the Router.

---

## 6. End-to-End Request Timeline

The complete journey of one `GET /` on a keep-alive connection:

```
Browser                    port 8080            EventLoop          Connection        RequestParser       Router           HttpResponse
   │                          │                     │                  │                  │               │                 │
   │── TCP SYN ──────────────►│                     │                  │                  │               │                 │
   │                          │── OP_ACCEPT ───────►│                  │                  │               │                 │
   │                          │                     │─ accept() ──────►│                  │               │                 │
   │                          │                     │  new Connection(client,             │               │                 │
   │                          │                     │    Listener.config /* server */,    │               │                 │
   │                          │                     │    router); register OP_READ        │               │                 │
   │                          │                     │                  │                  │               │                 │
   │── "GET / HTTP/1.1\r\n…──►│                     │                  │                  │               │                 │
   │                          │                     │── onReadable()──►│                  │               │                 │
   │                          │                     │                  │─ append bytes ──►│               │                 │
   │                          │                     │                  │                  │ parse(data)   │                 │
   │                          │                     │                  │◄─ COMPLETE(req, ─│              │                 │
   │                          │                     │                  │    consumed) ────│              │                 │
   │                          │                     │                  │─ handle(server, req) ──────────►│                 │
   │                          │                     │                  │                  │  matchRoute → static index.html │
   │                          │                     │                  │◄─ HttpResponse(200, bytes) ─────│                 │
   │                          │                     │                  │─ toBuffer(keepAlive) ──────────────────────────►│  │
   │                          │                     │                  │◄─ ByteBuffer ──────────────────────────────────│  │
   │                          │                     │                  │ enqueue → OP_WRITE                            │  │
   │                          │                     │── onWritable()──►│                  │               │                 │
   │◄── "HTTP/1.1 200 …body" ─│◄────────────────────│◄─ channel.write ─│                  │               │                 │
   │                          │                     │                  │ flushed → OP_READ (keep-alive)                      │
   │                          │                     │                  │                  │               │                 │
   │── (next request, same socket → reuses this Connection; processBuffered loop) ────────│               │                 │
   │── Connection: close / idle > 15s ─────────────►│                  │ closeAfterWrite / sweep → close()                   │
```

Failure paths at a glance:

| Where it fails | Who answers | Status |
|---|---|---|
| bytes exceed `client_max_body_size` mid-read | `Connection` | 413, close after write |
| malformed request line / headers > 64 KB / bad chunk framing | `RequestParser` → `Connection` | 400 error page, close after write |
| route handler throws | `Router.handle` catch-all | 500 |
| anything thrown inside dispatch | `EventLoop` | connection dropped, loop survives |
| no activity for 15 s | `EventLoop.sweep()` | connection closed silently |

---

## 7. Configuration Model (how behavior maps to objects)

`config.json` (parsed by `ConfigLoader`) is the single source of runtime
behavior; the objects mirror it one-to-one:

```
AppConfig
 ├── error_pages: {400: "...", 404: "...", ...}      → consumed by error.build()
 └── servers: [ServerConfig]                          → one Server, one listener per port
       ├── name / host / ports[] / default            → binding identity
       ├── root / index / client_max_body_size        → server-wide defaults
       └── routes: [RouteConfig]                      → ordered location table, longest-prefix match
             ├── path, methods[]                      → 405 enforcement
             ├── root, index, directory_listing,
             │   directory_response                   → static serving knobs
             ├── cgi_extension                        → CGI mode
             ├── upload / session                     → POST-upload / session modes
             └── redirect, redirect_code              → redirect mode
```

The `Connection` is born holding the `ServerConfig` of the listener that
accepted it, so every later request on that socket is automatically dispatched
against the right server and route table — the config objects *are* the strategy
selection data.
