package com.filetransfer.core;

import java.io.Serializable;
import java.util.zip.CRC32;

public class Chunk implements Serializable {

    private static final long serialVersionUID = 1L;

    private final int sequenceNumber;
    private final byte[] data;
    private final int length;
    private final long checksum;

    public Chunk(int sequenceNumber, byte[] data, int length) {
        this.sequenceNumber = sequenceNumber;
        this.data = data;
        this.length = length;
        this.checksum = crc32(data, length);
    }

    private static long crc32(byte[] data, int length) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, length);
        return crc.getValue();
    }

    public int getSequenceNumber() { return sequenceNumber; }
    public byte[] getData()        { return data; }
    public int getLength()         { return length; }
    public long getChecksum()      { return checksum; }

    /** Returns true if the stored checksum matches a freshly computed one over data[0..length-1]. */
    public boolean isChecksumValid() {
        return checksum == crc32(data, length);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Chunk)) return false;
        return sequenceNumber == ((Chunk) o).sequenceNumber;
    }

    @Override
    public int hashCode() {
        return Integer.hashCode(sequenceNumber);
    }
}
