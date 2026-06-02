package com.filetransfer.core;

public class PeerAddress {

    private final String host;
    private final int tcpPort;
    private final int udpPort;

    public PeerAddress(String host, int tcpPort, int udpPort) {
        this.host = host;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
    }

    public String getHost()   { return host; }
    public int getTcpPort()   { return tcpPort; }
    public int getUdpPort()   { return udpPort; }

    @Override
    public String toString() {
        return host + ":" + tcpPort + ":" + udpPort;
    }
}
