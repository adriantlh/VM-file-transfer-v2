package com.filetransfer.cli;

import com.filetransfer.core.Logger;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchEvent;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.function.Consumer;

public class FolderWatcher {

    private final Path watchDir;
    private final Consumer<Path> onNewFile;

    public FolderWatcher(Path watchDir, Consumer<Path> onNewFile) {
        this.watchDir = watchDir;
        this.onNewFile = onNewFile;
    }

    public void start() {
        Thread t = new Thread(this::run, "folder-watcher");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        try (WatchService ws = FileSystems.getDefault().newWatchService()) {
            watchDir.register(ws, StandardWatchEventKinds.ENTRY_CREATE);
            Logger.info("FolderWatcher watching: " + watchDir.toAbsolutePath());

            while (!Thread.currentThread().isInterrupted()) {
                WatchKey key;
                try {
                    key = ws.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }

                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) continue;

                    @SuppressWarnings("unchecked")
                    Path name = ((WatchEvent<Path>) event).context();
                    String nameStr = name.toString();

                    // Skip hidden/temp files
                    if (nameStr.startsWith(".") || nameStr.endsWith(".tmp")) continue;

                    Path full = watchDir.resolve(name);
                    if (Files.isDirectory(full)) {
                        // Pass directories straight through — orchestrator walks them.
                        onNewFile.accept(full);
                    } else if (Files.isRegularFile(full) && awaitStable(full)) {
                        onNewFile.accept(full);
                    }
                }

                if (!key.reset()) {
                    Logger.warn("FolderWatcher: watch key invalidated, stopping");
                    break;
                }
            }
        } catch (IOException e) {
            Logger.error("FolderWatcher error", e);
        }
    }

    /**
     * Polls the file size until two consecutive readings match, indicating the
     * writing process has finished. Returns false if interrupted.
     */
    private static boolean awaitStable(Path path) {
        long prev = -1;
        for (int i = 0; i < 6; i++) {
            long size = path.toFile().length();
            if (size == prev && size >= 0) return true;
            prev = size;
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true; // proceed after max polls even if size keeps changing
    }
}
