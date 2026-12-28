# Architecture: how a request travels through the server

The server runs one process and one thread. It speaks HTTP/1.1 with the JDK
only (`java.nio`). This file follows one request from the network to the reply.

## The path in short

1. The browser sends bytes to `host:port`.
2. A server socket listens on that port.
3. One `Selector` wakes up and sees the new connection.
4. `accept()` makes a `SocketChannel`. It is non-blocking.
5. A `Connection` object is made and stored on the selection key.
6. The key waits in the `Selector` until bytes arrive (`OP_READ`).
7. `onReadable()` reads the bytes into the inbound buffer.
8. `RequestParser` builds an `HttpRequest`, or asks for more bytes.
9. `Router` chooses the route: redirect, CGI, upload, delete, session, static file.
10. The route makes the bytes and an `HttpResponse`.
11. The bytes wait in the outbound queue and go out on `OP_WRITE`.
12. Keep-alive: keep the channel open, or close it after the write.

## Diagram

```mermaid
flowchart TD
    A[Browser sends a request to host:port] --> B[Server socket listens on the port<br/>ListenerGroup.java]
    B --> C[One Selector wakes up<br/>EventLoop.run]
    C --> D[accept makes a SocketChannel, non-blocking<br/>EventLoop.accept]
    D --> E[A Connection object is made and stored on the key<br/>Connection.java]
    E --> F[The key waits in the Selector, OP_READ]
    F --> G[onReadable reads bytes into the inbound buffer]
    G --> H{RequestParser: complete request?}
    H -- INCOMPLETE --> F
    H -- COMPLETE --> I[Router.dispatch picks the route<br/>Router.java]
    I --> J[Route makes an HttpResponse<br/>HttpResponse.java]
    J --> K[Bytes wait in the outbound queue, sent on OP_WRITE]
    K --> L{Keep-alive?}
    L -- yes --> F
    L -- no --> M[Close the channel]
```

## What is stored per connection

`Connection` holds the state of one client:

- `SocketChannel channel` — the TCP channel.
- `VirtualServerConfig server` — which server (and so which root, routes and limits) for this request.
- `Router router` — shared, the same object for every client.
- `ByteArrayOutputStream inbound` — bytes read but not used yet.
- `Deque<ByteBuffer> outbound` — responses that are not fully sent.
- `long lastActivity` — used by `sweep()` to close idle clients.
- `boolean closeAfterWrite`, `closing` — the state of the connection.
- `PendingJob pendingJob`, `waitingForJob` — the CGI job this connection waits for, if any.

The `Connection` object is the attachment of the `SelectionKey`. So the
`Selector` is the table of open connections: one key, one connection.

## Steps in detail

### 1. Start

`Main.main` reads `config.json` with `ConfigLoader`. It checks the config and
stops if the config is bad (fail fast). Then it makes one `SessionManager`, one
`ServerMetrics`, one `EventLoop`, one `Router`, and one `ListenerGroup` that
binds one listener for each port in the config.

### 2. Listen

`ListenerGroup` binds one channel for each port in the config, then calls
`EventLoop.listen`. The channel is set to non-blocking and registered with
`OP_ACCEPT`. The attachment is a small `Listener` object that holds the
virtual servers for that port. The `Host` header then picks the virtual server.

### 3. The one thread

`EventLoop.run` is the only loop:

```
while (running) {
    select(1000)        // wait for ready keys, wake every second
                        // (10 ms while a CGI job runs)
    for each ready key: dispatch(key)
    pollJobs()          // poll pending CGI jobs, send finished replies
    sweep()             // close idle clients, drop old sessions
}
```

`dispatch` looks at the attachment:

- `Listener` and `isAcceptable` -> `accept()`
- `Connection` and `isReadable` -> `onReadable()`
- `Connection` and `isWritable` -> `onWritable()`

One exception in one key closes only that channel. The loop keeps running.

### 4. Accept and store

`accept` takes the new `SocketChannel`, sets it non-blocking, makes a
`Connection`, registers it with `OP_READ`, and gives the connection its key.
From now on the client is stored in the selector.

### 5. Read

`onReadable` does one read of up to 8192 bytes per select. It appends the
bytes to `inbound`. If the buffer is larger than the body limit plus a margin,
it sends 413 and closes. Then it calls `processBuffered`. If more bytes are
ready, the selector calls `onReadable` again.

### 6. Parse

`processBuffered` loops while the inbound buffer has bytes:

- `INCOMPLETE` — wait for more bytes. The loop stops.
- `ERROR` — send the error page (`ErrorPageHandler.java`) and close.
- `COMPLETE` — take the `HttpRequest`, call the router, queue the reply, and
  remove only the bytes of that request. The rest stays for pipelining. For a
  CGI route the router starts a `CgiJob`; the reply comes later from
  `pollJobs()`, and the connection stops reading until it arrives.

### 7. Route

`Router.handle(int port, HttpRequest)` (and `Router.dispatch(...)`) chooses one handler by the longest matching
route prefix:

```mermaid
flowchart TD
    H["Router.handle(int port, HttpRequest)<br/>longest-prefix route match"] --> M{"Method check<br/>and route kind"}
    M -->|"route has a redirect"| R["moved -> 301"]
    M -->|"route has a CGI extension"| C["CgiHandler starts a CgiJob;<br/>the event loop polls it"]
    M -->|"POST to an upload route"| U["write the body to a file"]
    M -->|"DELETE"| D["delete the file"]
    M -->|"/session"| S["read or set the session cookie"]
    M -->|"anything else"| F["static file, index file,<br/>or directory listing"]
```

Before the handler, the router checks the method against the route's
`methods`, and builds the 403, 404 or 405 error page when needed.

### 8. Make the reply

Handlers return an `HttpResponse`: status, headers, body bytes. `ResponseWriter.write(...)`
writes the status line and headers, adds `Content-Length` (or the chunked
framing), and adds the body. The router passes a callback: it runs at once for
normal routes, and from the event loop for a CGI job. `CgiJob` reads only the
output bytes that are ready, so no reader thread is used.

### 9. Write

The buffer gets in the `outbound` queue. The key is set to `OP_WRITE` only
while the queue is not empty. `onWritable` does one write per select, of what
the socket takes. A short write keeps the buffer and tries again later, so a
slow client never stops the thread.

### 10. Keep-alive or close

If the request is HTTP/1.1 with keep-alive, the channel stays open and the key
goes back to `OP_READ`. If not, `closeAfterWrite` is set and the channel closes
after the bytes are out. `sweep()` also closes clients with no activity for
15 seconds, and drops sessions older than four times that.

## Step-by-step trace: code, kernel, memory

Every line of code, what the OS or Java does, and what changes in memory.

| # | Code | What the layer does | State after |
| --- | --- | --- | --- |
| 1 | `ServerSocketChannel.open()` | Java asks the kernel for a socket | a socket exists: not bound, not listening |
| 2 | `channel.socket().bind(address)` | kernel: marks the socket LISTEN, makes an accept queue (backlog, ~50 by default) | port 8080 is open. The kernel answers SYNs. `ss -lnt` shows `LISTEN` |
| 3 | `configureBlocking(false)` | sets `O_NONBLOCK` on the socket | calls on this socket never sleep |
| 4 | `register(selector, OP_ACCEPT, new Listener(...))` | the selector keeps 3 things: channel, events, attachment | the selector watches 1 channel. A `Listener` object holds the virtual servers for that port |
| 5 | `select(1000)` | kernel: "which watched sockets are ready? sleep up to 1 s" | the thread is parked in the kernel. No CPU used |
| 6 | client connects (outside this code) | kernel: SYN -> SYN-ACK -> ACK. The connection goes into the accept queue. The listener becomes readable | the queue has 1 item; `Recv-Q` in `ss` shows 1; `select` returns 1 |
| 7 | `it.next(); it.remove();` | the selector gives the ready key; `remove()` clears it from the ready set | you hold the **listening** key |
| 8 | `key.attachment() instanceof Listener` | reads the label stored in step 4 | "this is a listening socket of server (name)" |
| 9 | `key.isAcceptable()` | asks if `OP_ACCEPT` is ready | `true` |
| 10 | `server.accept()` | kernel: take 1 connection out of the queue | a **new** `SocketChannel`; the queue is now 0; the client has its own socket |
| 11 | `client.configureBlocking(false)` | non-blocking on the new socket too | the loop can never hang on this client |
| 12 | `new Connection(client, listener.port(), listener.maxBodySize(), router)` | your object: channel + server + router + 2 empty buffers | heap: 1 `Connection`, `inbound` empty, `outbound` empty |
| 13 | `client.register(selector, OP_READ, conn)` | the selector adds this channel, watches "readable", label = the `Connection` | the selector has 2 keys: listener + this client |
| 14 | `conn.bindKey(clientKey)` | the connection keeps its key, to change interest later | `conn.key = clientKey` |
| 15 | loop -> `select(1000)` again | kernel waits; the client sends `GET / HTTP/1.1...`; the client key becomes readable | `select` returns 1 |
| 16 | `dispatch`: `att instanceof Connection` -> `key.isReadable()` | true | |
| 17 | `channel.read(tmp)` | kernel: copy bytes from the socket receive buffer into the `ByteBuffer` | returns e.g. 78; the socket buffer is empty |
| 18 | `inbound.write(chunk)` | the `ByteArrayOutputStream` grows | `inbound` = 78 bytes of text |
| 19 | `n < READ_CHUNK` -> `break` | no more bytes waiting now | |
| 20 | `processBuffered()` | `data = inbound.toByteArray()` | a copy of the 78 bytes |
| 21 | `RequestParser.parse(data, maxBody)` | finds `\r\n\r\n`, splits the request line and headers, reads `Content-Length`, builds an `HttpRequest` | `COMPLETE` + request + `consumedBytes` |
| 22 | `req.keepAlive()` | checks the version and the `Connection:` header | `true` |
| 23 | `router.dispatch(port, req, callback)` | longest route prefix match, method check, then file / upload / session; a CGI route starts a `CgiJob` and answers later | an `HttpResponse`: status 200 + body (or a pending CGI job) |
| 24 | `ResponseWriter.write(resp, keepAlive)` | builds `HTTP/1.1 200 OK` + headers + body into one `ByteBuffer` | a ready-to-send `ByteBuffer` |
| 25 | `enqueue(buf)` | adds it to `outbound` | `outbound` has 1 item |
| 26 | `consume(consumedBytes)` | drops the used bytes, keeps the rest (pipelining) | `inbound` is empty, or holds request 2 |
| 27 | `updateInterest()` | `outbound` not empty -> `key.interestOps(OP_WRITE)` | the selector watches this key for **write** |
| 28 | next `select` | kernel: the send buffer has room -> the key is writable | `select` returns 1 |
| 29 | `channel.write(buf)` | kernel: copy from your buffer to the socket send buffer | returns 512 (full); the network card sends it |
| 30 | `buf.hasRemaining()`? | `false` -> `outbound.poll()` | `outbound` is empty |
| 31 | `updateInterest()` | queue empty, no close -> back to `OP_READ` | the key watches read again; the loop repeats from step 5 |
| 32 | if `keepAlive == false` | `closeAfterWrite = true`; after the flush `close()` runs `key.cancel()` + `channel.close()` | the kernel sends FIN and frees the socket and the queue slot |

### Four points that are easy to lose

1. The selector holds **two** kinds of keys: the listening key (label `Listener`) and the client keys (label `Connection`). Same selector, same thread.
2. `select` is the only place the thread sleeps. All other work is short.
3. `read` and `write` can be partial. That is why the buffers and the `interestOps` switch exist.
4. The kernel keeps data in 3 places you never see: the accept queue, the socket receive buffer, the socket send buffer. Your code only sees copies.

## Limits: what the code caps, and what it does not

There is **no limit on requests per client** in the code. One TCP connection
can carry many requests. The loop in `Connection.processBuffered` repeats while
the buffer holds complete requests:

```java
private void processBuffered() {
    while (!closing) {                     // no counter, no maximum
        ...
        case COMPLETE: {
            ...
            enqueue(ResponseWriter.write(resp, keepAlive));
            consume(res.consumedBytes);    // drop 1 request, keep the rest
            break;

```

So one connection: request 1, reply 1, request 2, reply 2, ... until the client
closes, sends `Connection: close`, sends bad bytes, or stays idle for 15 s
(`sweep()`). If the client sends 3 requests in one `write` (pipelining),
`consume` keeps request 2 and 3 in `inbound` and the `while` loop parses them
in the same `onReadable()` call.

### Where the number 50 comes from

Not from this project. The code calls `bind` with no backlog argument:

```java
channel.socket().bind(address);   // EventLoop.listen, line 43
```

Java then uses its default backlog, 50. The kernel uses that number for the
**accept queue** of this **one listening socket**. The queue holds connections
that finished the TCP handshake but are not yet taken by `accept()`. It is not
per connection, not per client, and not a request limit. `ss -lnt` shows the
queue in `Recv-Q`.

The 50 in `Makefile` is different: `stress.py 3000 50` means 50 parallel test
clients. It is a test setting, not a server limit.

### Limits that do exist

| Limit | Where | Value | Scope |
| --- | --- | --- | --- |
| Request body size | `Connection.maxBody` | `client_max_body_size` from `config.json` | one request |
| Buffered bytes | `Connection.onReadable` | `maxBody + 64 KB` -> 413 | one connection |
| Read call size | `READ_CHUNK` | 8192 bytes | one `read`, not a cap |
| Idle time | `EventLoop.sweep` | 15 s | one connection |
| Accept queue | kernel, from `bind` | 50 by default | one listening socket |
| Connections at once | none in the code | - | the kernel and memory decide |

## Files

| Step | File |
| --- | --- |
| Start the process and read `config.json` | `Main.java` |
| Bind one listening socket for each port | `ListenerGroup.java` |
| Run the one thread, accept clients, dispatch events | `EventLoop.java` |
| Hold one client: buffers, state, keep-alive | `Connection.java` |
| Turn raw bytes into an `HttpRequest` | `RequestParser.java` |
| Choose the route and build the answer | `Router.java` |
| Make the status line, headers and body | `HttpResponse.java` |
| Send an error page | `ErrorPageHandler.java` |
