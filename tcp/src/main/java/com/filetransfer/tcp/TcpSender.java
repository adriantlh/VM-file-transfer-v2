package com.filetransfer.tcp;

import com.filetransfer.core.Chunk;
import com.filetransfer.core.HashUtil;
import com.filetransfer.core.Logger;
import com.filetransfer.core.PeerAddress;
import com.filetransfer.core.TransferMetadata;
import com.filetransfer.core.TransferRequest;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

public class TcpSender implements Closeable {

    private final PeerAddress peer;
    private Socket socket;
    private ObjectOutputStream oos;

    public TcpSender(PeerAddress peer) {
        this.peer = peer;
    }

    private static final int MAX_CONNECT_ATTEMPTS = 5;
    private static final long RETRY_DELAY_MS = 2000;

    public void connect() throws IOException {
        IOException lastException = null;
        for (int attempt = 1; attempt <= MAX_CONNECT_ATTEMPTS; attempt++) {
            try {
                socket = new Socket();
                socket.connect(new InetSocketAddress(peer.getHost(), peer.getTcpPort()), 5000);
                oos = new ObjectOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                oos.flush(); // flush OOS header so receiver's OIS can initialize
                return;
            } catch (IOException e) {
                lastException = e;
                if (socket != null) {
                    try { socket.close(); } catch (IOException ignored) {}
                    socket = null;
                }
                Logger.warn("TCP connect attempt " + attempt + "/" + MAX_CONNECT_ATTEMPTS
                        + " to " + peer + " failed: " + e.getMessage());
                if (attempt < MAX_CONNECT_ATTEMPTS) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted during connect retry", ie);
                    }
                }
            }
        }
        throw lastException;
    }

    public void sendFile(TransferRequest request) throws IOException {
        if (oos == null) {
            throw new IllegalStateException("connect() must be called before sendFile()");
        }

        java.io.File file = request.getSourceFile();
        int chunkSize = request.getChunkSizeBytes();
        boolean compress = request.isCompress();

        // Optionally GZIP-compress the file into a temp copy before chunking.
        // The temp file is deleted in the finally block regardless of outcome.
        Path tempCompressed = null;
        try {
            if (compress) {
                tempCompressed = Files.createTempFile(".gz-send-", ".tmp");
                try (FileInputStream fis = new FileInputStream(file);
                     OutputStream out = new GZIPOutputStream(
                             Files.newOutputStream(tempCompressed))) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = fis.read(buf)) != -1) out.write(buf, 0, n);
                }
                file = tempCompressed.toFile();
            }

            long fileSize = file.length();
            int totalChunks = fileSize == 0 ? 0 : (int) Math.ceil((double) fileSize / chunkSize);
            String md5 = HashUtil.md5Hex(file);

            TransferMetadata meta = new TransferMetadata(
                    request.getEffectiveFileName(), fileSize, totalChunks, chunkSize,
                    request.getProtocol(), md5, compress, chunkSize);

            oos.writeObject(meta.serialize());
            oos.flush();

            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buf = new byte[chunkSize];
                int seq = 0;
                int n;
                while ((n = fis.read(buf)) != -1) {
                    byte[] data = new byte[n];
                    System.arraycopy(buf, 0, data, 0, n);
                    oos.writeObject(new Chunk(seq++, data, n));
                    oos.flush();
                }
            }
        } finally {
            if (tempCompressed != null) {
                try { Files.deleteIfExists(tempCompressed); } catch (IOException ignored) {}
            }
        }

        Logger.info("TCP sent: " + request.getEffectiveFileName()
                + (compress ? " [gzip]" : "") + " -> " + peer);
    }

    @Override
    public void close() {
        if (oos != null) {
            try { oos.close(); } catch (IOException ignored) {}
        }
        if (socket != null && !socket.isClosed()) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }
}
