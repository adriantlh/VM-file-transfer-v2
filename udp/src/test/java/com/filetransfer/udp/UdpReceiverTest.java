package com.filetransfer.udp;

import com.filetransfer.core.Protocol;
import com.filetransfer.core.TransferMetadata;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;

import static org.junit.Assert.*;

public class UdpReceiverTest {

    private static final int PORT = 19501;

    private Path outputDir;
    private UdpReceiver receiver;
    private Thread receiverThread;

    @Before
    public void setUp() throws Exception {
        outputDir = Files.createTempDirectory("udp-recv-test");
        receiver = new UdpReceiver(PORT, outputDir);
        receiverThread = new Thread(() -> {
            try { receiver.listen(); } catch (Exception ignored) {}
        }, "test-udp-receiver");
        receiverThread.setDaemon(true);
        receiverThread.start();
        Thread.sleep(150); // let the socket bind
    }

    @After
    public void tearDown() throws Exception {
        receiver.close();
        receiverThread.interrupt();
    }

    // -----------------------------------------------------------------------

    @Test
    public void corruptChunkIsDiscarded() throws Exception {
        byte[] payload = "0123456789".getBytes("UTF-8");

        try (DatagramSocket sender = new DatagramSocket()) {
            InetAddress localhost = InetAddress.getByName("127.0.0.1");

            // Send metadata
            sendMetadata(sender, localhost, "corrupt-test.bin", payload.length, 1, payload.length);

            // Send chunk with a deliberately wrong checksum
            sendChunk(sender, localhost, 0, 0xDEADBEEFL, payload);

            Thread.sleep(300);
        }

        // File must NOT exist — the corrupt chunk was discarded and the transfer never completed.
        assertFalse("Corrupt chunk must not produce an output file",
                Files.exists(outputDir.resolve("corrupt-test.bin")));
    }

    @Test
    public void validChunkIsWrittenCorrectly() throws Exception {
        byte[] payload = "HelloUDP!".getBytes("UTF-8");

        try (DatagramSocket sender = new DatagramSocket()) {
            InetAddress localhost = InetAddress.getByName("127.0.0.1");

            sendMetadata(sender, localhost, "valid-test.bin", payload.length, 1, payload.length);
            sendChunk(sender, localhost, 0, crc32(payload), payload);

            Thread.sleep(400);
        }

        Path out = outputDir.resolve("valid-test.bin");
        assertTrue("Output file must exist after a valid transfer", Files.exists(out));
        assertArrayEquals("File contents must match sent payload", payload, Files.readAllBytes(out));
    }

    @Test
    public void outOfOrderChunksReassembled() throws Exception {
        byte[] chunk0 = "AAAA".getBytes("UTF-8");
        byte[] chunk1 = "BBBB".getBytes("UTF-8");
        int chunkSize = chunk0.length;
        long total = chunk0.length + chunk1.length;

        try (DatagramSocket sender = new DatagramSocket()) {
            InetAddress localhost = InetAddress.getByName("127.0.0.1");

            sendMetadata(sender, localhost, "ooo-test.bin", total, 2, chunkSize);
            // Deliberately send chunk 1 before chunk 0
            sendChunk(sender, localhost, 1, crc32(chunk1), chunk1);
            sendChunk(sender, localhost, 0, crc32(chunk0), chunk0);

            Thread.sleep(400);
        }

        Path out = outputDir.resolve("ooo-test.bin");
        assertTrue("Output file must exist", Files.exists(out));
        byte[] expected = new byte[chunk0.length + chunk1.length];
        System.arraycopy(chunk0, 0, expected, 0, chunk0.length);
        System.arraycopy(chunk1, 0, expected, chunk0.length, chunk1.length);
        assertArrayEquals("Chunks must be reassembled in correct order", expected,
                Files.readAllBytes(out));
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    private void sendMetadata(DatagramSocket s, InetAddress addr,
                               String fileName, long fileSize, int totalChunks, int chunkSize)
            throws Exception {
        TransferMetadata meta = new TransferMetadata(fileName, fileSize, totalChunks, chunkSize,
                Protocol.UDP);
        byte[] metaBytes = meta.serialize().getBytes("UTF-8");
        ByteBuffer buf = ByteBuffer.allocate(4 + metaBytes.length);
        buf.putInt(-1);
        buf.put(metaBytes);
        s.send(new DatagramPacket(buf.array(), buf.array().length, addr, PORT));
        Thread.sleep(20);
    }

    private void sendChunk(DatagramSocket s, InetAddress addr,
                            int seqNum, long checksum, byte[] data) throws Exception {
        ByteBuffer buf = ByteBuffer.allocate(4 + 8 + 4 + data.length);
        buf.putInt(seqNum);
        buf.putLong(checksum);
        buf.putInt(data.length);
        buf.put(data);
        s.send(new DatagramPacket(buf.array(), buf.array().length, addr, PORT));
        Thread.sleep(20);
    }

    private static long crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data);
        return crc.getValue();
    }
}
