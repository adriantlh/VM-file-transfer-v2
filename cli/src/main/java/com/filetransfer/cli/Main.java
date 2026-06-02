package com.filetransfer.cli;

import com.filetransfer.core.Logger;
import com.filetransfer.tcp.TcpReceiver;
import com.filetransfer.udp.UdpReceiver;

import java.io.IOException;
import java.nio.file.Files;
import com.filetransfer.core.TransferEvent;
import java.util.function.Consumer;

public class Main {

    public static void main(String[] args) {
        Config config;
        try {
            config = new Config();
        } catch (IOException e) {
            Logger.error("Cannot load config.properties", e);
            System.exit(1);
            return;
        }

        // Ensure working directories exist
        try {
            Files.createDirectories(config.getInboxDir());
            Files.createDirectories(config.getOutboxDir());
            Files.createDirectories(config.getCompletedDir());
        } catch (IOException e) {
            Logger.error("Cannot create working directories", e);
            System.exit(1);
            return;
        }

        // Dashboard collects events from all components and fans them out to SSE clients.
        DashboardState dashboardState = new DashboardState();
        Consumer<TransferEvent> onEvent = dashboardState::addEvent;

        // Start TCP receiver
        TcpReceiver tcpReceiver = new TcpReceiver(config.getTcpPort(),
                config.getCompletedDir(), onEvent);
        Thread tcpThread = new Thread(() -> {
            try { tcpReceiver.listen(); } catch (IOException e) {
                Logger.error("TcpReceiver fatal error", e);
            }
        }, "tcp-receiver");
        tcpThread.setDaemon(true);
        tcpThread.start();

        // Start UDP receiver
        UdpReceiver udpReceiver = new UdpReceiver(config.getUdpPort(),
                config.getCompletedDir(), onEvent);
        Thread udpThread = new Thread(() -> {
            try { udpReceiver.listen(); } catch (IOException e) {
                Logger.error("UdpReceiver fatal error", e);
            }
        }, "udp-receiver");
        udpThread.setDaemon(true);
        udpThread.start();

        // Start folder watcher
        TransferOrchestrator orchestrator = new TransferOrchestrator(config, onEvent);
        new FolderWatcher(config.getInboxDir(), orchestrator::onFileDetected).start();

        // Start web dashboard
        WebDashboard dashboard = new WebDashboard(dashboardState, config);
        try {
            dashboard.start();
        } catch (IOException e) {
            Logger.warn("Could not start dashboard on port "
                    + config.getDashboardPort() + ": " + e.getMessage());
        }

        Logger.info("Node started — TCP:" + config.getTcpPort()
                + "  UDP:" + config.getUdpPort()
                + "  watching:" + config.getInboxDir().toAbsolutePath());

        // Graceful shutdown
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Logger.info("Shutting down...");
            try { tcpReceiver.close(); } catch (IOException e) {
                Logger.error("Error closing TcpReceiver", e);
            }
            try { udpReceiver.close(); } catch (IOException e) {
                Logger.error("Error closing UdpReceiver", e);
            }
            orchestrator.shutdown();
            dashboard.stop();
        }, "shutdown-hook"));

        // Block main thread indefinitely
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
