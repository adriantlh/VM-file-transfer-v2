package com.filetransfer.tcp;

import com.filetransfer.core.PeerAddress;
import com.filetransfer.core.Protocol;
import com.filetransfer.core.TransferRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.Random;

import static org.junit.Assert.*;

/**
 * Integration test: sends a file over localhost TCP and verifies the received
 * copy is bit-for-bit identical to the original via SHA-256.
 */
public class TcpIntegrationTest {

    private static final int PORT = 19502;

    private Path tempDir;
    private TcpReceiver receiver;
    private Thread receiverThread;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("tcp-int-test");
        receiver = new TcpReceiver(PORT, tempDir);
        receiverThread = new Thread(() -> {
            try { receiver.listen(); } catch (IOException ignored) {}
        }, "test-tcp-receiver");
        receiverThread.setDaemon(true);
        receiverThread.start();
        Thread.sleep(150); // let the ServerSocket bind
    }

    @After
    public void tearDown() throws Exception {
        receiver.close();
        receiverThread.interrupt();
    }

    // -----------------------------------------------------------------------

    @Test
    public void smallTextFileTransferred() throws Exception {
        byte[] content = "Hello, TCP file transfer!".getBytes("UTF-8");
        transferAndVerify("hello.txt", content);
    }

    @Test
    public void binaryFileTransferred() throws Exception {
        byte[] content = new byte[4096];
        new Random(42).nextBytes(content);
        transferAndVerify("random.bin", content);
    }

    @Test
    public void multiChunkFileTransferred() throws Exception {
        // 3 chunks of 1 KB each with a 1 KB chunk size
        byte[] content = new byte[3 * 1024];
        new Random(7).nextBytes(content);
        transferAndVerify("multi.bin", content, 1024);
    }

    @Test
    public void emptyFileTransferred() throws Exception {
        transferAndVerify("empty.bin", new byte[0]);
    }

    // -----------------------------------------------------------------------

    private void transferAndVerify(String name, byte[] content) throws Exception {
        transferAndVerify(name, content, 65536);
    }

    private void transferAndVerify(String name, byte[] content, int chunkSize) throws Exception {
        // Use a dedicated subdirectory so the source filename exactly matches `name`
        // and doesn't collide with files written into tempDir by the receiver.
        Path sourceDir = Files.createTempDirectory(tempDir, "src-");
        Path source = sourceDir.resolve(name);
        Files.write(source, content);

        PeerAddress peer = new PeerAddress("127.0.0.1", PORT, 0);
        TransferRequest req = new TransferRequest(
                source.toFile(),
                Collections.singletonList(peer),
                Protocol.TCP,
                chunkSize);

        try (TcpSender sender = new TcpSender(peer)) {
            sender.connect();
            sender.sendFile(req);
        }

        // Give the handler thread time to write and move the file
        Thread.sleep(500);

        Path received = tempDir.resolve(name);
        assertTrue("Received file must exist: " + name, Files.exists(received));

        byte[] receivedBytes = Files.readAllBytes(received);
        assertArrayEquals("SHA-256 of received file must match original",
                sha256(content), sha256(receivedBytes));
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }
}
