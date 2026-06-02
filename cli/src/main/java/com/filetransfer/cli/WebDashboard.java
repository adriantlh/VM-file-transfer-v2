package com.filetransfer.cli;

import com.filetransfer.core.Logger;
import com.filetransfer.core.TransferEvent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Embedded HTTP dashboard served on a configurable port.
 *
 * Routes:
 *   GET /        — HTML single-page app
 *   GET /events  — Server-Sent Events stream (live transfer log)
 *
 * Uses com.sun.net.httpserver which ships with every Java 8 JDK;
 * no external HTTP library is required.
 */
public class WebDashboard {

    private static final int HEARTBEAT_SECONDS = 20;

    private final DashboardState state;
    private final Config config;
    private final int port;
    private HttpServer server;
    private byte[] cachedHtml;

    public WebDashboard(DashboardState state, Config config) {
        this.state = state;
        this.config = config;
        this.port = config.getDashboardPort();
    }

    public void start() throws IOException {
        cachedHtml = loadResource("dashboard.html");
        server = HttpServer.create(new InetSocketAddress(port), 0);
        // Unbounded cached pool: each SSE client holds a thread for its lifetime.
        // Fine for the expected handful of LAN monitor sessions.
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/events", this::handleEvents);
        server.createContext("/",       this::handleRoot);
        server.start();
        Logger.info("Dashboard: http://localhost:" + port);
    }

    public void stop() {
        if (server != null) server.stop(1);
    }

    // -----------------------------------------------------------------------
    // Route handlers
    // -----------------------------------------------------------------------

    private void handleRoot(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        if ("/favicon.ico".equals(ex.getRequestURI().getPath())) {
            ex.sendResponseHeaders(404, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, cachedHtml.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(cachedHtml);
        }
    }

    private void handleEvents(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1);
            ex.close();
            return;
        }
        ex.getResponseHeaders().set("Content-Type",  "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection",    "keep-alive");
        ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        ex.sendResponseHeaders(200, 0); // 0 = chunked / keep-alive

        OutputStream out = ex.getResponseBody();
        try {
            // 1. Send node info so the status bar populates immediately.
            writeEvent(out, nodeInfoJson());

            // 2. Replay existing events oldest-first so they appear in
            //    chronological order in the browser table.
            List<TransferEvent> existing = state.getRecentEvents();
            for (int i = existing.size() - 1; i >= 0; i--) {
                writeEvent(out, existing.get(i).toJson());
            }

            // 3. Stream new events as they arrive.
            BlockingQueue<TransferEvent> queue = state.subscribe();
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    TransferEvent ev = queue.poll(HEARTBEAT_SECONDS, TimeUnit.SECONDS);
                    if (ev == null) {
                        // SSE comment — keeps the TCP connection alive through
                        // proxies and browser idle timeouts.
                        out.write(": ping\n\n".getBytes("UTF-8"));
                    } else {
                        writeEvent(out, ev.toJson());
                    }
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                state.unsubscribe(queue);
            }
        } catch (IOException ignored) {
            // Client disconnected — normal; nothing to log.
        } finally {
            ex.close();
        }
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private static void writeEvent(OutputStream out, String json) throws IOException {
        byte[] msg = ("data: " + json + "\n\n").getBytes("UTF-8");
        out.write(msg);
        out.flush();
    }

    private String nodeInfoJson() {
        String inboxEscaped = config.getInboxDir().toAbsolutePath()
                .toString().replace("\\", "\\\\");
        return "{\"type\":\"nodeInfo\","
                + "\"tcpPort\":"       + config.getTcpPort()  + ","
                + "\"udpPort\":"       + config.getUdpPort()  + ","
                + "\"inboxDir\":\""    + inboxEscaped        + "\","
                + "\"dashboardPort\":" + port
                + "}";
    }

    private static byte[] loadResource(String name) throws IOException {
        try (InputStream is = WebDashboard.class.getClassLoader()
                                                .getResourceAsStream(name)) {
            if (is == null) {
                throw new IOException("Classpath resource not found: " + name);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }
}
