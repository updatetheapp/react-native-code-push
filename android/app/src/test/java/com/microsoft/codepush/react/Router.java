package com.microsoft.codepush.react;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Stands between the app and a server, and can lose the connections that are open, as a router does after a while.
// Neither side hears of it. A new connection works.
class Router implements AutoCloseable {
    private final ServerSocket entry = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
    private final Set<Socket> lost = ConcurrentHashMap.newKeySet();
    // Of the app. The app closes them, or they stay.
    final Set<Socket> open = ConcurrentHashMap.newKeySet();

    Router(int serverPort) throws IOException {
        startThread(() -> {
            while (true) {
                Socket app = entry.accept();
                Socket server = new Socket("127.0.0.1", serverPort);
                open.add(app);
                startThread(() -> forward(app, server, app));
                startThread(() -> forward(server, app, app));
            }
        });
    }

    int getPort() {
        return entry.getLocalPort();
    }

    void loseConnections() {
        lost.addAll(open);
    }

    private void forward(Socket from, Socket to, Socket app) throws IOException {
        byte[] bytes = new byte[8192];
        InputStream in = from.getInputStream();
        OutputStream out = to.getOutputStream();
        try {
            for (int count = in.read(bytes); count != -1; count = in.read(bytes)) {
                if (!lost.contains(app)) {
                    out.write(bytes, 0, count);
                }
            }
        } finally {
            if (from == app) {
                open.remove(app);
            }
            to.close();
        }
    }

    private interface Work {
        void run() throws IOException;
    }

    private static void startThread(Work work) {
        Thread thread = new Thread(() -> {
            try {
                work.run();
            } catch (IOException e) {
                // The connection is closed.
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public void close() throws IOException {
        entry.close();
        for (Socket app : open) {
            app.close();
        }
    }
}
