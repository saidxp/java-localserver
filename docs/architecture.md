# LocalServer Architecture

A layered, responsibility-oriented walkthrough of the HTTP server in
[`src/httpserver/`](../src/httpserver/). The server is a **single-threaded,
event-driven (Java NIO) HTTP/1.1 server**: one thread touches every socket, and
the class design splits the work into five layers, each with one clear job.

---

## 1. Layered Responsibility Breakdown

```mermaid
flowchart TB
    subgraph BOOTSTRAP["BOOTSTRAP - runs once at startup"]
        Main["Main"] --> ConfigLoader["ConfigLoader / AppConfig"] --> Server["Server"]
    end
    subgraph EVENT["EVENT CORE - the heart, 1 thread"]
        EventLoop["EventLoop<br/>Selector, accept, sweep"]
    end
    subgraph CONN["CONNECTION - per-client state machine"]
        Connection["Connection"] --> RequestParser["RequestParser"]
    end
    subgraph DOMAIN["DOMAIN - pure data, no I/O"]
        Http["HttpRequest / HttpResponse / HttpStatus"]
    end
    subgraph DISPATCH["DISPATCH - decides what to do and does it"]
        Router["Router -> RouteConfig / VirtualServerConfig"]
        Handlers["CgiHandler / ErrorPageHandler / Session* / Cookie"]
        Router --> Handlers
    end
    BOOTSTRAP --> EVENT --> CONN --> DOMAIN --> DISPATCH
```

The OOP "contract" of every class — what it owns and what it must never do:

| Class | Owns | Must never |
|---|---|---|
| [`Main`](../src/httpserver/Main.java) | object wiring, lifecycle | do any request work |
| [`ConfigLoader`](../src/httpserver/config/ConfigLoader.java) | JSON → typed config + validation | run after startup |
| [`ListenerGroup`](../src/httpserver/server/ListenerGroup.java) / [`Listener`](../src/httpserver/server/Listener.java) | binding one listening channel per unique port, holding the virtual servers for that port | handle requests |
| [`EventLoop`](../src/httpserver/server/EventLoop.java) | thread scheduling, accept, idle/session sweeps, polling pending jobs | parse or serve HTTP |
| [`Connection`](../src/httpserver/server/Connection.java) | per-client byte buffers + state machine | know HTTP semantics |
| [`RequestParser`](../src/httpserver/http/RequestParser.java) | bytes → request (or verdict) | touch sockets |
| [`HttpRequest`](../src/httpserver/http/HttpRequest.java) / [`HttpResponse`](../src/httpserver/http/HttpResponse.java) / [`ResponseWriter`](../src/httpserver/http/ResponseWriter.java) | request/response data + (de)serialization | do I/O or routing |
| [`Router`](../src/httpserver/routing/Router.java) | strategy choice + all guards (403/404/405/413) | throw to the caller |
| [`VirtualServerConfig`](../src/httpserver/config/VirtualServerConfig.java) / [`RouteConfig`](../src/httpserver/config/RouteConfig.java) | declarative behavior per server/location | change at runtime (all fields `final`) |
| [`CgiHandler`](../src/httpserver/handler/CgiHandler.java) / [`CgiJob`](../src/httpserver/handler/CgiJob.java) | CGI protocol + one running child process | block the event loop (polled; 5 s timeout) |
| [`ErrorPageHandler`](../src/httpserver/handler/ErrorPageHandler.java) | always produce a valid error page | fail (falls back to built-in HTML) |
| [`SessionManager`](../src/httpserver/session/SessionManager.java) / [`Session`](../src/httpserver/session/Session.java) / [`Cookie`](../src/httpserver/session/Cookie.java) | session state, cookie parse/build | know about routes |

Two invariants the whole design protects:

1. **One thread touches all sockets** — no locks in the request path
   (`ConcurrentHashMap` in the session store is used only as insurance, as the
   subject's tips advise).
2. **Every failure path still returns a valid HTTP response** — per-key
   exception isolation in the `EventLoop` loop, plus a catch-all in
   `Router.dispatch(...)` that answers 500.

---

## 2. Startup Flow (Bootstrap Layer)

```mermaid
flowchart TD
    MAIN["main(args)"] --> LOAD["ConfigLoader.load(config.json)<br/>fail fast -> exit(1) on bad config"]
    LOAD --> APP["AppConfig -> [VirtualServerConfig -> [RouteConfig...]]"]
    MAIN --> SM["new SessionManager()<br/>shared across all servers"]
    MAIN --> LOOP["new EventLoop(sessions, 15s)<br/>the ONLY thread, ONE Selector"]
    MAIN --> ROUTER["new Router(config, sessions, metrics, loop)<br/>shared across all servers"]
    MAIN --> SERVERS["new ListenerGroup(loop, config)"]
    SERVERS --> BIND["binds one ServerSocketChannel<br/>per unique port, registers OP_ACCEPT"]
    MAIN --> HOOK["Runtime.addShutdownHook(...)<br/>close listeners -> loop.stop()"]
    MAIN --> RUN["loop.run()<br/>blocks forever; the server 'is' this call"]
```

Responsibility notes:

- [`Main`](../src/httpserver/Main.java) owns no logic itself; it only assembles
  objects. The idle timeout constant (15 s) is defined here and passed into the
  loop.
- [`ConfigLoader`](../src/httpserver/config/ConfigLoader.java) turns raw JSON into
  typed objects with defaults (`host=0.0.0.0`, `index=index.html`,
  `client_max_body_size=1 MB`) and startup validation: ports within 1–65535,
  redirect codes limited to 301/302, at most one `default: true` server.
- [`ListenerGroup`](../src/httpserver/server/ListenerGroup.java) is deliberately
  thin: for each unique port in the config it calls `loop.listen(address,
  port, group)`, so **one logical server can listen on many ports** and all of
  them are just channels in the same shared selector ("listen on multiple
  ports and instantiate multiple servers").
- Server selection uses the **port and the `Host` header**: each `Listener`
  holds the virtual servers for its port, and `Router.resolveServer(port,
  host)` picks the matching host, then the default server.

---

## 3. The EventLoop Reactor

[`EventLoop`](../src/httpserver/server/EventLoop.java) implements the classic
**reactor pattern** — non-blocking scheduling of every socket on one thread.

Key mechanism — the **attachment trick**: every `SelectionKey` carries an object
describing what it is:

- a private `Listener` wrapper (this channel is a listening socket, tied to a
  virtual servers for that port), or
- a `Connection` (this channel is an accepted client socket).

```java
while (running) {
    selector.select(1000)              // block ≤1s until some socket is ready
                                       // (10 ms while a CGI job runs)
    for each ready key:
        dispatch(key)                  // route by attachment type;
                                       // any exception → close just that key
    pollJobs()                         // poll CGI jobs, send finished replies
    sweep()                            // every tick:
}                                      //   close connections idle > 15s,
                                       //   evict sessions idle > 4×15s
```

- `dispatch(key)`
  - attachment is `Listener` and `key.isAcceptable()` → `accept(...)`
  - attachment is `Connection` → `onReadable()` or `onWritable()`
- `pollJobs()`: calls `poll()` on each pending `PendingJob`. A `CgiJob` checks
  the child process, drains ready stdout/stderr bytes, and sends the response
  through its callback when done. A finished job is removed from the list.
- `accept(...)`: `serverSocketChannel.accept()`, set the client socket
  **non-blocking**, create `new Connection(client, listener.port(), listener.maxBodySize(), router)`,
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

[`Connection`](../src/httpserver/server/Connection.java) is the per-client state
machine. It buffers bytes; it never parses HTTP itself (`RequestParser` does)
and never decides what to serve (`Router` does).

State diagram (the interest-op set *is* the state):

```mermaid
stateDiagram-v2
    [*] --> OP_READ
    OP_READ --> OP_READ: INCOMPLETE - wait for more bytes
    OP_READ --> OP_WRITE: COMPLETE or ERROR - handle route, enqueue response
    note right of OP_READ
        onReadable(): append bytes to inbound,
        RequestParser.parse(inbound)
        ERROR (400/413): enqueue error page too
    end note
    OP_WRITE --> OP_WRITE: onWritable() - partial write, buf.hasRemaining()
    OP_WRITE --> OP_READ: all flushed and keep-alive
    OP_WRITE --> Closed: all flushed and closeAfterWrite
    note right of OP_WRITE
        onWritable(): channel.write(buf)
        stay and wait for the next notification
    end note
    Closed: close(): cancel key, socket.close()
    Closed --> [*]
```

Transitions are recomputed by
[`updateInterest()`](../src/httpserver/server/Connection.java):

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
- **One read and one write per select**: `onReadable()` does one `read()` and
  `onWritable()` does one `write()`. If more data or space is ready, the
  selector calls again on the next turn.
- **Backpressure without blocking**: `onWritable()` returns as soon as a kernel
  send buffer is full; the selector re-notifies when the socket drains.
- **Hard input cap**: more than `client_max_body_size + 64 KB` in the inbound
  buffer short-circuits to a 413 and schedules close-after-write.
- `closeAfterWrite` is set when the client asked `Connection: close`, when the
  request was malformed/too large, or when router handling threw.

---

## 5. Router Dispatch Decision Order

[`Router`](../src/httpserver/routing/Router.java) turns a `(port, HttpRequest)`
pair into an `HttpResponse`. `dispatch()` wraps `route()` in a catch-all → 500,
so the event thread is never killed by dispatch logic. Normal routes answer at
once through a callback. A CGI route returns a `CgiJob`; the event loop polls
it, and the callback runs later with the response.

Decision order inside `route()` — this exact sequence matters:

```mermaid
flowchart TD
    START["route(): exact order matters"] --> D1{"1. path contains '..'?"}
    D1 -->|yes| E403["403 - traversal guard on request target"]
    D1 -->|no| D2{"2. server.matchRoute(path) == null?"}
    D2 -->|yes| E404["404"]
    D2 -->|no| D3{"3. method not in route.methods?"}
    D3 -->|yes| E405["405 + Allow header<br/>HEAD rides on GET; OPTIONS always ok;<br/>empty methods = GET/HEAD"]
    D3 -->|no| D4{"4. route.isRedirect()?"}
    D4 -->|yes| RED["301/302 + Location<br/>(+ tiny HTML body, empty for HEAD)"]
    D4 -->|no| D5{"5. resolveUnder(root, stripped path)<br/>escapes route root?"}
    D5 -->|yes| E403
    D5 -->|no| D6{"6. route.session?"}
    D6 -->|yes| SES["session response:<br/>Cookie.parseRequest -> SessionManager.resolve<br/>-> Set-Cookie if new<br/>-> visit counter from Session.increment"]
    D6 -->|no| D7{"7. route.isCgi() && path ends cgiExt?"}
    D7 -->|yes| CGI["CgiHandler starts a CgiJob;<br/>the event loop polls it and answers later"]
    D7 -->|no| M{"8. switch (method)"}
    M -->|"GET / HEAD"| ST["serveStatic():<br/>regular file -> 200 + Content-Type by extension<br/>directory + index -> serve index (must stay under dir)<br/>directory + directoryResponse -> serve that file<br/>directory + directoryListing -> generated HTML listing<br/>otherwise -> 403 (listing denied) / 404"]
    M -->|"POST"| UP{"route.upload?"}
    UP -->|no| E405
    UP -->|yes| UPH["handleUpload():<br/>multipart/form-data -> parse parts, sanitize filenames,<br/>write under dir, 201 saved<br/>raw body -> name from ?name= or upload-ts, 201"]
    M -->|"DELETE"| DEL["handleDelete():<br/>regular file -> delete, 200 OK<br/>directory -> 403; missing -> 404"]
    M -->|"other"| E501["501 Not Implemented"]
```

Supporting responsibilities:

- **Route matching** lives in
  [`Router.matchRoute()`](../src/httpserver/routing/Router.java): nginx-style
  **longest-prefix** matching, boundary-safe (`/uploadx` does *not* match
  `/upload`; `/` is the catch-all).
- **Request framing** lives in
  [`RequestParser`](../src/httpserver/http/RequestParser.java): a pure static
  function `parse(data, maxBody) → Result`, where `Result` is a sum type
  (`INCOMPLETE` / `COMPLETE` + `consumedBytes` / `ERROR` + status code). It
  handles `\r\n\r\n` header termination, `Content-Length` bodies, and chunked
  transfer-encoding decoding, all enforced against `client_max_body_size`.
- **CGI** lives in
  [`CgiHandler`](../src/httpserver/handler/CgiHandler.java) and
  [`CgiJob`](../src/httpserver/handler/CgiJob.java): `ProcessBuilder` starts
  `python3` or `perl` with the script — no shell, so no command injection —
  with `PATH_INFO`, `QUERY_STRING`, `REQUEST_METHOD`, `CONTENT_LENGTH`, etc. in
  the environment, the request body in a temp file fed to stdin, and CWD set to
  the script's directory. `CgiJob` is a `PendingJob`: the event loop polls it
  each turn, reads only output bytes that are ready (`available()`), and checks
  the exit code without waiting. The output is re-parsed (headers block + body,
  optional `Status:` header). No reader threads are used. A **5 s timeout**
  kills a hanging script, and output over 4 MB is killed and answered with
  500. While a job runs, its connection stops reading and other clients go on.
- **Error pages** live in [`ErrorPageHandler`](../src/httpserver/handler/ErrorPageHandler.java): a configured
  custom page (with `{{message}}` / `{{code}}` placeholder substitution) if
  present, otherwise built-in HTML — for 400/403/404/405/413/500.
- **Sessions** live in
  [`session/`](../src/httpserver/session/): `SessionManager` keeps an in-memory
  `ConcurrentHashMap` of `Session` objects keyed by a 32-hex-char `SecureRandom`
  id; `Cookie` is only header parse/serialize. Eviction is driven by the
  EventLoop's sweep, not by the Router.

---

## 6. End-to-End Request Timeline

The complete journey of one `GET /` on a keep-alive connection:

```mermaid
sequenceDiagram
    participant B as Browser
    participant P as port 8080
    participant L as EventLoop
    participant C as Connection
    participant R as RequestParser
    participant T as Router
    participant S as HttpResponse

    B->>P: TCP SYN
    P->>L: OP_ACCEPT
    L->>C: accept() - new Connection(client, listener.port(), listener.maxBodySize(), router)<br/>register OP_READ
    B->>P: GET / HTTP/1.1 ...
    P->>L: readable
    L->>C: onReadable()
    C->>R: append bytes, parse(data)
    R-->>C: COMPLETE(req, consumed)
    C->>T: dispatch(port, req, callback)
    T->>T: matchRoute -> static index.html
    T-->>C: HttpResponse(200, bytes)
    C->>S: ResponseWriter.write(resp, keepAlive)
    S-->>C: ByteBuffer
    C->>C: enqueue -> OP_WRITE
    L->>C: onWritable()
    C->>P: channel.write(buf)
    P-->>B: HTTP/1.1 200 ... body
    C->>C: flushed -> OP_READ (keep-alive)
    Note over B,C: Next request on the same socket reuses this Connection<br/>(processBuffered loop)
    Note over B,C: Connection: close or idle > 15s -> closeAfterWrite / sweep -> close()
```

Failure paths at a glance:

| Where it fails | Who answers | Status |
|---|---|---|
| bytes exceed `client_max_body_size` mid-read | `Connection` | 413, close after write |
| malformed request line / headers > 64 KB / bad chunk framing | `RequestParser` → `Connection` | 400 error page, close after write |
| route handler throws | `Router.dispatch` catch-all | 500 |
| anything thrown inside dispatch | `EventLoop` | connection dropped, loop survives |
| no activity for 15 s | `EventLoop.sweep()` | connection closed silently |

---

## 7. Configuration Model (how behavior maps to objects)

`config.json` (parsed by `ConfigLoader`) is the single source of runtime
behavior; the objects mirror it one-to-one:

```mermaid
flowchart LR
    APP["AppConfig"] --> EP["error_pages: 400, 404, ...<br/>consumed by error.build()"]
    APP --> SRV["servers: [VirtualServerConfig]<br/>one Listener per port, virtual servers grouped by port"]
    SRV --> ID["name / host / ports[] / default<br/>binding identity"]
    SRV --> DEF["root / index / client_max_body_size<br/>server-wide defaults"]
    SRV --> ROUTES["routes: [RouteConfig]<br/>ordered location table, longest-prefix match"]
    ROUTES --> RM["path, methods[]<br/>405 enforcement"]
    ROUTES --> SSN["root, index, directory_listing,<br/>directory_response<br/>static serving knobs"]
    ROUTES --> CGIM["cgi_extension<br/>CGI mode"]
    ROUTES --> UPL["upload / session<br/>POST-upload / session modes"]
    ROUTES --> RDM["redirect, redirect_code<br/>redirect mode"]
```

The `Connection` is born holding the port of the listener that accepted it, so
every later request on that socket is dispatched against the right virtual
server (by `Host` header, then default) and route table — the config objects
*are* the strategy selection data.
