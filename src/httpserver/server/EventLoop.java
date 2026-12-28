package httpserver.server;

import httpserver.config.VirtualServerConfig;
import httpserver.routing.Router;
import httpserver.session.SessionManager;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Single-threaded non-blocking event loop. The only class pair (with Connection)
 * that touches Selector / SocketChannel. Also polls pending jobs, such as CGI
 * processes, on the same thread.
 */
public class EventLoop implements PendingJobs {

    private static final long IDLE_SELECT_MS = 1000;
    private static final long JOB_SELECT_MS = 10;

    private final Selector selector;
    private final SessionManager sessions;
    private final long idleTimeoutMs;
    private final List<PendingJob> jobs = new ArrayList<>();

    private Router router;
    private volatile boolean running = false;

    public EventLoop(SessionManager sessions, long idleTimeoutMs) throws IOException {
        this.sessions = sessions;
        this.idleTimeoutMs = idleTimeoutMs;
        this.selector = Selector.open();
    }

    public void setRouter(Router router) {
        this.router = router;
    }

    /** Add a job. The event loop polls it until it finishes. */
    @Override
    public void schedule(PendingJob job) {
        jobs.add(job);
    }

    /** Open a listening channel for one host:port and start accepting on it. */
    public Listener listen(InetSocketAddress address, int port, List<VirtualServerConfig> servers) throws IOException {
        ServerSocketChannel channel = ServerSocketChannel.open();
        channel.socket().setReuseAddress(true);
        channel.socket().bind(address);
        channel.configureBlocking(false);
        Listener listener = new Listener(channel, port, servers);
        channel.register(selector, SelectionKey.OP_ACCEPT, listener);
        return listener;
    }

    public void run() {
        running = true;
        while (running) {
            try {
                // Short timeout while jobs run, so CGI output and exit are
                // noticed quickly without blocking the loop.
                long wait = jobs.isEmpty() ? IDLE_SELECT_MS : JOB_SELECT_MS;
                int ready = selector.select(wait);
                if (ready > 0) {
                    Set<SelectionKey> keys = selector.selectedKeys();
                    Iterator<SelectionKey> it = keys.iterator();
                    while (it.hasNext()) {
                        SelectionKey key = it.next();
                        it.remove();
                        try {
                            dispatch(key);
                        } catch (Exception e) {
                            // Isolate failure: drop just this connection's channel.
                            closeKey(key);
                        }
                    }
                }
                pollJobs();
                sweep();
            } catch (IOException e) {
                // A select() failure is exceptional; keep the server up by retrying.
                System.err.println("[eventloop] select error: " + e.getMessage());
            } catch (OutOfMemoryError oom) {
                System.err.println("[eventloop] out of memory, closing a connection to survive");
                closeOneConnection();
            } catch (RuntimeException e) {
                System.err.println("[eventloop] unexpected: " + e);
            }
        }
    }

    private void dispatch(SelectionKey key) throws IOException {
        Object att = key.attachment();
        if (att instanceof Listener listener) {
            if (key.isAcceptable()) accept(listener, key);
        } else if (att instanceof Connection c) {
            if (key.isReadable()) c.onReadable();
            else if (key.isWritable()) c.onWritable();
        }
    }

    private void accept(Listener listener, SelectionKey serverKey) throws IOException {
        ServerSocketChannel server = (ServerSocketChannel) serverKey.channel();
        SocketChannel client = server.accept();
        if (client == null) return; // spurious
        client.configureBlocking(false);
        Connection conn = new Connection(client, listener.port(),
                listener.maxBodySize(), router);
        SelectionKey clientKey = client.register(selector, SelectionKey.OP_READ, conn);
        conn.bindKey(clientKey);
    }

    /** Poll pending jobs, drop finished ones, and let them send responses. */
    private void pollJobs() {
        if (jobs.isEmpty()) return;
        // Snapshot the list: a finished job's callback may process a pipelined
        // request and schedule a new job while we are still iterating.
        for (PendingJob job : new ArrayList<>(jobs)) {
            if (!jobs.contains(job)) continue;
            try {
                if (job.poll()) jobs.remove(job);
            } catch (Exception e) {
                System.err.println("[eventloop] pending job failed: " + e);
                jobs.remove(job);
                try {
                    job.cancel();
                } catch (Exception ignored) { }
            }
        }
    }

    private void sweep() {
        long now = System.currentTimeMillis();
        for (SelectionKey key : new ArrayList<>(selector.keys())) {
            Object att = key.attachment();
            if (att instanceof Connection c) {
                if (!c.isClosed() && now - c.lastActivity() > idleTimeoutMs) {
                    c.close();
                }
            }
        }
        sessions.evictExpired(idleTimeoutMs * 4);
    }

    private void closeOneConnection() {
        for (SelectionKey key : selector.keys()) {
            if (key.attachment() instanceof Connection c) {
                c.close();
                return;
            }
        }
    }

    private void closeKey(SelectionKey key) {
        try {
            if (key.attachment() instanceof Connection c) c.close();
            key.channel().close();
        } catch (IOException ignored) { }
        key.cancel();
    }

    public void stop() { running = false; selector.wakeup(); }
}
