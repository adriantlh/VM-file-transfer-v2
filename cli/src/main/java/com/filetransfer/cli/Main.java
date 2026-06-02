package com.filetransfer.cli;

import com.filetransfer.core.Logger;
import com.filetransfer.core.Protocol;
import com.filetransfer.core.TransferEvent;
import com.filetransfer.tcp.TcpReceiver;
import com.filetransfer.udp.UdpReceiver;

import java.io.IOException;
import java.nio.file.Files;
import java.util.function.Consumer;

public class Main {

    public static void main(String[] args) {
        // Parse optional --tcp or --udp flag to run a single-protocol mode.
        Protocol modeProtocol = null;
        for (String arg : args) {
            if ("--tcp".equals(arg)) { modeProtocol = Protocol.TCP; break; }
            if ("--udp".equals(arg)) { modeProtocol = Protocol.UDP; break; }
        }

        Config config;
        try {
            config = new Config();
        } catch (IOException e) {
            Logger.error("Cannot load config.properties", e);
            System.exit(1);
            return;
        }

        if (modeProtocol != null) {
            config.overrideDefaultProtocol(modeProtocol);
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

        // Start TCP receiver (unless running in UDP-only mode)
        TcpReceiver tcpReceiver = null;
        if (modeProtocol == null || modeProtocol == Protocol.TCP) {
            tcpReceiver = new TcpReceiver(config.getTcpPort(), config.getCompletedDir(), onEvent);
            final TcpReceiver r = tcpReceiver;
            Thread t = new Thread(() -> {
                try { r.listen(); } catch (IOException e) {
                    Logger.error("TcpReceiver fatal error", e);
                }
            }, "tcp-receiver");
            t.setDaemon(true);
            t.start();
        }

        // Start UDP receiver (unless running in TCP-only mode)
        UdpReceiver udpReceiver = null;
        if (modeProtocol == null || modeProtocol == Protocol.UDP) {
            udpReceiver = new UdpReceiver(config.getUdpPort(), config.getCompletedDir(), onEvent);
            final UdpReceiver r = udpReceiver;
            Thread t = new Thread(() -> {
                try { r.listen(); } catch (IOException e) {
                    Logger.error("UdpReceiver fatal error", e);
                }
            }, "udp-receiver");
            t.setDaemon(true);
            t.start();
        }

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

        String modeLabel = modeProtocol == null ? "TCP+UDP" : modeProtocol.name() + " only";
        String portInfo = "";
        if (modeProtocol == null || modeProtocol == Protocol.TCP) portInfo += " — TCP:" + config.getTcpPort();
        if (modeProtocol == null || modeProtocol == Protocol.UDP) portInfo += "  UDP:" + config.getUdpPort();
        Logger.info("Node started [" + modeLabel + "]" + portInfo
                + "  watching:" + config.getInboxDir().toAbsolutePath());

        // Graceful shutdown
        final TcpReceiver finalTcp = tcpReceiver;
        final UdpReceiver finalUdp = udpReceiver;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Logger.info("Shutting down...");
            if (finalTcp != null) {
                try { finalTcp.close(); } catch (IOException e) {
                    Logger.error("Error closing TcpReceiver", e);
                }
            }
            if (finalUdp != null) {
                try { finalUdp.close(); } catch (IOException e) {
                    Logger.error("Error closing UdpReceiver", e);
                }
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
