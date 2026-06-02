package com.filetransfer.tcp;

import com.filetransfer.core.Logger;
import com.filetransfer.core.TransferEvent;

import java.io.Closeable;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class TcpReceiver implements Closeable {

    private final int port;
    private final Path outputDir;
    private final Consumer<TransferEvent> onEvent;
    private ServerSocket serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public TcpReceiver(int port, Path outputDir) {
        this(port, outputDir, null);
    }

    public TcpReceiver(int port, Path outputDir, Consumer<TransferEvent> onEvent) {
        this.port = port;
        this.outputDir = outputDir;
        this.onEvent = onEvent;
    }

    public void listen() throws IOException {
        serverSocket = new ServerSocket(port);
        running.set(true);
        Logger.info("TcpReceiver listening on port " + port);

        while (running.get()) {
            Socket client;
            try {
                client = serverSocket.accept();
            } catch (IOException e) {
                if (running.get()) {
                    Logger.error("TCP accept error", e);
                }
                break;
            }
            Thread t = new Thread(new TcpConnectionHandler(client, outputDir, onEvent));
            t.setDaemon(true);
            t.setName("tcp-conn-" + client.getRemoteSocketAddress());
            t.start();
        }
    }

    @Override
    public void close() throws IOException {
        running.set(false);
        if (serverSocket != null && !serverSocket.isClosed()) {
            serverSocket.close();
        }
    }
}
