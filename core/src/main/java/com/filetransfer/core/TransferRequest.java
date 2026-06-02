package com.filetransfer.core;

import java.io.File;
import java.util.List;

public class TransferRequest {

    private final File sourceFile;
    private final List<PeerAddress> targets;
    private final Protocol protocol;
    private final int chunkSizeBytes;
    /** Whether to GZIP-compress the data before sending (TCP only). */
    private final boolean compress;
    /**
     * Relative path used as the metadata fileName (e.g. "mydir/sub/file.txt").
     * Null means fall back to sourceFile.getName().
     */
    private final String relativeFileName;

    public TransferRequest(File sourceFile, List<PeerAddress> targets, Protocol protocol) {
        this(sourceFile, targets, protocol, 65536, false, null);
    }

    public TransferRequest(File sourceFile, List<PeerAddress> targets,
                           Protocol protocol, int chunkSizeBytes) {
        this(sourceFile, targets, protocol, chunkSizeBytes, false, null);
    }

    public TransferRequest(File sourceFile, List<PeerAddress> targets, Protocol protocol,
                           int chunkSizeBytes, boolean compress, String relativeFileName) {
        this.sourceFile = sourceFile;
        this.targets = targets;
        this.protocol = protocol;
        this.chunkSizeBytes = chunkSizeBytes;
        this.compress = compress;
        this.relativeFileName = relativeFileName;
    }

    public File getSourceFile()           { return sourceFile; }
    public List<PeerAddress> getTargets() { return targets; }
    public Protocol getProtocol()         { return protocol; }
    public int getChunkSizeBytes()        { return chunkSizeBytes; }
    public boolean isCompress()           { return compress; }

    /** The filename to advertise in TransferMetadata (may include directory components). */
    public String getEffectiveFileName() {
        return relativeFileName != null ? relativeFileName : sourceFile.getName();
    }
}
