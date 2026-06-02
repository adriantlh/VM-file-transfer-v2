package com.filetransfer.cli;

import com.filetransfer.core.PeerAddress;
import com.filetransfer.core.Protocol;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

public class Config {

    private final Properties props;

    public Config() throws IOException {
        props = new Properties();
        try (InputStream is = new FileInputStream("config.properties")) {
            props.load(is);
        }
    }

    // package-private for testing
    Config(Properties props) {
        this.props = props;
    }

    public int getTcpPort() {
        return Integer.parseInt(props.getProperty("node.tcp.port", "9000"));
    }

    public int getUdpPort() {
        return Integer.parseInt(props.getProperty("node.udp.port", "9001"));
    }

    public List<PeerAddress> getPeers() {
        String raw = props.getProperty("peers", "").trim();
        List<PeerAddress> list = new ArrayList<>();
        if (raw.isEmpty()) return list;
        for (String entry : raw.split(",")) {
            entry = entry.trim();
            if (entry.isEmpty()) continue;
            String[] parts = entry.split(":");
            if (parts.length != 3) {
                throw new IllegalStateException("Invalid peer entry (expected host:tcpPort:udpPort): " + entry);
            }
            list.add(new PeerAddress(parts[0].trim(),
                    Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim())));
        }
        return list;
    }

    public Protocol getDefaultProtocol() {
        return Protocol.valueOf(props.getProperty("default.protocol", "TCP").toUpperCase());
    }

    public void overrideDefaultProtocol(Protocol p) {
        props.setProperty("default.protocol", p.name());
    }

    public int getChunkSizeBytes() {
        return Integer.parseInt(props.getProperty("chunk.size.bytes", "65536"));
    }

    public Path getInboxDir() {
        return Paths.get(props.getProperty("inbox.dir", "./inbox"));
    }

    public Path getCompletedDir() {
        return Paths.get(props.getProperty("completed.dir", "./completed"));
    }

    public Path getOutboxDir() {
        return Paths.get(props.getProperty("outbox.dir", "./outbox"));
    }

    /** Number of times each UDP packet is transmitted per transfer (default 1). */
    public int getUdpRedundancyPasses() {
        return Integer.parseInt(props.getProperty("udp.redundancy.passes", "1"));
    }

    /**
     * Target UDP send rate in Mbps (default 0 = unlimited).
     * PrecisionPacer enforces this with sub-200 µs accuracy.
     */
    public double getUdpRateMbps() {
        return Double.parseDouble(props.getProperty("udp.rate.mbps", "0"));
    }

    /**
     * UDP overlap ratio in [0.0, 0.9] (default 0.0 = standard mode).
     * 0.5 means each byte appears in ~2 packets, recovering one lost packet per region.
     */
    public double getUdpOverlapRatio() {
        return Double.parseDouble(props.getProperty("udp.overlap.ratio", "0.0"));
    }

    /** Whether to GZIP-compress files before TCP transfer (default false). */
    public boolean isTcpCompressionEnabled() {
        return "true".equalsIgnoreCase(props.getProperty("tcp.compression", "false"));
    }

    /** Port the web dashboard listens on (default 8080). */
    public int getDashboardPort() {
        return Integer.parseInt(props.getProperty("dashboard.port", "8080"));
    }
}
