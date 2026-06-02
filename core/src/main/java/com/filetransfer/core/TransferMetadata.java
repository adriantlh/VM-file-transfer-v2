package com.filetransfer.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Sent before chunks to describe the incoming transfer.
 * Serialized as a pipe-separated key=value string; pipe and backslash in the
 * filename are backslash-escaped so the format is unambiguous.
 */
public class TransferMetadata {

    private final String fileName;
    private final long fileSizeBytes;
    private final int totalChunks;
    private final int chunkSizeBytes;
    private final Protocol protocol;
    /** MD5 hex digest of the full file, or "" if not provided (skips verification). */
    private final String fileMd5;
    /**
     * Whether the payload bytes are GZIP-compressed.
     * Receiver must decompress before writing to disk.
     */
    private final boolean compressed;
    /**
     * Byte stride between consecutive UDP chunk start offsets.
     * Equals chunkSizeBytes in standard mode; less than chunkSizeBytes in overlap mode.
     */
    private final int stride;

    public TransferMetadata(String fileName, long fileSizeBytes, int totalChunks,
                            int chunkSizeBytes, Protocol protocol) {
        this(fileName, fileSizeBytes, totalChunks, chunkSizeBytes, protocol, "", false, chunkSizeBytes);
    }

    public TransferMetadata(String fileName, long fileSizeBytes, int totalChunks,
                            int chunkSizeBytes, Protocol protocol, String fileMd5) {
        this(fileName, fileSizeBytes, totalChunks, chunkSizeBytes, protocol, fileMd5, false, chunkSizeBytes);
    }

    public TransferMetadata(String fileName, long fileSizeBytes, int totalChunks,
                            int chunkSizeBytes, Protocol protocol, String fileMd5,
                            boolean compressed, int stride) {
        this.fileName = fileName;
        this.fileSizeBytes = fileSizeBytes;
        this.totalChunks = totalChunks;
        this.chunkSizeBytes = chunkSizeBytes;
        this.protocol = protocol;
        this.fileMd5 = fileMd5 != null ? fileMd5 : "";
        this.compressed = compressed;
        this.stride = stride > 0 ? stride : chunkSizeBytes;
    }

    public String getFileName()      { return fileName; }
    public long getFileSizeBytes()   { return fileSizeBytes; }
    public int getTotalChunks()      { return totalChunks; }
    public int getChunkSizeBytes()   { return chunkSizeBytes; }
    public Protocol getProtocol()    { return protocol; }
    public String getFileMd5()       { return fileMd5; }
    public boolean isCompressed()    { return compressed; }
    /** Seek stride for UDP chunks. Equals chunkSizeBytes in standard mode. */
    public int getStride()           { return stride; }

    // -----------------------------------------------------------------------
    // Serialization
    // -----------------------------------------------------------------------

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        sb.append("fileName=").append(escape(fileName))
          .append("|fileSizeBytes=").append(fileSizeBytes)
          .append("|totalChunks=").append(totalChunks)
          .append("|chunkSizeBytes=").append(chunkSizeBytes)
          .append("|protocol=").append(protocol.name());
        if (!fileMd5.isEmpty()) {
            sb.append("|md5=").append(fileMd5);
        }
        if (compressed) {
            sb.append("|compressed=true");
        }
        if (stride != chunkSizeBytes) {
            sb.append("|stride=").append(stride);
        }
        return sb.toString();
    }

    public static TransferMetadata deserialize(String line) {
        Map<String, String> map = parseKV(line);
        String fileName     = map.get("fileName");
        long fileSize       = Long.parseLong(map.getOrDefault("fileSizeBytes", "0"));
        int totalChunks     = Integer.parseInt(map.getOrDefault("totalChunks", "0"));
        int chunkSizeBytes  = Integer.parseInt(map.getOrDefault("chunkSizeBytes", "65536"));
        Protocol protocol   = Protocol.valueOf(map.getOrDefault("protocol", "TCP"));
        String md5          = map.getOrDefault("md5", "");
        boolean compressed  = "true".equals(map.get("compressed"));
        int stride          = Integer.parseInt(map.getOrDefault("stride", String.valueOf(chunkSizeBytes)));
        return new TransferMetadata(fileName, fileSize, totalChunks, chunkSizeBytes,
                protocol, md5, compressed, stride);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** Escape backslash and pipe so they don't break the key=value|key=value format. */
    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("|", "\\|");
    }

    /**
     * Parse a pipe-separated key=value string, respecting backslash escapes in values.
     * Keys (only ASCII identifiers) never need escaping.
     */
    private static Map<String, String> parseKV(String line) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0;
        int len = line.length();
        while (i < len) {
            int eq = line.indexOf('=', i);
            if (eq < 0) break;
            String key = line.substring(i, eq);
            StringBuilder value = new StringBuilder();
            int j = eq + 1;
            while (j < len) {
                char c = line.charAt(j);
                if (c == '\\' && j + 1 < len) {
                    value.append(line.charAt(j + 1));
                    j += 2;
                } else if (c == '|') {
                    j++;
                    break;
                } else {
                    value.append(c);
                    j++;
                }
            }
            map.put(key, value.toString());
            i = j;
        }
        return map;
    }
}
