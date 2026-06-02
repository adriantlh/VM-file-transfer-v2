package com.filetransfer.udp;

import com.filetransfer.core.HashUtil;
import com.filetransfer.core.Logger;
import com.filetransfer.core.TransferEvent;
import com.filetransfer.core.TransferMetadata;

import java.io.Closeable;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.nio.ByteBuffer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.BitSet;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.CRC32;

public class UdpReceiver implements Closeable {

    /** Max UDP payload: 64 KB data + 16 bytes header overhead. */
    private static final int MAX_DATAGRAM = 65536 + 16 + 4;

    /** Incomplete transfers idle longer than this are discarded. */
    private static final long TRANSFER_TIMEOUT_MS = 60_000;

    private final int port;
    private final Path outputDir;
    private final Consumer<TransferEvent> onEvent;
    private DatagramSocket socket;
    private volatile boolean running = false;
    private ScheduledExecutorService timeoutScheduler;

    /**
     * Active transfers keyed on the sender's "ip:port" string.
     * A single sender sends chunks from one DatagramSocket (fixed source port) per file,
     * so this key uniquely identifies the in-progress transfer.
     */
    private final Map<String, TransferState> activeTransfers = new ConcurrentHashMap<>();

    public UdpReceiver(int port, Path outputDir) {
        this(port, outputDir, null);
    }

    public UdpReceiver(int port, Path outputDir, Consumer<TransferEvent> onEvent) {
        this.port = port;
        this.outputDir = outputDir;
        this.onEvent = onEvent;
    }

    private void fireEvent(TransferEvent ev) {
        if (onEvent != null) onEvent.accept(ev);
    }

    public void listen() throws IOException {
        socket = new DatagramSocket(port);
        running = true;
        timeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "udp-timeout-reaper");
            t.setDaemon(true);
            return t;
        });
        timeoutScheduler.scheduleAtFixedRate(this::reapStalledTransfers, 10, 10, TimeUnit.SECONDS);
        Logger.info("UdpReceiver listening on port " + port);

        byte[] buf = new byte[MAX_DATAGRAM];
        while (running) {
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(pkt);
            } catch (IOException e) {
                if (running) {
                    Logger.error("UDP receive error", e);
                }
                continue;
            }

            String senderKey = pkt.getAddress().getHostAddress() + ":" + pkt.getPort();
            int len = pkt.getLength();

            if (len < 4) {
                Logger.warn("UDP packet too short from " + senderKey);
                continue;
            }

            ByteBuffer bb = ByteBuffer.wrap(buf, 0, len);
            int seqNum = bb.getInt();

            if (seqNum == -1) {
                // Metadata packet
                byte[] metaBytes = new byte[len - 4];
                bb.get(metaBytes);
                handleMetadata(senderKey, new String(metaBytes, "UTF-8"));
            } else {
                // Data chunk: checksum(8) + length(4) + data(N)
                if (len < 4 + 8 + 4) {
                    Logger.warn("Malformed UDP data packet (too short) seq=" + seqNum
                            + " from " + senderKey);
                    continue;
                }
                long checksum = bb.getLong();
                int chunkLen = bb.getInt();
                if (bb.remaining() < chunkLen) {
                    Logger.warn("Truncated UDP chunk seq=" + seqNum + " from " + senderKey);
                    continue;
                }
                byte[] chunkData = new byte[chunkLen];
                bb.get(chunkData);
                handleChunk(senderKey, seqNum, checksum, chunkData, chunkLen);
            }
        }
    }

    // -----------------------------------------------------------------------

    private void handleMetadata(String senderKey, String metaLine) {
        try {
            TransferMetadata meta = TransferMetadata.deserialize(metaLine);
            Path tmp = Files.createTempFile(outputDir, ".udp-transfer-", ".tmp");
            RandomAccessFile raf = new RandomAccessFile(tmp.toFile(), "rw");
            if (meta.getFileSizeBytes() > 0) {
                raf.setLength(meta.getFileSizeBytes());
            }
            TransferState state = new TransferState(meta, tmp, raf);
            activeTransfers.put(senderKey, state);
            Logger.info("UDP receiving: " + meta.getFileName()
                    + " (" + meta.getTotalChunks() + " chunks) from " + senderKey);

            // Edge case: zero-chunk (empty) file completes immediately.
            if (meta.getTotalChunks() == 0) {
                finalizeTransfer(senderKey, state);
            }
        } catch (IOException e) {
            Logger.error("Failed to init UDP transfer from " + senderKey, e);
        }
    }

    private void handleChunk(String senderKey, int seqNum, long checksum,
                              byte[] chunkData, int chunkLen) {
        TransferState state = activeTransfers.get(senderKey);
        if (state == null) {
            Logger.warn("UDP chunk for unknown transfer seq=" + seqNum
                    + " from " + senderKey + " — dropping");
            return;
        }

        // Verify CRC-32
        CRC32 crc = new CRC32();
        crc.update(chunkData, 0, chunkLen);
        if (crc.getValue() != checksum) {
            Logger.warn("CRC mismatch for chunk seq=" + seqNum + " from " + senderKey
                    + " (expected=" + checksum + " computed=" + crc.getValue() + ") — discarding");
            return;
        }

        // Write at correct byte offset; stride < chunkSize in overlap mode.
        long offset = (long) seqNum * state.meta.getStride();
        synchronized (state) {
            if (state.complete) return;
            try {
                state.raf.seek(offset);
                state.raf.write(chunkData, 0, chunkLen);
                state.received.set(seqNum);
                state.lastActivityMs = System.currentTimeMillis();
            } catch (IOException e) {
                Logger.error("UDP write error seq=" + seqNum, e);
                return;
            }

            if (isComplete(state)) {
                finalizeTransfer(senderKey, state);
            }
        }
    }

    private boolean isComplete(TransferState state) {
        int total     = state.meta.getTotalChunks();
        int stride    = state.meta.getStride();
        int chunkSize = state.meta.getChunkSizeBytes();

        if (stride == chunkSize) {
            // Standard mode: every sequence number must be received.
            if (state.received.cardinality() < total) return false;
            for (int i = 0; i < total; i++) {
                if (!state.received.get(i)) return false;
            }
            return true;
        }

        // Overlap mode: check that the union of received chunk byte-ranges
        // covers the whole file.  Sweep in seqNum order; stop if a gap appears.
        long fileSize = state.meta.getFileSizeBytes();
        long covered  = 0;
        for (int i = 0; i < total; i++) {
            if (!state.received.get(i)) continue;
            long start = (long) i * stride;
            if (start > covered) break; // gap — bytes [covered, start) are missing
            long end = Math.min(start + chunkSize, fileSize);
            if (end > covered) covered = end;
        }
        return covered >= fileSize;
    }

    private void finalizeTransfer(String senderKey, TransferState state) {
        state.complete = true;
        activeTransfers.remove(senderKey);
        try {
            state.raf.close();

            String expectedMd5 = state.meta.getFileMd5();
            if (!expectedMd5.isEmpty()) {
                String actualMd5 = HashUtil.md5Hex(state.tmpFile);
                if (!actualMd5.equals(expectedMd5)) {
                    Logger.warn("MD5 mismatch for " + state.meta.getFileName()
                            + ": expected=" + expectedMd5 + " actual=" + actualMd5
                            + " — discarding");
                    Files.deleteIfExists(state.tmpFile);
                    return;
                }
                Logger.info("MD5 verified: " + state.meta.getFileName());
            }

            Path dest = resolveDestination(outputDir, state.meta.getFileName());
            atomicMove(state.tmpFile, dest);
            long durationMs = System.currentTimeMillis() - state.startTimeMs;
            Logger.info("UDP received: " + dest.getFileName()
                    + " | " + formatSize(state.meta.getFileSizeBytes())
                    + " | " + durationMs + " ms | integrity OK");
            fireEvent(new TransferEvent(TransferEvent.Kind.RECV_OK,
                    state.meta.getFileName(), senderKey,
                    state.meta.getProtocol(), state.meta.getFileSizeBytes(), ""));
        } catch (IOException e) {
            Logger.error("Failed to finalize UDP transfer: " + state.meta.getFileName(), e);
            fireEvent(new TransferEvent(TransferEvent.Kind.RECV_FAIL,
                    state.meta.getFileName(), senderKey,
                    state.meta.getProtocol(), 0, e.getMessage()));
        }
    }

    private static void atomicMove(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path resolveDestination(Path dir, String fileName) throws IOException {
        String normalised = fileName.replace('\\', '/');
        Path dest = dir.resolve(normalised).normalize();

        if (!dest.startsWith(dir.normalize())) {
            throw new IOException("Path traversal rejected: " + fileName);
        }

        Files.createDirectories(dest.getParent());

        if (!Files.exists(dest)) return dest;
        String base = dest.getFileName().toString();
        int dot = base.lastIndexOf('.');
        String ts = "_" + System.currentTimeMillis();
        if (dot >= 0) {
            return dest.getParent().resolve(base.substring(0, dot) + ts + base.substring(dot));
        }
        return dest.getParent().resolve(base + ts);
    }

    private void reapStalledTransfers() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, TransferState> entry : activeTransfers.entrySet()) {
            TransferState state = entry.getValue();
            if (now - state.lastActivityMs > TRANSFER_TIMEOUT_MS) {
                Logger.warn("UDP transfer timed out: " + state.meta.getFileName()
                        + " from " + entry.getKey()
                        + " (" + state.received.cardinality()
                        + "/" + state.meta.getTotalChunks() + " chunks received)");
                activeTransfers.remove(entry.getKey(), state);
                synchronized (state) {
                    state.complete = true;
                    try { state.raf.close(); } catch (IOException ignored) {}
                    try { Files.deleteIfExists(state.tmpFile); } catch (IOException ignored) {}
                }
                fireEvent(new TransferEvent(TransferEvent.Kind.RECV_FAIL,
                        state.meta.getFileName(), entry.getKey(),
                        state.meta.getProtocol(), 0, "Transfer timed out after 60s"));
            }
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    @Override
    public void close() throws IOException {
        running = false;
        if (timeoutScheduler != null) timeoutScheduler.shutdownNow();
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
    }

    // -----------------------------------------------------------------------

    private static final class TransferState {
        final TransferMetadata meta;
        final Path tmpFile;
        final RandomAccessFile raf;
        final BitSet received;
        final long startTimeMs;
        volatile long lastActivityMs;
        volatile boolean complete = false;

        TransferState(TransferMetadata meta, Path tmpFile, RandomAccessFile raf) {
            this.meta = meta;
            this.tmpFile = tmpFile;
            this.raf = raf;
            this.received = new BitSet(Math.max(meta.getTotalChunks(), 1));
            this.startTimeMs = System.currentTimeMillis();
            this.lastActivityMs = this.startTimeMs;
        }
    }
}
