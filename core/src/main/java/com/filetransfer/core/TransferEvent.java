package com.filetransfer.core;

/**
 * Immutable record of a single transfer lifecycle step.
 * Passed via Consumer callbacks so that the dashboard can observe events
 * without coupling tcp/udp to the CLI module.
 */
public class TransferEvent {

    public enum Kind {
        SEND_START, SEND_OK, SEND_FAIL,
        RECV_OK, RECV_FAIL
    }

    private final long timestamp;
    private final Kind kind;
    private final String fileName;
    private final String peer;
    private final Protocol protocol;
    private final long fileSizeBytes;
    private final String detail;

    public TransferEvent(Kind kind, String fileName, String peer,
                         Protocol protocol, long fileSizeBytes, String detail) {
        this.timestamp = System.currentTimeMillis();
        this.kind = kind;
        this.fileName = fileName != null ? fileName : "";
        this.peer = peer != null ? peer : "";
        this.protocol = protocol;
        this.fileSizeBytes = fileSizeBytes;
        this.detail = detail != null ? detail : "";
    }

    public long getTimestamp()     { return timestamp; }
    public Kind getKind()          { return kind; }
    public String getFileName()    { return fileName; }
    public String getPeer()        { return peer; }
    public Protocol getProtocol()  { return protocol; }
    public long getFileSizeBytes() { return fileSizeBytes; }
    public String getDetail()      { return detail; }

    /** Hand-rolled JSON serialization — no external library needed. */
    public String toJson() {
        return "{"
                + "\"kind\":\""     + kind.name() + "\","
                + "\"fileName\":"   + jsonStr(fileName) + ","
                + "\"peer\":"       + jsonStr(peer) + ","
                + "\"protocol\":\"" + protocol.name() + "\","
                + "\"fileSize\":"   + fileSizeBytes + ","
                + "\"timestamp\":"  + timestamp + ","
                + "\"detail\":"     + jsonStr(detail)
                + "}";
    }

    private static String jsonStr(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if      (c == '"')  sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else                sb.append(c);
        }
        return sb.append('"').toString();
    }
}
