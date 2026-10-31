import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetAddress;

/**
 * Stage 1 — Basic TCP server.
 *
 * Scope of this stage, on purpose:
 *   - Create a listening socket.
 *   - Block in accept() waiting for ONE client at a time.
 *   - Print the connected client's address and port.
 *   - Do NOT read or write any data yet (that is Stage 2).
 *
 * One thread (the main thread) does everything. It blocks inside accept().
 */ 
public class TcpServer {

    // Port to listen on. Using 8081 to avoid clashing with anything on 8080.
    private static final int PORT = 0101;

    public static void main(String[] args) {
        // << socket listing >> 
        try (ServerSocket serverSocket = new ServerSocket(PORT)) {

            // At this point the OS already has a listening socket bound to
            // PORT and in the LISTEN state. The constructor combined
            // socket() + bind() + listen() for us. // {<=>} 
            InetAddress bound = serverSocket.getInetAddress();
            System.out.println("Server listening on " + bound.getHostAddress()
                    + ":" + PORT + "  (backlog=" + serverSocket.getReceiveBufferSize() + ")");
            System.out.println("Waiting for a client to connect... (blocked in accept())");

            // Infinite accept loop: handle one connection per iteration.
            // accept() BLOCKS the main thread until an inbound connection
            // completes its TCP handshake.
            while (true) {

                // s is a NEW, DISTINCT socket object — this is the client
                // connection, not the listening socket. (Analogy: the new fd
                // returned by accept() in C.)
                Socket clientSocket = serverSocket.accept();

                // We only reached this line because a client connected.
                InetAddress clientAddr = clientSocket.getInetAddress();
                int clientPort = clientSocket.getPort();

                System.out.println("Client connected: "
                        + clientAddr.getHostAddress() + ":" + clientPort);
                System.out.println("   remote = " + clientSocket.getRemoteSocketAddress());

                // Stage 1 stops here: no read(), no write().
                // We close the client socket so we can loop back and accept
                // the next connection cleanly (avoids leaking the fd).
                clientSocket.close();
            }

        } catch (IOException e) {
            // An IO error on the listening socket (e.g. port already in use)
            // lands here. For Stage 1 we just report it and exit.
            System.err.println("Server I/O error: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
