package httpserver.server;

import httpserver.http.HttpRequest;
import httpserver.http.HttpResponse;
import httpserver.http.HttpStatus;
import httpserver.http.RequestParser;
import httpserver.http.ResponseWriter;
import httpserver.routing.Router;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Per-client connection state: non-blocking read/write buffers, keep-alive,
 * HTTP pipelining, and the transition to PROCESSING via Router.
 */
public class Connection {

    private static final int READ_CHUNK = 8192;

    private final SocketChannel channel;
    private final int port;
    private final long maxBody;
    private final Router router;

    private SelectionKey key;

    private final ByteArrayOutputStream inbound = new ByteArrayOutputStream();
    private final Deque<ByteBuffer> outbound = new ArrayDeque<>();

    private long lastActivity = System.currentTimeMillis();
    private boolean closeAfterWrite = false;
    private boolean closing = false;
    private boolean waitingForJob = false;
    private boolean inDispatch = false;
    private boolean peerClosed = false;
    private PendingJob pendingJob = null;

    public Connection(SocketChannel channel, int port, long maxBody, Router router) {
        this.channel = channel;
        this.port = port;
        this.maxBody = maxBody;
        this.router = router;
    }

    public void bindKey(SelectionKey key) {
        this.key = key;
    }

    public long lastActivity() { return lastActivity; }

    /**
     * Called by the event loop when this channel is OP_READ. Does one read
     * per select; if more bytes are ready, the selector calls again.
     */
    public void onReadable() throws IOException {
        ByteBuffer tmp = ByteBuffer.allocate(READ_CHUNK);
        int n = channel.read(tmp);
        if (n > 0) {
            lastActivity = System.currentTimeMillis();
            tmp.flip();
            byte[] chunk = new byte[tmp.remaining()];
            tmp.get(chunk);
            inbound.write(chunk);
            // Hard cap: headers + body can't exceed maxBody plus a margin.
            if (inbound.size() > maxBody + 64 * 1024) {
                enqueue(ResponseWriter.write(routerError(HttpStatus.PAYLOAD_TOO_LARGE), false));
                closeAfterWrite = true;
                updateInterest();
                return;
            }
        } else if (n == -1) {
            // Peer closed (EOF). Do not refresh lastActivity on EOF, so the
            // idle sweep can still reclaim a stuck connection as a fallback.
            peerClosed = true;
            if (inbound.size() == 0) {
                close();
                return;
            }
        } else {
            // n == 0: no bytes available right now; nothing to do.
            updateInterest();
            return;
        }

        processBuffered();

        // Peer closed and we still hold unconsumed (incomplete) bytes: no
        // more data will ever arrive, so stop waiting and close.
        if (peerClosed && !closing && inbound.size() > 0) {
            close();
            return;
        }
        // Peer closed and every request is handled with no pending job: close.
        if (peerClosed && !closing && !waitingForJob && outbound.isEmpty() && !closeAfterWrite) {
            close();
            return;
        }
        updateInterest();
    }

    /** Try to consume every complete request currently buffered (pipelining). */
    private void processBuffered() {
        while (!closing && !closeAfterWrite && !waitingForJob) {
            byte[] data = inbound.toByteArray();
            if (data.length == 0) return;

            RequestParser.Result res = RequestParser.parse(data, maxBody);
            switch (res.status) {
                case INCOMPLETE:
                    return; // wait for more bytes
                case ERROR:
                    enqueue(ResponseWriter.write(routerError(res.errorStatus), false));
                    closeAfterWrite = true; // malformed / too large: close after reply
                    inbound.reset();
                    return;
                case COMPLETE: {
                    HttpRequest req = res.request;
                    boolean keepAlive = req.keepAlive() && !peerClosed;
                    // Drop the bytes this request consumed, keep any pipelined remainder.
                    consume(res.consumedBytes);
                    waitingForJob = true;
                    inDispatch = true;
                    try {
                        pendingJob = router.dispatch(port, req, resp -> onResponse(resp, keepAlive));
                    } catch (Exception e) {
                        waitingForJob = false;
                        pendingJob = null;
                        enqueue(ResponseWriter.write(routerError(HttpStatus.INTERNAL_SERVER_ERROR), false));
                        closeAfterWrite = true;
                        return;
                    } finally {
                        inDispatch = false;
                    }
                    if (waitingForJob) return; // CGI job runs on the event loop
                    if (!keepAlive) return;    // connection ends after the reply
                    continue;                  // handle a pipelined request
                }
            }
        }
    }

    /**
     * Router callback. It runs inside dispatch() for a ready response, or
     * from the event loop when a CGI job finishes.
     */
    private void onResponse(HttpResponse resp, boolean keepAlive) {
        if (closing) return;
        pendingJob = null;
        waitingForJob = false;
        enqueue(ResponseWriter.write(resp, keepAlive));
        if (!keepAlive || peerClosed) closeAfterWrite = true;
        if (!inDispatch) {
            processBuffered();
            updateInterest();
        }
    }

    /**
     * Called by the event loop when this channel is OP_WRITE. Does one write
     * per select; the selector calls again while the socket has room.
     */
    public void onWritable() throws IOException {
        lastActivity = System.currentTimeMillis();
        if (!outbound.isEmpty()) {
            ByteBuffer buf = outbound.peek();
            channel.write(buf);
            if (!buf.hasRemaining()) {
                outbound.poll();
            }
        }
        updateInterest();
    }

    private void enqueue(ByteBuffer buffer) {
        outbound.add(buffer);
    }

    private void consume(long count) {
        byte[] remaining = inbound.toByteArray();
        int from = (int) Math.min(count, remaining.length);
        byte[] tail = new byte[remaining.length - from];
        System.arraycopy(remaining, from, tail, 0, tail.length);
        inbound.reset();
        inbound.write(tail, 0, tail.length);
    }

    private HttpResponse routerError(HttpStatus status) {
        return router.error(status, status.reason());
    }

    /** Recompute the interest set for this connection's key. */
    private void updateInterest() {
        if (closing || key == null || !key.isValid()) return;
        if (!outbound.isEmpty()) {
            key.interestOps(SelectionKey.OP_WRITE);
        } else if (waitingForJob) {
            key.interestOps(0); // no reads while a CGI job runs
        } else if (closeAfterWrite) {
            close();
        } else {
            key.interestOps(SelectionKey.OP_READ);
        }
    }

    public void close() {
        closing = true;
        waitingForJob = false;
        if (pendingJob != null) {
            pendingJob.cancel();
            pendingJob = null;
        }
        try {
            if (key != null) key.cancel();
        } catch (Exception ignored) { }
        try {
            channel.close();
        } catch (IOException ignored) { }
    }

    public boolean isClosed() { return closing; }
}
