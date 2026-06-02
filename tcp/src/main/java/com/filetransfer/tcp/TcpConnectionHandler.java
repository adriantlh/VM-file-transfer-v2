package com.filetransfer.tcp;

import com.filetransfer.core.Chunk;
import com.filetransfer.core.HashUtil;
import com.filetransfer.core.Logger;
import com.filetransfer.core.TransferEvent;
import com.filetransfer.core.TransferMetadata;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

public class TcpConnectionHandler implements Runnable {

    /** Absolute upper bound on a single chunk's data length (8 MB). */
    private static final int MAX_CHUNK_BYTES = 8 * 1024 * 1024;

    private final Socket socket;
    private final Path outputDir;
    private final Consumer<TransferEvent> onEvent;

    public TcpConnectionHandler(Socket socket, Path outputDir) {
        this(socket, outputDir, null);
    }

    public TcpConnectionHandler(Socket socket, Path outputDir,
                                 Consumer<TransferEvent> onEvent) {
        this.socket = socket;
        this.outputDir = outputDir;
        this.onEvent = onEvent;
    }

    private void fireEvent(TransferEvent ev) {
        if (onEvent != null) onEvent.accept(ev);
    }

    @Override
    public void run() {
        Path tempFile = null;
        String fileName = "unknown";
        String peerIp = socket.getInetAddress().getHostAddress();
        TransferMetadata meta = null;
        long startMs = System.currentTimeMillis();
        try (ObjectInputStream ois =
                     new ObjectInputStream(new BufferedInputStream(socket.getInputStream()))) {

            String metaLine = (String) ois.readObject();
            meta = TransferMetadata.deserialize(metaLine);
            fileName = meta.getFileName();

            tempFile = Files.createTempFile(outputDir, ".transfer-", ".tmp");

            try (java.io.OutputStream out =
                         Files.newOutputStream(tempFile, StandardOpenOption.WRITE)) {
                for (int i = 0; i < meta.getTotalChunks(); i++) {
                    Chunk chunk = (Chunk) ois.readObject();
                    if (chunk.getLength() > MAX_CHUNK_BYTES) {
                        throw new IOException("Chunk " + i + " length " + chunk.getLength()
                                + " exceeds maximum of " + MAX_CHUNK_BYTES + " bytes");
                    }
                    out.write(chunk.getData(), 0, chunk.getLength());
                }
            }

            verifyMd5(tempFile, meta);

            // Decompress GZIP payload if the sender flagged it.
            if (meta.isCompressed()) {
                Path decompressed = Files.createTempFile(outputDir, ".decomp-", ".tmp");
                try (GZIPInputStream gzis = new GZIPInputStream(Files.newInputStream(tempFile));
                     OutputStream out = Files.newOutputStream(decompressed)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = gzis.read(buf)) != -1) out.write(buf, 0, n);
                }
                Files.deleteIfExists(tempFile);
                tempFile = decompressed;
            }

            Path dest = resolveDestination(outputDir, fileName);
            atomicMove(tempFile, dest);
            tempFile = null;
            long durationMs = System.currentTimeMillis() - startMs;
            Logger.info("TCP received: " + dest.getFileName()
                    + " | " + formatSize(meta.getFileSizeBytes())
                    + " | " + durationMs + " ms | integrity OK");
            fireEvent(new TransferEvent(TransferEvent.Kind.RECV_OK, fileName, peerIp,
                    meta.getProtocol(), meta.getFileSizeBytes(), ""));

        } catch (IOException | ClassNotFoundException e) {
            Logger.error("TCP transfer failed for " + fileName, e);
            fireEvent(new TransferEvent(TransferEvent.Kind.RECV_FAIL, fileName, peerIp,
                    meta != null ? meta.getProtocol() : com.filetransfer.core.Protocol.TCP,
                    0, e.getMessage()));
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (IOException ignored) {}
            }
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    private static void verifyMd5(Path file, TransferMetadata meta) throws IOException {
        String expected = meta.getFileMd5();
        if (expected.isEmpty()) return;
        String actual = HashUtil.md5Hex(file);
        if (!actual.equals(expected)) {
            throw new IOException("MD5 mismatch for " + meta.getFileName()
                    + ": expected=" + expected + " actual=" + actual);
        }
        Logger.info("MD5 verified: " + meta.getFileName());
    }

    private static void atomicMove(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path resolveDestination(Path dir, String fileName) throws IOException {
        // Normalise separators so "dir/sub\file.txt" works cross-platform.
        String normalised = fileName.replace('\\', '/');
        Path dest = dir.resolve(normalised).normalize();

        // Reject path-traversal attempts (e.g. "../../etc/passwd").
        if (!dest.startsWith(dir.normalize())) {
            throw new IOException("Path traversal rejected: " + fileName);
        }

        // Create intermediate directories for nested transfers (e.g. "mydir/sub/file.txt").
        Files.createDirectories(dest.getParent());

        if (!Files.exists(dest)) {
            return dest;
        }
        String base = dest.getFileName().toString();
        int dot = base.lastIndexOf('.');
        String ts = "_" + System.currentTimeMillis();
        if (dot >= 0) {
            return dest.getParent().resolve(base.substring(0, dot) + ts + base.substring(dot));
        }
        return dest.getParent().resolve(base + ts);
    }
}
