package com.filetransfer.core;

import org.junit.Test;

import static org.junit.Assert.*;

public class TransferMetadataTest {

    @Test
    public void roundTripTcp() {
        TransferMetadata original = new TransferMetadata("report.pdf", 204800L, 4, 65536, Protocol.TCP);
        TransferMetadata copy = TransferMetadata.deserialize(original.serialize());

        assertEquals(original.getFileName(), copy.getFileName());
        assertEquals(original.getFileSizeBytes(), copy.getFileSizeBytes());
        assertEquals(original.getTotalChunks(), copy.getTotalChunks());
        assertEquals(original.getChunkSizeBytes(), copy.getChunkSizeBytes());
        assertEquals(original.getProtocol(), copy.getProtocol());
    }

    @Test
    public void roundTripUdp() {
        TransferMetadata original = new TransferMetadata("video.mp4", 10_000_000L, 153, 65536, Protocol.UDP);
        TransferMetadata copy = TransferMetadata.deserialize(original.serialize());
        assertEquals(Protocol.UDP, copy.getProtocol());
        assertEquals("video.mp4", copy.getFileName());
        assertEquals(10_000_000L, copy.getFileSizeBytes());
    }

    @Test
    public void fileNameWithPipeEscaped() {
        TransferMetadata original = new TransferMetadata("a|b.txt", 10L, 1, 10, Protocol.TCP);
        String serialized = original.serialize();
        assertFalse("Raw pipe in serialized form would break parsing",
                serialized.contains("fileName=a|b"));
        TransferMetadata copy = TransferMetadata.deserialize(serialized);
        assertEquals("a|b.txt", copy.getFileName());
    }

    @Test
    public void fileNameWithEqualsSign() {
        TransferMetadata original = new TransferMetadata("key=value.bin", 5L, 1, 5, Protocol.TCP);
        TransferMetadata copy = TransferMetadata.deserialize(original.serialize());
        assertEquals("key=value.bin", copy.getFileName());
    }

    @Test
    public void fileNameWithBackslash() {
        TransferMetadata original = new TransferMetadata("path\\file.txt", 8L, 1, 8, Protocol.TCP);
        TransferMetadata copy = TransferMetadata.deserialize(original.serialize());
        assertEquals("path\\file.txt", copy.getFileName());
    }

    @Test
    public void zeroChunkEmptyFile() {
        TransferMetadata original = new TransferMetadata("empty.bin", 0L, 0, 65536, Protocol.TCP);
        TransferMetadata copy = TransferMetadata.deserialize(original.serialize());
        assertEquals(0L, copy.getFileSizeBytes());
        assertEquals(0, copy.getTotalChunks());
    }

    @Test
    public void md5RoundTrip() {
        String md5 = "d41d8cd98f00b204e9800998ecf8427e"; // empty-file MD5
        TransferMetadata original = new TransferMetadata("file.bin", 0L, 0, 65536, Protocol.TCP, md5);
        TransferMetadata copy = TransferMetadata.deserialize(original.serialize());
        assertEquals(md5, copy.getFileMd5());
    }

    @Test
    public void missingMd5DefaultsToEmpty() {
        // Serialized string without an md5 field (legacy format)
        String legacy = "fileName=old.txt|fileSizeBytes=100|totalChunks=1|chunkSizeBytes=65536|protocol=TCP";
        TransferMetadata meta = TransferMetadata.deserialize(legacy);
        assertEquals("", meta.getFileMd5());
    }
}
