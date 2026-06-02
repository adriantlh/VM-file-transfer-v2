# Code Guide — Line by Line

A walkthrough of every file in the project, in dependency order.

---

## Table of Contents

1. [Gradle build files](#gradle-build-files)
2. [core module](#core-module)
   - [Protocol.java](#protocoljava)
   - [PeerAddress.java](#peeraddressjava)
   - [Chunk.java](#chunkjava)
   - [TransferMetadata.java](#transfermetadatajava)
   - [TransferRequest.java](#transferrequestjava)
   - [TransportChannel.java](#transportchanneljava)
   - [Logger.java](#loggerjava)
3. [tcp module](#tcp-module)
   - [TcpSender.java](#tcpsenderjava)
   - [TcpReceiver.java](#tcpreceiverjava)
   - [TcpConnectionHandler.java](#tcpconnectionhandlerjava)
4. [udp module](#udp-module)
   - [UdpSender.java](#udpsenderjava)
   - [UdpReceiver.java](#udpreceiverjava)
5. [cli module](#cli-module)
   - [Config.java](#configjava)
   - [FolderWatcher.java](#folderwatcherjava)
   - [TransferOrchestrator.java](#transferorchestratorjava)
   - [Main.java](#mainjava)
6. [Design principles summary](#design-principles-summary)

---

## Gradle build files

### `settings.gradle`

```groovy
rootProject.name = 'file-transfer'   // Name of the entire project
include 'core', 'tcp', 'udp', 'cli'  // Declares four submodules; Gradle looks for each as a subfolder
```

### `build.gradle` (root)

```groovy
subprojects {                              // Everything inside applies to all four submodules
    apply plugin: 'java'                   // Gives each module compile/test/jar tasks

    sourceCompatibility = JavaVersion.VERSION_1_8   // Compile source as Java 8
    targetCompatibility = JavaVersion.VERSION_1_8   // Produce bytecode compatible with Java 8 JVM

    repositories {
        mavenCentral()                     // Where to download dependencies from
    }

    dependencies {
        testImplementation 'junit:junit:4.13.2'  // JUnit 4 available in every module's tests
    }

    test {
        useJUnit()                         // Tell Gradle to use JUnit 4 runner (not JUnit 5)
    }
}
```

### `cli/build.gradle`

```groovy
dependencies {
    implementation project(':core')   // cli can see core classes at compile + runtime
    implementation project(':tcp')    // cli can see tcp classes
    implementation project(':udp')    // cli can see udp classes
}

jar {
    archiveFileName = 'cli-1.0.0-all.jar'   // Output filename of the fat JAR
    manifest {
        attributes 'Main-Class': 'com.filetransfer.cli.Main'  // JVM entry point when you run the JAR
    }
    from {
        // Walk every dependency JAR and unzip its .class files into our JAR
        configurations.runtimeClasspath.collect { it.isDirectory() ? it : zipTree(it) }
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE  // If two deps have the same file path, keep the first
}
```

`tcp/build.gradle` and `udp/build.gradle` are identical in structure — they each declare
`implementation project(':core')`.
`core/build.gradle` is empty because core has no dependencies of its own.

---

## `core` module

### `Protocol.java`

```java
public enum Protocol {
    TCP,   // Use TcpSender / TcpReceiver
    UDP    // Use UdpSender / UdpReceiver
}
```

A two-value enum. Carried in `TransferRequest` and `TransferMetadata` to pass the protocol
choice from config through to the sender and on to the receiver.

---

### `PeerAddress.java`

```java
public class PeerAddress {
    private final String host;    // Hostname or IP of the remote node
    private final int tcpPort;    // Port TcpReceiver is bound to on that node
    private final int udpPort;    // Port UdpReceiver is bound to on that node
}
```

Immutable value object. Parsed from the `peers=` config line by `Config.getPeers()`.
One `PeerAddress` per remote node.

---

### `Chunk.java`

```java
public class Chunk implements Serializable {      // Serializable so ObjectOutputStream can write it
    private static final long serialVersionUID = 1L;  // Stable ID; prevents deserialization errors if the class changes

    private final int sequenceNumber;  // 0-based index of this chunk within the file
    private final byte[] data;         // Raw bytes of this chunk
    private final int length;          // How many bytes in data[] are valid (last chunk may be smaller)
    private final long checksum;       // CRC-32 computed at construction — immutable after creation
```

```java
    public Chunk(int sequenceNumber, byte[] data, int length) {
        this.sequenceNumber = sequenceNumber;
        this.data = data;
        this.length = length;
        this.checksum = crc32(data, length);  // Computed once here, stored forever
    }

    private static long crc32(byte[] data, int length) {
        CRC32 crc = new CRC32();          // Java standard library CRC-32 implementation
        crc.update(data, 0, length);      // Feed only the valid bytes (0 to length-1)
        return crc.getValue();            // Returns a long in range [0, 2^32 - 1]
    }
```

```java
    public boolean isChecksumValid() {
        return checksum == crc32(data, length);  // Recompute and compare; detects in-memory corruption
    }
```

```java
    // equals and hashCode are ONLY on sequenceNumber.
    // Two chunks with the same sequence number are "equal" regardless of their data.
    // This lets you put chunks in a Set to detect duplicates by position.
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
```

---

### `TransferMetadata.java`

Sent once before data chunks so the receiver can prepare — it needs to know the filename,
the total file size, and how many chunks to expect before it can declare the transfer complete.

```java
public class TransferMetadata {
    private final String fileName;       // Just the file name, no path (e.g. "report.pdf")
    private final long fileSizeBytes;    // Total bytes in the original file
    private final int totalChunks;       // How many Chunk objects will follow
    private final int chunkSizeBytes;    // Size of each chunk (last chunk may be smaller)
    private final Protocol protocol;     // TCP or UDP (informational on the receiver side)
```

**Why hand-rolled serialization?**
No external libraries are allowed. Metadata is encoded as a plain string:
```
fileName=report.pdf|fileSizeBytes=204800|totalChunks=4|chunkSizeBytes=65536|protocol=TCP
```

```java
    public String serialize() {
        return "fileName=" + escape(fileName)       // escape() handles | and \ in filenames
             + "|fileSizeBytes=" + fileSizeBytes    // numbers need no escaping
             + "|totalChunks=" + totalChunks
             + "|chunkSizeBytes=" + chunkSizeBytes
             + "|protocol=" + protocol.name();      // .name() gives "TCP" or "UDP"
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\")  // \ becomes \\ — must be done first to avoid double-escaping
                .replace("|", "\\|");   // | becomes \| — our field separator
    }
```

**Deserialization — character-by-character parser:**

```java
    private static Map<String, String> parseKV(String line) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0;
        int len = line.length();
        while (i < len) {
            int eq = line.indexOf('=', i);    // Find the = separating key from value
            if (eq < 0) break;
            String key = line.substring(i, eq);
            StringBuilder value = new StringBuilder();
            int j = eq + 1;
            while (j < len) {
                char c = line.charAt(j);
                if (c == '\\' && j + 1 < len) {   // Escape sequence: take the next char literally
                    value.append(line.charAt(j + 1));
                    j += 2;
                } else if (c == '|') {             // Unescaped pipe = end of this key=value pair
                    j++;
                    break;
                } else {
                    value.append(c);
                    j++;
                }
            }
            map.put(key, value.toString());
            i = j;   // Advance to the start of the next pair
        }
        return map;
    }
```

---

### `TransferRequest.java`

A value object that bundles everything needed to perform one transfer.
Created by `TransferOrchestrator` for each (file, peer) pair.

```java
public class TransferRequest {
    private final File sourceFile;           // The file on disk to send
    private final List<PeerAddress> targets; // Which peers to send to (orchestrator passes one at a time)
    private final Protocol protocol;         // TCP or UDP
    private final int chunkSizeBytes;        // How large each chunk should be (default 64 KB)
}
```

---

### `TransportChannel.java`

An interface defined for extensibility. Neither `TcpSender` nor `UdpSender` currently
implements it — they use `ObjectOutputStream` and `DatagramSocket` directly. It exists as
a contract if you wanted to write a generic transfer loop that doesn't care about the
underlying protocol.

```java
public interface TransportChannel {
    void send(Chunk chunk) throws IOException;    // Push one chunk out
    Chunk receive() throws IOException;           // Pull one chunk in (TCP only in practice)
    void close() throws IOException;
}
```

---

### `Logger.java`

```java
public final class Logger {
    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");  // e.g. 2026-05-29 14:30:00

    public static void info(String msg) {
        System.out.println("[" + ts() + "] INFO  " + msg);    // stdout
    }
    public static void warn(String msg) {
        System.err.println("[" + ts() + "] WARN  " + msg);    // stderr
    }
    public static void error(String msg, Throwable t) {
        System.err.println("[" + ts() + "] ERROR " + msg + ": " + t.getMessage()); // stderr + exception message
    }

    private static String ts() {
        return LocalDateTime.now().format(FMT);  // Current wall-clock time, formatted
    }
}
```

No singleton, no instance — every method is static. Deliberately minimal: no log levels
configuration, no file output, no logging framework.

---

## `tcp` module

### `TcpSender.java`

```java
public class TcpSender implements Closeable {
    private final PeerAddress peer;       // Who to connect to
    private Socket socket;                // The TCP connection
    private ObjectOutputStream oos;       // Java serialization stream layered over the socket
```

```java
    public void connect() throws IOException {
        socket = new Socket();
        // InetSocketAddress lets us pass a connect timeout (5 seconds).
        // Without this, connect() can hang indefinitely on an unreachable host.
        socket.connect(new InetSocketAddress(peer.getHost(), peer.getTcpPort()), 5000);

        // Wrap output in BufferedOutputStream for efficiency, then ObjectOutputStream for serialization.
        oos = new ObjectOutputStream(new BufferedOutputStream(socket.getOutputStream()));

        // CRITICAL: flush the OOS header immediately.
        // ObjectOutputStream writes a 4-byte magic header when constructed.
        // If we don't flush, it sits in the BufferedOutputStream's internal buffer.
        // The receiver's ObjectInputStream blocks in its constructor until it reads that header.
        // Not flushing here causes a deadlock.
        oos.flush();
    }
```

```java
    public void sendFile(TransferRequest request) throws IOException {
        File file = request.getSourceFile();
        int chunkSize = request.getChunkSizeBytes();
        long fileSize = file.length();
        // Ceiling division: a 100-byte file with 64-byte chunks needs 2 chunks (64 + 36).
        int totalChunks = fileSize == 0 ? 0 : (int) Math.ceil((double) fileSize / chunkSize);

        // 1. Send metadata first so receiver knows how many chunks to expect.
        TransferMetadata meta = new TransferMetadata(
                file.getName(), fileSize, totalChunks, chunkSize, request.getProtocol());
        oos.writeObject(meta.serialize());   // Sends as a String object
        oos.flush();

        // 2. Stream chunks sequentially.
        try (FileInputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[chunkSize];
            int seq = 0;
            int n;
            while ((n = fis.read(buf)) != -1) {   // read() returns -1 at EOF
                byte[] data = new byte[n];
                System.arraycopy(buf, 0, data, 0, n);        // Copy only the valid bytes
                oos.writeObject(new Chunk(seq++, data, n));  // Chunk computes its own CRC at construction
                oos.flush();   // Flush after each chunk so the receiver gets it immediately, not batched
            }
        }
    }
```

```java
    @Override
    public void close() {
        // Close OOS first (flushes + sends stream terminator), then the socket.
        // Each close is in its own try/catch so a failure on one doesn't skip the other.
        if (oos != null) { try { oos.close(); } catch (IOException ignored) {} }
        if (socket != null && !socket.isClosed()) { try { socket.close(); } catch (IOException ignored) {} }
    }
```

---

### `TcpReceiver.java`

```java
public class TcpReceiver implements Closeable {
    private final int port;
    private final Path outputDir;             // Where to write completed files
    private ServerSocket serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(false);  // Thread-safe stop flag
```

```java
    public void listen() throws IOException {
        serverSocket = new ServerSocket(port);   // Binds and starts listening immediately
        running.set(true);

        while (running.get()) {
            Socket client;
            try {
                client = serverSocket.accept();  // Blocks until a connection arrives
            } catch (IOException e) {
                // When close() is called it closes the ServerSocket, which unblocks accept() with an exception.
                // The running flag will be false at that point, so we break cleanly.
                if (running.get()) { Logger.error("TCP accept error", e); }
                break;
            }
            // Hand off to a new daemon thread immediately so accept() can loop back
            // and accept the next connection without waiting for this transfer to finish.
            Thread t = new Thread(new TcpConnectionHandler(client, outputDir));
            t.setDaemon(true);
            t.start();
        }
    }
```

```java
    @Override
    public void close() throws IOException {
        running.set(false);              // Signal the loop to stop
        if (serverSocket != null && !serverSocket.isClosed()) {
            serverSocket.close();        // Unblocks the blocking accept() call
        }
    }
```

---

### `TcpConnectionHandler.java`

One instance per accepted connection, runs in its own thread.

```java
    @Override
    public void run() {
        Path tempFile = null;
        String fileName = "unknown";
        try (ObjectInputStream ois =
                new ObjectInputStream(new BufferedInputStream(socket.getInputStream()))) {
            // OIS constructor reads the 4-byte header that TcpSender flushed during connect().

            String metaLine = (String) ois.readObject();           // First object is always the metadata string
            TransferMetadata meta = TransferMetadata.deserialize(metaLine);
            fileName = meta.getFileName();

            // createTempFile gives a unique name — prevents two concurrent transfers of the
            // same filename from clobbering each other's temp file.
            tempFile = Files.createTempFile(outputDir, ".transfer-", ".tmp");

            try (OutputStream out = Files.newOutputStream(tempFile, StandardOpenOption.WRITE)) {
                for (int i = 0; i < meta.getTotalChunks(); i++) {
                    Chunk chunk = (Chunk) ois.readObject();           // Blocks until the next chunk arrives
                    out.write(chunk.getData(), 0, chunk.getLength()); // Write only valid bytes
                }
            }

            Path dest = resolveDestination(outputDir, fileName);
            atomicMove(tempFile, dest);   // Rename temp → final name (atomic on most filesystems)
            tempFile = null;              // Null it so the catch block doesn't try to delete it
```

```java
        } catch (IOException | ClassNotFoundException e) {
            Logger.error("TCP transfer failed for " + fileName, e);
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (IOException ignored) {} // Clean up partial file
            }
        } finally {
            try { socket.close(); } catch (IOException ignored) {}  // Always close, even on success
        }
    }
```

```java
    private static void atomicMove(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
            // ATOMIC_MOVE: the rename happens as one filesystem operation.
            // A reader either sees the old file or the new file, never a partial write.
        } catch (AtomicMoveNotSupportedException e) {
            // Can fail if src and dst are on different volumes, or on some Windows configurations.
            // Fall back to a regular move.
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path resolveDestination(Path dir, String fileName) {
        Path dest = dir.resolve(fileName);
        if (!Files.exists(dest)) return dest;          // No conflict — use the name as-is
        // Collision: append _<timestamp> before the extension so neither file is lost.
        int dot = fileName.lastIndexOf('.');
        String ts = "_" + System.currentTimeMillis();
        if (dot >= 0) {
            return dir.resolve(fileName.substring(0, dot) + ts + fileName.substring(dot));
            // e.g. report.pdf → report_1716979200000.pdf
        }
        return dir.resolve(fileName + ts);             // No extension: report → report_1716979200000
    }
```

---

## `udp` module

### `UdpSender.java`

```java
public class UdpSender {
    private final PeerAddress peer;
    private final int interPacketDelayMs;  // Pause between datagrams to avoid flooding the receiver's socket buffer
```

```java
    public void sendFile(TransferRequest request) throws IOException {
        // ... compute totalChunks identically to TcpSender ...

        InetAddress addr = InetAddress.getByName(peer.getHost());  // DNS resolution happens once here
        int port = peer.getUdpPort();

        try (DatagramSocket socket = new DatagramSocket()) {
            // DatagramSocket() with no args binds to an ephemeral (OS-assigned) source port.
            // The receiver sees this source port and uses it as part of its transfer lookup key.
```

```java
            // --- Metadata datagram ---
            // Layout: [seqNum=-1 (4 bytes)][UTF-8 metadata string]
            // seqNum=-1 is the sentinel: "this is metadata, not a data chunk"
            byte[] metaBytes = meta.serialize().getBytes("UTF-8");
            ByteBuffer metaBuf = ByteBuffer.allocate(4 + metaBytes.length);
            metaBuf.putInt(-1);          // Big-endian 32-bit -1
            metaBuf.put(metaBytes);
            send(socket, metaBuf.array(), addr, port);
```

```java
            // --- Data datagrams ---
            // Layout per datagram:
            //   [seqNum (4 bytes)][checksum (8 bytes)][dataLength (4 bytes)][data (N bytes)]
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buf = new byte[chunkSize];
                int seq = 0;
                int n;
                while ((n = fis.read(buf)) != -1) {
                    byte[] data = new byte[n];
                    System.arraycopy(buf, 0, data, 0, n);
                    Chunk chunk = new Chunk(seq++, data, n);  // CRC-32 computed inside Chunk constructor

                    ByteBuffer bb = ByteBuffer.allocate(4 + 8 + 4 + n);
                    bb.putInt(chunk.getSequenceNumber());          // 4 bytes
                    bb.putLong(chunk.getChecksum());               // 8 bytes (CRC-32 fits in a long)
                    bb.putInt(chunk.getLength());                  // 4 bytes
                    bb.put(chunk.getData(), 0, chunk.getLength()); // N bytes
                    send(socket, bb.array(), addr, port);
                }
            }
        }
        // No read-back — the sender fires and forgets. There is no ACK or NACK.
    }
```

```java
    private void send(DatagramSocket socket, byte[] payload, InetAddress addr, int port)
            throws IOException {
        socket.send(new DatagramPacket(payload, payload.length, addr, port));
        if (interPacketDelayMs > 0) {
            try { Thread.sleep(interPacketDelayMs); }  // 1ms default — crude flood prevention
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }
```

---

### `UdpReceiver.java`

The most complex class in the project. It must handle:
- Multiple concurrent senders
- Out-of-order datagrams
- Corrupt datagrams
- Knowing when a transfer is complete without a FIN signal

```java
private static final int MAX_DATAGRAM = 65536 + 16 + 4;
// 65536 = max chunk data
// 8 = checksum, 4 = seqNum, 4 = dataLength = 16 bytes of header
// +4 for the outer seqNum field that precedes the header
// A single byte[] is allocated once and reused for every receive() call.

private final Map<String, TransferState> activeTransfers = new ConcurrentHashMap<>();
// Key: "senderIP:senderPort"
// A sender opens one DatagramSocket per file, so its source port is stable for the whole transfer.
// Different senders have different source ports, so concurrent transfers from different nodes don't collide.
```

```java
    public void listen() throws IOException {
        socket = new DatagramSocket(port);
        running = true;

        byte[] buf = new byte[MAX_DATAGRAM];   // Reused buffer — safe because this loop is single-threaded
        while (running) {
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            socket.receive(pkt);   // Blocks until a datagram arrives; throws SocketException when close() is called

            String senderKey = pkt.getAddress().getHostAddress() + ":" + pkt.getPort();
            int len = pkt.getLength();   // Actual bytes received (may be less than buf.length)

            ByteBuffer bb = ByteBuffer.wrap(buf, 0, len);  // A view over just the received bytes
            int seqNum = bb.getInt();   // Read first 4 bytes as a big-endian int

            if (seqNum == -1) {
                // Metadata packet
                byte[] metaBytes = new byte[len - 4];
                bb.get(metaBytes);
                handleMetadata(senderKey, new String(metaBytes, "UTF-8"));
            } else {
                // Data chunk: checksum(8) + length(4) + data(N)
                long checksum = bb.getLong();
                int chunkLen  = bb.getInt();
                byte[] chunkData = new byte[chunkLen];
                bb.get(chunkData);
                handleChunk(senderKey, seqNum, checksum, chunkData, chunkLen);
            }
        }
    }
```

```java
    private void handleMetadata(String senderKey, String metaLine) {
        TransferMetadata meta = TransferMetadata.deserialize(metaLine);

        // Pre-allocate the file to its full size.
        // This means chunk writes at any byte offset will succeed immediately —
        // no need to "fill in" skipped gaps because the space already exists on disk.
        RandomAccessFile raf = new RandomAccessFile(tmp.toFile(), "rw");
        if (meta.getFileSizeBytes() > 0) {
            raf.setLength(meta.getFileSizeBytes());  // Extends the file, filling with zeros
        }

        TransferState state = new TransferState(meta, tmp, raf);
        activeTransfers.put(senderKey, state);

        // Special case: empty file has 0 chunks so handleChunk is never called.
        // Finalize immediately so the output file is created.
        if (meta.getTotalChunks() == 0) { finalizeTransfer(senderKey, state); }
    }
```

```java
    private void handleChunk(String senderKey, int seqNum, long checksum,
                              byte[] chunkData, int chunkLen) {
        TransferState state = activeTransfers.get(senderKey);
        if (state == null) { /* late arrival after completion, or metadata was lost */ return; }

        // Verify integrity
        CRC32 crc = new CRC32();
        crc.update(chunkData, 0, chunkLen);
        if (crc.getValue() != checksum) {
            Logger.warn("CRC mismatch seq=" + seqNum + " — discarding");
            return;   // Silently drop the chunk; the transfer keeps running but this chunk is lost
        }

        // Cast to long BEFORE multiplying to prevent int overflow on large files.
        // e.g. seqNum=1000, chunkSize=65536 → 65,536,000 which overflows a 32-bit int.
        long offset = (long) seqNum * state.meta.getChunkSizeBytes();

        synchronized (state) {
            // synchronized(state) guards seek+write and received.set as one atomic unit.
            // Without this, two datagrams processed close together could interleave seeks and corrupt the file.
            state.raf.seek(offset);                        // Jump to the correct position
            state.raf.write(chunkData, 0, chunkLen);       // Write the data there
            state.received.set(seqNum);                    // Mark this sequence number as received

            if (isComplete(state)) { finalizeTransfer(senderKey, state); }
        }
    }
```

```java
    private boolean isComplete(TransferState state) {
        int total = state.meta.getTotalChunks();
        if (state.received.cardinality() < total) return false;  // Fast path: not enough bits set yet
        for (int i = 0; i < total; i++) {
            if (!state.received.get(i)) return false;            // Slow path: verify every position
        }
        return true;
        // Why both? cardinality() is O(n/64) — fast. The loop is O(n) but only runs when
        // cardinality == total, which is the rare completion moment.
    }
```

```java
    private static final class TransferState {
        final TransferMetadata meta;
        final Path tmpFile;
        final RandomAccessFile raf;   // Allows seek() — essential for writing out-of-order chunks
        final BitSet received;         // One bit per expected chunk; set when a valid chunk arrives
        volatile boolean complete;     // Guards against double-finalization
    }
```

---

## `cli` module

### `Config.java`

```java
    public Config() throws IOException {
        props = new Properties();
        try (InputStream is = new FileInputStream("config.properties")) {
            props.load(is);   // Reads key=value lines; handles # comments and line continuation
        }
        // If config.properties is missing, FileInputStream throws with a clear message immediately.
    }

    public List<PeerAddress> getPeers() {
        String raw = props.getProperty("peers", "").trim();
        // "192.168.1.10:9000:9001, 192.168.1.20:9000:9001"
        // Split on comma → ["192.168.1.10:9000:9001", " 192.168.1.20:9000:9001"]
        // Split each on colon → [host, tcpPort, udpPort]
        for (String entry : raw.split(",")) {
            String[] parts = entry.trim().split(":");
            if (parts.length != 3) throw new IllegalStateException("Invalid peer: " + entry);
            list.add(new PeerAddress(parts[0], parseInt(parts[1]), parseInt(parts[2])));
        }
    }
```

---

### `FolderWatcher.java`

```java
    private void run() {
        try (WatchService ws = FileSystems.getDefault().newWatchService()) {
            // WatchService is OS-native: inotify on Linux, FSEvents on macOS, ReadDirectoryChangesW on Windows.
            watchDir.register(ws, StandardWatchEventKinds.ENTRY_CREATE);  // Only subscribe to file creation events

            while (!Thread.currentThread().isInterrupted()) {
                WatchKey key = ws.take();   // Blocks until at least one event is queued
                                            // More efficient than polling with a timeout

                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) continue;
                    // OVERFLOW means events were dropped because the queue was full — skip silently

                    Path name = ((WatchEvent<Path>) event).context();  // Just the filename, not full path
                    String nameStr = name.toString();

                    if (nameStr.startsWith(".") || nameStr.endsWith(".tmp")) continue;
                    // Skip dot-files (hidden on Linux) and .tmp files (may still be mid-write)

                    Path full = watchDir.resolve(name);       // Full path = watchDir + filename
                    if (Files.isRegularFile(full)) {          // Skip directories and symlinks
                        onNewFile.accept(full);               // Call the lambda TransferOrchestrator gave us
                    }
                }

                if (!key.reset()) break;
                // reset() re-arms the key so it can receive more events.
                // Returns false if the watched directory was deleted — stop watching.
            }
        }
    }
```

---

### `TransferOrchestrator.java`

```java
    public TransferOrchestrator(Config config) {
        this.config = config;
        int peers = Math.max(1, config.getPeers().size());
        this.executor = Executors.newFixedThreadPool(peers);
        // Pool size = number of peers.
        // For each file, one task is submitted per peer, so all peers can receive simultaneously.
        // Math.max(1, ...) ensures the pool is valid even when the peers list is empty.
    }
```

```java
    public void onFileDetected(Path file) {
        for (PeerAddress peer : config.getPeers()) {
            final TransferRequest req = new TransferRequest(
                    file.toFile(), Collections.singletonList(peer),
                    config.getDefaultProtocol(), config.getChunkSizeBytes());

            executor.submit(() -> {
                try {
                    sendFile(req, peer);    // Blocks until the send completes or throws
                    moveToCompleted(file);  // On success, move out of inbox
                } catch (Exception e) {
                    Logger.error("Transfer failed: " + file.getFileName() + " -> " + peer, e);
                    // File stays in inbox/ — operator can inspect logs and retry manually
                }
            });
        }
    }
```

```java
    private void moveToCompleted(Path file) {
        Path dest = config.getCompletedDir().resolve(file.getFileName());
        try {
            try {
                Files.move(file, dest, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(file, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (NoSuchFileException e) {
            // Normal race condition with multiple peers: another peer's task already moved the file.
            // The file was sent successfully so this is not an error.
        } catch (IOException e) {
            Logger.error("Could not move to completed", e);
        }
    }
```

---

### `Main.java`

```java
    public static void main(String[] args) {
        // 1. Load config — exits immediately with a clear message if config.properties is missing.
        Config config = new Config();

        // 2. Create working directories idempotently (createDirectories is a no-op if they exist).
        Files.createDirectories(config.getInboxDir());
        Files.createDirectories(config.getOutboxDir());
        Files.createDirectories(config.getCompletedDir());

        // 3. Start receivers in daemon threads.
        //    Daemon threads are killed automatically when the main thread exits,
        //    so they don't keep the JVM alive on their own.
        TcpReceiver tcpReceiver = new TcpReceiver(config.getTcpPort(), config.getCompletedDir());
        new Thread(() -> { tcpReceiver.listen(); }, "tcp-receiver").start();

        UdpReceiver udpReceiver = new UdpReceiver(config.getUdpPort(), config.getCompletedDir());
        new Thread(() -> { udpReceiver.listen(); }, "udp-receiver").start();

        // 4. Start the folder watcher (also runs in a daemon thread internally).
        TransferOrchestrator orchestrator = new TransferOrchestrator(config);
        new FolderWatcher(config.getInboxDir(), orchestrator::onFileDetected).start();

        // 5. Register a shutdown hook — runs when the JVM receives SIGTERM or Ctrl+C.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            tcpReceiver.close();     // Unblocks ServerSocket.accept()
            udpReceiver.close();     // Unblocks DatagramSocket.receive()
            orchestrator.shutdown(); // Waits up to 30s for in-flight transfers to finish
        }));

        // 6. Block the main thread forever.
        //    Without this, main() would return, all daemon threads would be killed, and the JVM would exit.
        Thread.currentThread().join();
    }
```

---

## Design principles summary

| Principle | Where applied |
|-----------|---------------|
| **Immutability** | `Chunk`, `PeerAddress`, `TransferMetadata` — all fields are `final` |
| **Single responsibility** | Each class does one thing: `TcpSender` sends, `TcpReceiver` accepts connections, `TcpConnectionHandler` handles one connection |
| **No external dependencies** | CRC-32 from `java.util.zip`, serialization from `java.io`, file watching from `java.nio.file` |
| **Clean shutdown** | `Closeable` on both receivers; shutdown hook calls `close()` and `shutdown()` on everything |
| **Temp-file safety** | Transfers write to a uniquely named temp file; only on full completion is it atomically renamed — a crashed transfer never leaves a partial file at the final path |
| **Out-of-order UDP** | `RandomAccessFile.seek()` writes each chunk at `seqNum × chunkSize` byte offset, so arrival order does not matter |
| **Unidirectional UDP** | `UdpSender` fires datagrams and never reads back; there is no ACK, NACK, or retransmit — corrupt or lost chunks are silently dropped |
