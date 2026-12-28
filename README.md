# LocalServer

A from-scratch **HTTP/1.1 server in Java**, built only on the JDK (`java.nio` +
`java.net`) — no Netty/Jetty/Grizzly, **one process, one thread**, event-driven.
It serves static content, runs Python CGI, accepts file uploads, handles
cookies/sessions, enforces limits, and answers every required error status.

## Quick start

```bash
make test      # build, start the server, run the full test suite (39 checks), stop it
make stress    # 3000-request load test: availability + JVM RSS signal
make run       # run in the foreground on the ports from config.json
make help      # list all targets
```

Manual run:

```bash
make build
java -cp out httpserver.Main config.json
# then: curl http://localhost:8080/   (also :8081 and, for the second server, :9090)
```

## Architecture (one thread, event-driven)

```mermaid
flowchart TD
    Main --> ConfigLoader["ConfigLoader<br/>parse + validate config.json"]
    Main --> EventLoop["one shared EventLoop<br/>a single Selector on a single thread"]
    EventLoop --> Listeners["ListenerGroup / Listener<br/>one listening ServerSocketChannel<br/>per port (OP_ACCEPT)"]
    EventLoop --> Connection["Connection<br/>per-client non-blocking state machine<br/>(OP_READ / OP_WRITE)"]
    Main --> Router["Router"]
    Router --> redirect["redirect"]
    Router --> CgiHandler["CgiHandler"]
    Router --> upload["upload"]
    Router --> delete["delete"]
    Router --> session["session"]
    Router --> static["static"]
```

The single blocking point is `selector.select()`, the Java/NIO analogue of
`epoll_wait()`. It wakes when any registered channel is ready; we then accept new
clients or pump bytes for existing ones. Nothing blocks per-client, so one thread
multiplexes every port and connection.

Key classes (package `httpserver`):

| File | Responsibility |
|------|----------------|
| `Main.java` | Entry point: load/validate config, start servers, run loop, clean shutdown |
| `EventLoop.java` | Single-thread `Selector` loop; accept/dispatch; idle sweep; never-crash guards |
| `ListenerGroup.java` / `Listener.java` | Bind one listening channel for each unique port on the shared loop; hold the virtual servers for that port |
| `Connection.java` | Non-blocking per-client read/write buffers, keep-alive, pipelining, timeouts |
| `RequestParser.java` | Incremental HTTP parse: headers, Content-Length, **chunked** decode, 413 |
| `HttpRequest.java` / `HttpResponse.java` / `ResponseWriter.java` | Request/response models + HTTP/1.1 serialization |
| `Router.java` | Route match, method checks (405), redirect, static, dir index/listing, upload, delete, session |
| `CgiHandler.java` / `CgiJob.java` | Starts `.py` (python3) or `.pl` (perl) CGI; the event loop polls the job and reads its output without blocking (`PATH_INFO`, stdin body, output headers, 5 s timeout) |
| `ErrorPageHandler.java` | Error pages 400/403/404/405/413/500 (custom file or built-in default) |
| `config/ConfigLoader.java`, `ConfigValidator.java`, `ConfigMapper.java`, `AppConfig`, `VirtualServerConfig`, `RouteConfig` | Configuration model |
| `config/JsonParser.java` | Dependency-free JSON parser for `config.json` |
| `session/Cookie.java`, `session/Session.java`, `session/SessionManager.java` | Cookie parsing + server-side sessions |

## Requirement coverage

| Subject requirement | Where / how |
|---------------------|-------------|
| Never crash | Every handler is wrapped; a bad connection only closes itself. `EventLoop` catches `IOException`/`RuntimeException`/`OOM`. Test: server survives malformed + oversized + 300 concurrent. |
| Timeout long requests | Idle connections closed after 15 s (`EventLoop.sweep`); CGI job killed after 5 s (`CgiJob`). |
| Multiple ports + multiple servers | `config.json` main server on `8080`+`8081`; second server on `9090`. |
| One process, one thread | A single `EventLoop` thread drives all `Selector`s. |
| GET, POST, DELETE | `Router` handles all three (plus HEAD). |
| File uploads | `POST` to an `upload:true` route — raw body or `multipart/form-data` saved to disk. |
| Cookies and sessions | `/session` sets a `SESSIONID` cookie and tracks per-session visit counts in memory. |
| Error pages 400/403/404/405/413/500 | `ErrorPageHandler.java` + `error_pages/`. |
| Event-driven non-blocking I/O | `Selector` + non-blocking `SocketChannel`s. |
| Chunked and unchunked requests | `RequestParser` decodes both framings. |
| Correct HTTP status | Statuses set throughout (`HttpStatus`). |
| CGI via `ProcessBuilder` | `CgiHandler` starts `python3` or `perl` with the script, sets `PATH_INFO`, runs with the script dir as CWD; the event loop polls the `CgiJob` for output. |
| Config: host/ports/default/errors/body-limit/routes | `config.json` (see below). |

## Configuration

`config.json` describes `servers` (each with `host`, `ports[]`, `default`,
`root`, `index`, `client_max_body_size`, and `locations[]`) and global
`error_pages`. Each location may set `methods`, `root`, `index`,
`directory_listing`, `directory_response`, `cgi_extension`, `upload`, `session`,
`redirect`, `redirect_code`. Validation runs at startup and exits on error.
No regex is required.

## Testing

- `tests/run_tests.py` — 39 functional checks (static, 404/405/413/400/403,
  redirect, directory listing, CGI GET+POST, HEAD, raw & multipart upload,
  DELETE, chunked request, keep-alive, second server, sessions, 300-way
  concurrency). Exits non-zero on any failure.
- `tests/stress.py` — load + availability (target ≥ 99.5%) and a JVM-RSS
  leak signal. Run a few rounds; RSS should plateau (it does), not climb.
- With `siege` installed, the subject's stress command works too:
  `siege -c50 -b -t30s http://127.0.0.1:8080/`

## Notes & limitations

- **CGI runs as a polled job on the event loop.** No reader threads and no
  blocking wait. The loop starts the script, polls it (select timeout 10 ms
  while a job runs), and reads only output bytes that are ready. The job is
  killed after 5 s or when its output passes 4 MB. While a script runs, its
  connection waits and does not block other clients.
- Output bodies are always `Content-Length` delimited (chunked is only decoded on
  requests, as required).
- Sessions are in-memory (lost on restart) and evicted when idle.
- `www/uploads/` is runtime data; `make clean` removes test artifacts there.
