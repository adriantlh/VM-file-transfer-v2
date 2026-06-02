package com.filetransfer.cli;

import com.filetransfer.core.Logger;
import com.filetransfer.core.PeerAddress;
import com.filetransfer.core.Protocol;
import com.filetransfer.core.TransferEvent;
import com.filetransfer.core.TransferRequest;
import com.filetransfer.tcp.TcpSender;
import com.filetransfer.udp.UdpSender;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

public class TransferOrchestrator {

    /** How long a filename stays in the echo-suppression cooldown (ms). */
    private static final long ECHO_COOLDOWN_MS = 30_000;

    private final Config config;
    private final Consumer<TransferEvent> onEvent;
    private final ExecutorService executor;

    /**
     * Tracks filenames that were recently sent.
     * Value = System.currentTimeMillis() at send time.
     * Prevents a file that just arrived in completed/ from triggering a re-send
     * if it somehow reappears in inbox/.
     */
    private final ConcurrentHashMap<String, Long> recentlySent = new ConcurrentHashMap<>();

    public TransferOrchestrator(Config config) {
        this(config, null);
    }

    public TransferOrchestrator(Config config, Consumer<TransferEvent> onEvent) {
        this.config = config;
        this.onEvent = onEvent;
        int peers = Math.max(1, config.getPeers().size());
        this.executor = Executors.newFixedThreadPool(peers);
    }

    private void fireEvent(TransferEvent ev) {
        if (onEvent != null) onEvent.accept(ev);
    }

    private boolean isRecentlySent(String fileName) {
        Long ts = recentlySent.get(fileName);
        if (ts == null) return false;
        if (System.currentTimeMillis() - ts > ECHO_COOLDOWN_MS) {
            recentlySent.remove(fileName, ts);
            return false;
        }
        return true;
    }

    public void onFileDetected(Path path) {
        List<PeerAddress> peers = config.getPeers();
        if (peers.isEmpty()) {
            Logger.warn("No peers configured — skipping " + path.getFileName());
            return;
        }

        if (Files.isDirectory(path)) {
            onDirectoryDetected(path, peers);
        } else {
            onSingleFileDetected(path, peers);
        }
    }

    /** Collect all regular files in the directory tree, send each, then move the tree. */
    private void onDirectoryDetected(Path dir, List<PeerAddress> peers) {
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile).forEach(files::add);
        } catch (IOException e) {
            Logger.error("Cannot walk directory: " + dir, e);
            return;
        }

        if (files.isEmpty()) {
            Logger.info("Directory is empty, skipping: " + dir.getFileName());
            return;
        }

        Logger.info("Directory detected: " + dir.getFileName()
                + " (" + files.size() + " files)");

        int taskCount = files.size() * peers.size();
        CountDownLatch latch = new CountDownLatch(taskCount);
        AtomicBoolean anyFailed = new AtomicBoolean(false);

        for (Path file : files) {
            String relName = config.getInboxDir().relativize(file)
                    .toString().replace('\\', '/');

            if (isRecentlySent(relName)) {
                Logger.info("Echo suppressed: " + relName);
                // Count down for each peer we're skipping
                for (int i = 0; i < peers.size(); i++) latch.countDown();
                continue;
            }

            for (PeerAddress peer : peers) {
                final TransferRequest req = new TransferRequest(
                        file.toFile(),
                        Collections.singletonList(peer),
                        config.getDefaultProtocol(),
                        config.getChunkSizeBytes(),
                        config.isTcpCompressionEnabled(),
                        relName);

                executor.submit(() -> {
                    try {
                        fireEvent(new TransferEvent(TransferEvent.Kind.SEND_START,
                                relName, peer.getHost(),
                                config.getDefaultProtocol(), file.toFile().length(), ""));
                        sendFile(req, peer);
                        recentlySent.put(relName, System.currentTimeMillis());
                        fireEvent(new TransferEvent(TransferEvent.Kind.SEND_OK,
                                relName, peer.getHost(),
                                config.getDefaultProtocol(), file.toFile().length(), ""));
                    } catch (Exception e) {
                        anyFailed.set(true);
                        Logger.error("Transfer failed: " + relName + " -> " + peer, e);
                        fireEvent(new TransferEvent(TransferEvent.Kind.SEND_FAIL,
                                relName, peer.getHost(),
                                config.getDefaultProtocol(), 0, e.getMessage()));
                    } finally {
                        latch.countDown();
                    }
                });
            }
        }

        // Move entire directory to completed once all file tasks finish.
        new Thread(() -> {
            try {
                latch.await(10, TimeUnit.MINUTES);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!anyFailed.get()) {
                moveToCompleted(dir);
            }
        }, "dir-cleanup").start();
    }

    private void onSingleFileDetected(Path file, List<PeerAddress> peers) {
        String fileName = file.getFileName().toString();

        if (isRecentlySent(fileName)) {
            Logger.info("Echo suppressed: " + fileName);
            return;
        }

        Logger.info("File detected: " + fileName);

        for (PeerAddress peer : peers) {
            final TransferRequest req = new TransferRequest(
                    file.toFile(),
                    Collections.singletonList(peer),
                    config.getDefaultProtocol(),
                    config.getChunkSizeBytes(),
                    config.isTcpCompressionEnabled(),
                    null); // use file.getName()

            executor.submit(() -> {
                fireEvent(new TransferEvent(TransferEvent.Kind.SEND_START,
                        fileName, peer.getHost(),
                        config.getDefaultProtocol(), file.toFile().length(), ""));
                try {
                    sendFile(req, peer);
                    moveToCompleted(file);
                    recentlySent.put(fileName, System.currentTimeMillis());
                    fireEvent(new TransferEvent(TransferEvent.Kind.SEND_OK,
                            fileName, peer.getHost(),
                            config.getDefaultProtocol(), file.toFile().length(), ""));
                } catch (Exception e) {
                    Logger.error("Transfer failed: " + fileName + " -> " + peer, e);
                    fireEvent(new TransferEvent(TransferEvent.Kind.SEND_FAIL,
                            fileName, peer.getHost(),
                            config.getDefaultProtocol(), 0, e.getMessage()));
                }
            });
        }
    }

    private void sendFile(TransferRequest req, PeerAddress peer) throws IOException {
        Protocol proto = req.getProtocol();
        long startMs = System.currentTimeMillis();
        if (proto == Protocol.TCP) {
            try (TcpSender sender = new TcpSender(peer)) {
                sender.connect();
                sender.sendFile(req);
            }
        } else {
            new UdpSender(peer,
                    config.getUdpRateMbps(),
                    config.getUdpRedundancyPasses(),
                    config.getUdpOverlapRatio()).sendFile(req);
        }
        long durationMs = System.currentTimeMillis() - startMs;
        Logger.info("Sent: " + req.getEffectiveFileName()
                + " | " + formatSize(req.getSourceFile().length())
                + " | " + durationMs + " ms -> " + peer.getHost()
                + " [" + proto + "]");
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /**
     * Moves the file from inbox to completed/.
     * If another peer task already moved it, the NoSuchFileException is silently ignored.
     */
    private void moveToCompleted(Path file) {
        Path dest = config.getCompletedDir().resolve(file.getFileName());
        try {
            try {
                Files.move(file, dest, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(file, dest, StandardCopyOption.REPLACE_EXISTING);
            }
            Logger.info("Moved to completed: " + dest.getFileName());
        } catch (NoSuchFileException e) {
            // Another peer task already moved it — that's fine.
        } catch (IOException e) {
            Logger.error("Could not move to completed: " + file.getFileName(), e);
        }
    }

    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
