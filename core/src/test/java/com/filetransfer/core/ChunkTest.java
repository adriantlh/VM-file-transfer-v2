package com.filetransfer.core;

import org.junit.Test;

import java.util.zip.CRC32;

import static org.junit.Assert.*;

public class ChunkTest {

    @Test
    public void checksumComputedOnConstruction() {
        byte[] data = "hello world".getBytes();
        Chunk chunk = new Chunk(0, data, data.length);
        assertTrue(chunk.isChecksumValid());
    }

    @Test
    public void checksumMatchesManualCrc32() {
        byte[] data = "test data".getBytes();
        Chunk chunk = new Chunk(1, data, data.length);

        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        assertEquals(crc.getValue(), chunk.getChecksum());
    }

    @Test
    public void corruptDataDetected() {
        byte[] data = "original".getBytes();
        Chunk original = new Chunk(0, data, data.length);
        long originalChecksum = original.getChecksum();

        // Flip the first byte
        data[0] ^= 0xFF;
        Chunk corrupted = new Chunk(0, data, data.length);

        assertNotEquals("Checksum must change after data corruption",
                originalChecksum, corrupted.getChecksum());
    }

    @Test
    public void partialLengthChecksumOnlyCoversLength() {
        byte[] data = new byte[]{1, 2, 3, 4, 5};
        Chunk full = new Chunk(0, data, 5);
        Chunk partial = new Chunk(0, data, 3);
        assertNotEquals("Checksum over 3 bytes must differ from checksum over 5 bytes",
                full.getChecksum(), partial.getChecksum());
    }

    @Test
    public void equalityBasedOnSequenceNumber() {
        byte[] a = "foo".getBytes();
        byte[] b = "bar".getBytes();
        Chunk c1 = new Chunk(7, a, a.length);
        Chunk c2 = new Chunk(7, b, b.length); // different data, same seqNum
        Chunk c3 = new Chunk(8, a, a.length); // different seqNum

        assertEquals(c1, c2);
        assertNotEquals(c1, c3);
    }

    @Test
    public void hashCodeConsistentWithEquals() {
        byte[] data = "x".getBytes();
        Chunk c1 = new Chunk(42, data, data.length);
        Chunk c2 = new Chunk(42, data, data.length);
        assertEquals(c1.hashCode(), c2.hashCode());
    }

    @Test
    public void gettersReturnCorrectValues() {
        byte[] data = {10, 20, 30};
        Chunk chunk = new Chunk(5, data, 3);
        assertEquals(5, chunk.getSequenceNumber());
        assertEquals(3, chunk.getLength());
        assertArrayEquals(data, chunk.getData());
    }
}
