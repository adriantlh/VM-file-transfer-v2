# Step-by-Step Tutorial — Building the File Transfer App from Scratch

This tutorial walks through every file in the project, shows the full code, and explains
what each line does in plain language. Work through it in order — each step builds on the
previous one.

---

## Prerequisites

- Java 8 JDK installed (`java -version` and `javac -version` both show 1.8)
- Gradle 8+ installed, **or** use the wrapper that comes with the project

---

## Step 1 — Create the project structure

Create this folder layout by hand:

```
file-transfer/
├── core/src/main/java/com/filetransfer/core/
├── core/src/test/java/com/filetransfer/core/
├── tcp/src/main/java/com/filetransfer/tcp/
├── tcp/src/test/java/com/filetransfer/tcp/
├── udp/src/main/java/com/filetransfer/udp/
├── udp/src/test/java/com/filetransfer/udp/
├── cli/src/main/java/com/filetransfer/cli/
└── cli/src/main/resources/
```

---

## Step 2 — Gradle build files

### `settings.gradle` — tells Gradle about all four modules

```groovy
rootProject.name = 'file-transfer'
include 'core', 'tcp', 'udp', 'cli'
```

### `build.gradle` (root) — shared settings for every module

```groovy
subprojects {
    apply plugin: 'java'
    java {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    dependencies {
        testImplementation 'junit:junit:4.13.2'
    }
}
```

`subprojects { }` applies the same config to all four modules so you don't repeat it.

### `core/build.gradle` — no dependencies (it's the shared foundation)

```groovy
// empty — core depends on nothing
```

### `tcp/build.gradle`

```groovy
dependencies {
    implementation project(':core')
}
```

### `udp/build.gradle`

```groovy
dependencies {
    implementation project(':core')
}
```

### `cli/build.gradle` — depends on everything and produces the runnable JAR

```groovy
dependencies {
    implementation project(':core')
    implementation project(':tcp')
    implementation project(':udp')
}

jar {
    archiveFileName = 'cli-1.0.0-all.jar'
    manifest {
        attributes 'Main-Class': 'com.filetransfer.cli.Main'
    }
    // Unpack every dependency JAR and include its contents in our JAR
    // so "java -jar cli-1.0.0-all.jar" works without a classpath
    from {
        configurations.runtimeClasspath.collect {
            it.isDirectory() ? it : zipTree(it)
        }
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
```

---

## Step 3 — The `core` module

`core` holds the data types that both sender and receiver must agree on.
No sockets, no files on disk, no user interface — just plain Java objects.

---

### `Protocol.java`

```java
package com.filetransfer.core;

public enum Protocol { TCP, UDP }
```

An enum with two values. Used everywhere to decide which transport to use.
Using an enum instead of a String means you can't accidentally pass `"tcp"` with
the wrong capitalisation.

---

### `PeerAddress.java`

```java
package com.filetransfer.core;

public class PeerAddress {

    private final String host;
    private final int tcpPort;
    private final int udpPort;

    public PeerAddress(String host, int tcpPort, int udpPort) {
        this.host    = host;
        this.tcpPort = tcpPort;
        this.udpPort = udpPort;
    }

    public String getHost()   { return host; }
    public int getTcpPort()   { return tcpPort; }
    public int getUdpPort()   { return udpPort; }

    @Override
    public String toString() {
        return host + ":" + tcpPort + "/" + udpPort;
    }
}
```

A simple container for a peer's address. One peer has two ports because the same
remote node listens on one port for TCP and a different port for UDP.

All fields are `final` — once you create a `PeerAddress` you cannot accidentally
change it.

---

### `Chunk.java`

A `Chunk` is one piece of a file. Large files are split into many chunks.

```java
package com.filetransfer.core;

import java.io.Serializable;
import java.util.zip.CRC32;

public class Chunk implements Serializable {

    private static final long serialVersionUID = 1L;

    private final int    sequenceNumber;  // position in the file (0, 1, 2, ...)
    private final byte[] data;            // the actual bytes
    private final int    length;          // how many bytes in data are valid
    private final long   checksum;        // CRC-32 of the data

    public Chunk(int sequenceNumber, byte[] data, int length) {
        this.sequenceNumber = sequenceNumber;
        this.data           = data;
        this.length         = length;
        // Compute checksum immediately so it travels with the data
        CRC32 crc = new CRC32();
        crc.update(data, 0, length);
        this.checksum = crc.getValue();
    }

    public int    getSequenceNumber() { return sequenceNumber; }
    public byte[] getData()           { return data; }
    public int    getLength()         { return length; }
    public long   getChecksum()       { return checksum; }

    /** Recompute the CRC and check it still matches — detects corruption. */
    public boolean isChecksumValid() {
        CRC32 crc = new CRC32();
        crc.update(data, 0, length);
        return crc.getValue() == checksum;
    }

    /** Two chunks are "equal" if they have the same sequence number. */
    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Chunk)) return false;
        return sequenceNumber == ((Chunk) o).sequenceNumber;
    }

    @Override
    public int hashCode() { return sequenceNumber; }
}
```

**Key points:**

- `implements Serializable` — the TCP sender writes Chunk objects directly to an
  `ObjectOutputStream`, so Java must be able to convert them to bytes automatically.
  The `serialVersionUID` prevents version-mismatch errors.

- `length` is stored separately from `data.length` because the last chunk of a file
  is usually shorter than the chunk size. Rather than allocating a smaller array for
  each last chunk, we reuse the same buffer and track how many bytes are actually valid.

- CRC-32 is computed once at construction time and stored. The receiver calls
  `isChecksumValid()` to detect any corruption that happened in transit.

---

### `TransferMetadata.java`

Metadata is sent before the file data so the receiver knows the filename,
total size, number of chunks, etc.

```java
package com.filetransfer.core;

import java.util.LinkedHashMap;
import java.util.Map;

public class TransferMetadata {

    private final String   fileName;
    private final long     fileSizeBytes;
    private final int      totalChunks;
    private final int      chunkSizeBytes;
    private final Protocol protocol;
    private final String   fileMd5;      // "" means no MD5 check
    private final boolean  compressed;   // true = payload is GZIP compressed
    private final int      stride;       // UDP seek offset per chunk

    // Convenience constructor — no MD5, no compression, stride = chunkSize
    public TransferMetadata(String fileName, long fileSizeBytes, int totalChunks,
                            int chunkSizeBytes, Protocol protocol) {
        this(fileName, fileSizeBytes, totalChunks, chunkSizeBytes,
             protocol, "", false, chunkSizeBytes);
    }

    // Constructor with MD5 only
    public TransferMetadata(String fileName, long fileSizeBytes, int totalChunks,
                            int chunkSizeBytes, Protocol protocol, String fileMd5) {
        this(fileName, fileSizeBytes, totalChunks, chunkSizeBytes,
             protocol, fileMd5, false, chunkSizeBytes);
    }

    // Full constructor
    public TransferMetadata(String fileName, long fileSizeBytes, int totalChunks,
                            int chunkSizeBytes, Protocol protocol, String fileMd5,
                            boolean compressed, int stride) {
        this.fileName      = fileName;
        this.fileSizeBytes = fileSizeBytes;
        this.totalChunks   = totalChunks;
        this.chunkSizeBytes = chunkSizeBytes;
        this.protocol      = protocol;
        this.fileMd5       = fileMd5 != null ? fileMd5 : "";
        this.compressed    = compressed;
        this.stride        = stride > 0 ? stride : chunkSizeBytes;
    }

    public String   getFileName()      { return fileName; }
    public long     getFileSizeBytes() { return fileSizeBytes; }
    public int      getTotalChunks()   { return totalChunks; }
    public int      getChunkSizeBytes(){ return chunkSizeBytes; }
    public Protocol getProtocol()      { return protocol; }
    public String   getFileMd5()       { return fileMd5; }
    public boolean  isCompressed()     { return compressed; }
    public int      getStride()        { return stride; }

    // -----------------------------------------------------------------------
    // Serialization: turn the object into a string like:
    //   fileName=report.pdf|fileSizeBytes=204800|totalChunks=4|...
    // -----------------------------------------------------------------------

    public String serialize() {
        StringBuilder sb = new StringBuilder();
        sb.append("fileName=").append(escape(fileName))
          .append("|fileSizeBytes=").append(fileSizeBytes)
          .append("|totalChunks=").append(totalChunks)
          .append("|chunkSizeBytes=").append(chunkSizeBytes)
          .append("|protocol=").append(protocol.name());
        if (!fileMd5.isEmpty())       sb.append("|md5=").append(fileMd5);
        if (compressed)               sb.append("|compressed=true");
        if (stride != chunkSizeBytes) sb.append("|stride=").append(stride);
        return sb.toString();
    }

    public static TransferMetadata deserialize(String line) {
        Map<String, String> map = parseKV(line);
        String   fileName      = map.get("fileName");
        long     fileSize      = Long.parseLong(map.getOrDefault("fileSizeBytes", "0"));
        int      totalChunks   = Integer.parseInt(map.getOrDefault("totalChunks", "0"));
        int      chunkSize     = Integer.parseInt(map.getOrDefault("chunkSizeBytes", "65536"));
        Protocol protocol      = Protocol.valueOf(map.getOrDefault("protocol", "TCP"));
        String   md5           = map.getOrDefault("md5", "");
        boolean  compressed    = "true".equals(map.get("compressed"));
        int      stride        = Integer.parseInt(map.getOrDefault("stride",
                                     String.valueOf(chunkSize)));
        return new TransferMetadata(fileName, fileSize, totalChunks, chunkSize,
                                    protocol, md5, compressed, stride);
    }

    // -----------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------

    /** Backslash-escape | and \ so they don't break the key=value format. */
    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("|", "\\|");
    }

    /**
     * Parse "key=value|key=value|..." respecting backslash escapes.
     * Keys are simple identifiers (no special chars). Only values are escaped.
     */
    private static Map<String, String> parseKV(String line) {
        Map<String, String> map = new LinkedHashMap<>();
        int i = 0, len = line.length();
        while (i < len) {
            int eq = line.indexOf('=', i);
            if (eq < 0) break;
            String key = line.substring(i, eq);
            StringBuilder value = new StringBuilder();
            int j = eq + 1;
            while (j < len) {
                char c = line.charAt(j);
                if (c == '\\' && j + 1 < len) {
                    value.append(line.charAt(j + 1)); // escaped char
                    j += 2;
                } else if (c == '|') {
                    j++;
                    break;                             // end of this value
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
```

**Why a custom string format instead of JSON?**

JSON needs a library or a complex parser. Our format is just `key=value` pairs
separated by `|`. The only tricky part is that the filename can contain `|` or `\`,
so we escape those two characters. Everything else (numbers, enum names, hex strings)
is safe to put directly in the string.

**Why `getOrDefault` when deserializing?**

New fields like `md5`, `compressed`, and `stride` were added after the original
format. Using `getOrDefault` means an older sender that doesn't include those fields
still works — the receiver just uses sensible defaults.

---

### `TransferRequest.java`

Bundles everything the sender needs to know before starting a transfer.

```java
package com.filetransfer.core;

import java.io.File;
import java.util.List;

public class TransferRequest {

    private final File     sourceFile;
    private final List<PeerAddress> targets;
    private final Protocol protocol;
    private final int      chunkSizeBytes;
    private final boolean  compress;           // GZIP the data before TCP send
    private final String   relativeFileName;   // e.g. "project/src/Main.java"

    // Minimal constructor — no compression, use the file's own name
    public TransferRequest(File sourceFile, List<PeerAddress> targets, Protocol protocol) {
        this(sourceFile, targets, protocol, 65536, false, null);
    }

    // With custom chunk size
    public TransferRequest(File sourceFile, List<PeerAddress> targets,
                           Protocol protocol, int chunkSizeBytes) {
        this(sourceFile, targets, protocol, chunkSizeBytes, false, null);
    }

    // Full constructor
    public TransferRequest(File sourceFile, List<PeerAddress> targets, Protocol protocol,
                           int chunkSizeBytes, boolean compress, String relativeFileName) {
        this.sourceFile       = sourceFile;
        this.targets          = targets;
        this.protocol         = protocol;
        this.chunkSizeBytes   = chunkSizeBytes;
        this.compress         = compress;
        this.relativeFileName = relativeFileName;
    }

    public File     getSourceFile()           { return sourceFile; }
    public List<PeerAddress> getTargets()     { return targets; }
    public Protocol getProtocol()             { return protocol; }
    public int      getChunkSizeBytes()       { return chunkSizeBytes; }
    public boolean  isCompress()              { return compress; }

    /**
     * The filename that will appear in TransferMetadata.
     * For folder transfers this includes the directory path, e.g. "project/src/Main.java".
     * For single-file transfers this is just the filename, e.g. "report.pdf".
     */
    public String getEffectiveFileName() {
        return relativeFileName != null ? relativeFileName : sourceFile.getName();
    }
}
```

---

### `HashUtil.java`

Computes an MD5 checksum for a whole file. Used to verify the file arrived intact.

```java
package com.filetransfer.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

public final class HashUtil {

    private HashUtil() {}   // utility class — no instances

    public static String md5Hex(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buf = new byte[65536];  // read 64 KB at a time
                int n;
                while ((n = fis.read(buf)) != -1) {
                    md.update(buf, 0, n);      // feed each chunk into the digest
                }
            }
            return bytesToHex(md.digest());    // final 16-byte hash → hex string
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("MD5 not available", e);
        }
    }

    public static String md5Hex(Path path) throws IOException {
        return md5Hex(path.toFile());
    }

    /** Convert a byte array like {0xDE, 0xAD} to the string "dead". */
    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }
}
```

The MD5 hash of a file is a 32-character hex string (e.g. `d41d8cd98f00b204e9800998ecf8427e`).
If even one byte changes, the hash changes completely. The sender computes the hash and
includes it in TransferMetadata. The receiver recomputes after receiving all data and
compares. If they don't match, something was corrupted.

---

### `TransferEvent.java`

Represents one event in the transfer lifecycle. Used to populate the web dashboard.

```java
package com.filetransfer.core;

public class TransferEvent {

    public enum Kind {
        SEND_START, SEND_OK, SEND_FAIL,
        RECV_OK,    RECV_FAIL
    }

    private final long     timestamp;      // System.currentTimeMillis() at creation
    private final Kind     kind;
    private final String   fileName;
    private final String   peer;           // IP address of the other side
    private final Protocol protocol;
    private final long     fileSizeBytes;
    private final String   detail;         // error message on FAIL events, "" otherwise

    public TransferEvent(Kind kind, String fileName, String peer,
                         Protocol protocol, long fileSizeBytes, String detail) {
        this.timestamp     = System.currentTimeMillis();
        this.kind          = kind;
        this.fileName      = fileName != null ? fileName : "";
        this.peer          = peer     != null ? peer     : "";
        this.protocol      = protocol;
        this.fileSizeBytes = fileSizeBytes;
        this.detail        = detail   != null ? detail   : "";
    }

    public long     getTimestamp()     { return timestamp; }
    public Kind     getKind()          { return kind; }
    public String   getFileName()      { return fileName; }
    public String   getPeer()          { return peer; }
    public Protocol getProtocol()      { return protocol; }
    public long     getFileSizeBytes() { return fileSizeBytes; }
    public String   getDetail()        { return detail; }

    /**
     * Convert this event to a JSON string.
     * Hand-rolled — no external JSON library needed.
     */
    public String toJson() {
        return "{"
             + "\"kind\":\""     + kind.name()    + "\","
             + "\"fileName\":"   + jsonStr(fileName) + ","
             + "\"peer\":"       + jsonStr(peer)     + ","
             + "\"protocol\":\"" + protocol.name() + "\","
             + "\"fileSize\":"   + fileSizeBytes   + ","
             + "\"timestamp\":"  + timestamp       + ","
             + "\"detail\":"     + jsonStr(detail)
             + "}";
    }

    /** Wrap a string in quotes, escaping backslashes, quotes and control chars. */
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
```

`TransferEvent` lives in `core` so that the `tcp` and `udp` modules can produce events
without depending on `cli`. The events flow up to the dashboard via a callback
(`Consumer<TransferEvent>`) that is injected from `Main`.

---

### `Logger.java`

A simple timestamp logger. No external framework needed.

```java
package com.filetransfer.core;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public class Logger {

    private static final DateTimeFormatter FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    public static void info(String message) {
        System.out.println(format("INFO ", message));
    }

    public static void warn(String message) {
        System.err.println(format("WARN ", message));
    }

    public static void error(String message, Throwable t) {
        System.err.println(format("ERROR", message + ": " + t.getMessage()));
    }

    private static String format(String level, String message) {
        return "[" + LocalDateTime.now().format(FMT) + "] " + level + " " + message;
    }
}
```

`info` writes to stdout. `warn` and `error` write to stderr so they can be
redirected separately in production. The format `[2026-06-02 14:30:01] INFO  ...`
is easy to grep and sort.

---

## Step 4 — The `tcp` module

---

### `TcpSender.java`

The sender opens a TCP connection to one peer and sends a file chunk by chunk.

```java
package com.filetransfer.tcp;

import com.filetransfer.core.*;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.zip.GZIPOutputStream;

public class TcpSender implements Closeable {

    private static final int  MAX_CONNECT_ATTEMPTS = 5;
    private static final long RETRY_DELAY_MS       = 2000;

    private final PeerAddress peer;
    private Socket            socket;
    private ObjectOutputStream oos;

    public TcpSender(PeerAddress peer) {
        this.peer = peer;
    }

    /**
     * Open the TCP connection.
     * Retries up to 5 times with a 2-second pause between attempts
     * in case the receiver hasn't started yet.
     */
    public void connect() throws IOException {
        IOException lastException = null;
        for (int attempt = 1; attempt <= MAX_CONNECT_ATTEMPTS; attempt++) {
            try {
                socket = new Socket();
                socket.connect(
                    new InetSocketAddress(peer.getHost(), peer.getTcpPort()), 5000);

                // IMPORTANT: create OOS first, then flush immediately.
                // ObjectOutputStream writes a 4-byte magic header on construction.
                // The receiver's ObjectInputStream blocks until it reads those 4 bytes.
                // If we don't flush, the header sits in the buffer and both sides
                // wait forever (deadlock).
                oos = new ObjectOutputStream(
                          new BufferedOutputStream(socket.getOutputStream()));
                oos.flush();
                return; // success
            } catch (IOException e) {
                lastException = e;
                if (socket != null) {
                    try { socket.close(); } catch (IOException ignored) {}
                    socket = null;
                }
                Logger.warn("TCP connect attempt " + attempt + "/" + MAX_CONNECT_ATTEMPTS
                        + " to " + peer + " failed: " + e.getMessage());
                if (attempt < MAX_CONNECT_ATTEMPTS) {
                    try { Thread.sleep(RETRY_DELAY_MS); }
                    catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Interrupted during retry", ie);
                    }
                }
            }
        }
        throw lastException;
    }

    /**
     * Send a file.
     * If compression is requested the file is first compressed to a temp file,
     * then the compressed bytes are chunked and sent.
     */
    public void sendFile(TransferRequest request) throws IOException {
        if (oos == null) throw new IllegalStateException("call connect() first");

        File    file      = request.getSourceFile();
        int     chunkSize = request.getChunkSizeBytes();
        boolean compress  = request.isCompress();

        // --- optional GZIP compression ---
        Path tempCompressed = null;
        try {
            if (compress) {
                tempCompressed = Files.createTempFile(".gz-send-", ".tmp");
                // Stream the source file through GZIPOutputStream into the temp file
                try (FileInputStream  fis = new FileInputStream(file);
                     OutputStream     out = new GZIPOutputStream(
                                               Files.newOutputStream(tempCompressed))) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = fis.read(buf)) != -1) out.write(buf, 0, n);
                }
                file = tempCompressed.toFile(); // send the compressed version
            }

            // --- compute metadata ---
            long   fileSize    = file.length();
            int    totalChunks = fileSize == 0 ? 0
                               : (int) Math.ceil((double) fileSize / chunkSize);
            String md5         = HashUtil.md5Hex(file);

            TransferMetadata meta = new TransferMetadata(
                    request.getEffectiveFileName(), fileSize, totalChunks,
                    chunkSize, request.getProtocol(), md5, compress, chunkSize);

            // --- send metadata string ---
            oos.writeObject(meta.serialize());
            oos.flush();

            // --- send chunks ---
            try (FileInputStream fis = new FileInputStream(file)) {
                byte[] buf = new byte[chunkSize];
                int seq = 0, n;
                while ((n = fis.read(buf)) != -1) {
                    byte[] data = new byte[n];
                    System.arraycopy(buf, 0, data, 0, n);
                    oos.writeObject(new Chunk(seq++, data, n));
                    oos.flush(); // flush after each chunk so receiver gets it promptly
                }
            }

        } finally {
            // Always clean up the temp compressed file, even if an exception occurred
            if (tempCompressed != null) {
                try { Files.deleteIfExists(tempCompressed); }
                catch (IOException ignored) {}
            }
        }

        Logger.info("TCP sent: " + request.getEffectiveFileName()
                + (compress ? " [gzip]" : "") + " -> " + peer);
    }

    @Override
    public void close() {
        if (oos != null) try { oos.close(); } catch (IOException ignored) {}
        if (socket != null && !socket.isClosed())
            try { socket.close(); } catch (IOException ignored) {}
    }
}
```

---

### `TcpReceiver.java`

Listens on a port and spawns a handler thread for each incoming connection.

```java
package com.filetransfer.tcp;

import com.filetransfer.core.*;

import java.io.*;
import java.net.*;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class TcpReceiver implements Closeable {

    private final int     port;
    private final Path    outputDir;
    private final Consumer<TransferEvent> onEvent; // null = no dashboard

    private ServerSocket  serverSocket;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public TcpReceiver(int port, Path outputDir) {
        this(port, outputDir, null);
    }

    public TcpReceiver(int port, Path outputDir, Consumer<TransferEvent> onEvent) {
        this.port      = port;
        this.outputDir = outputDir;
        this.onEvent   = onEvent;
    }

    /**
     * Block and accept incoming connections in a loop.
     * Each accepted connection is handled on a new daemon thread so multiple
     * senders can transfer simultaneously.
     */
    public void listen() throws IOException {
        serverSocket = new ServerSocket(port);
        running.set(true);
        Logger.info("TcpReceiver listening on port " + port);

        while (running.get()) {
            Socket client;
            try {
                client = serverSocket.accept(); // blocks here until someone connects
            } catch (IOException e) {
                if (running.get()) Logger.error("TCP accept error", e);
                break;
            }
            // Hand this connection off to a handler thread and immediately
            // go back to accept() so the next sender isn't kept waiting
            Thread t = new Thread(
                new TcpConnectionHandler(client, outputDir, onEvent));
            t.setDaemon(true); // daemon = won't prevent JVM from exiting
            t.setName("tcp-conn-" + client.getRemoteSocketAddress());
            t.start();
        }
    }

    @Override
    public void close() throws IOException {
        running.set(false);
        // Closing the ServerSocket throws SocketException inside accept(),
        // which breaks the loop above. Without this, the loop would block
        // forever waiting for the next connection.
        if (serverSocket != null && !serverSocket.isClosed())
            serverSocket.close();
    }
}
```

---

### `TcpConnectionHandler.java`

Runs on a single handler thread. Reads metadata, reads chunks, writes temp file,
optionally decompresses, verifies MD5, then atomically moves to the final destination.

```java
package com.filetransfer.tcp;

import com.filetransfer.core.*;

import java.io.*;
import java.net.Socket;
import java.nio.file.*;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

public class TcpConnectionHandler implements Runnable {

    // Refuse any chunk whose data exceeds 8 MB — guards against malformed packets
    private static final int MAX_CHUNK_BYTES = 8 * 1024 * 1024;

    private final Socket   socket;
    private final Path     outputDir;
    private final Consumer<TransferEvent> onEvent;

    public TcpConnectionHandler(Socket socket, Path outputDir) {
        this(socket, outputDir, null);
    }

    public TcpConnectionHandler(Socket socket, Path outputDir,
                                 Consumer<TransferEvent> onEvent) {
        this.socket    = socket;
        this.outputDir = outputDir;
        this.onEvent   = onEvent;
    }

    @Override
    public void run() {
        Path   tempFile = null;
        String fileName = "unknown";
        String peerIp   = socket.getInetAddress().getHostAddress();
        TransferMetadata meta = null;
        long startMs = System.currentTimeMillis();

        try (ObjectInputStream ois = new ObjectInputStream(
                 new BufferedInputStream(socket.getInputStream()))) {

            // 1. Read metadata
            String metaLine = (String) ois.readObject();
            meta     = TransferMetadata.deserialize(metaLine);
            fileName = meta.getFileName();

            // 2. Write chunks to a temp file
            // Using a temp file means we never expose a partially-received file.
            // The final move is atomic, so readers always see a complete file.
            tempFile = Files.createTempFile(outputDir, ".transfer-", ".tmp");

            try (OutputStream out =
                     Files.newOutputStream(tempFile, StandardOpenOption.WRITE)) {
                for (int i = 0; i < meta.getTotalChunks(); i++) {
                    Chunk chunk = (Chunk) ois.readObject();
                    if (chunk.getLength() > MAX_CHUNK_BYTES) {
                        throw new IOException("Chunk " + i + " too large: "
                                + chunk.getLength() + " bytes");
                    }
                    out.write(chunk.getData(), 0, chunk.getLength());
                }
            }

            // 3. Verify MD5 (skip if sender didn't include one)
            String expectedMd5 = meta.getFileMd5();
            if (!expectedMd5.isEmpty()) {
                String actualMd5 = HashUtil.md5Hex(tempFile);
                if (!actualMd5.equals(expectedMd5)) {
                    throw new IOException("MD5 mismatch: expected=" + expectedMd5
                            + " actual=" + actualMd5);
                }
                Logger.info("MD5 verified: " + fileName);
            }

            // 4. Decompress if the sender GZIP-compressed the data
            if (meta.isCompressed()) {
                Path decompressed = Files.createTempFile(outputDir, ".decomp-", ".tmp");
                try (GZIPInputStream gzis = new GZIPInputStream(
                                                Files.newInputStream(tempFile));
                     OutputStream out    = Files.newOutputStream(decompressed)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = gzis.read(buf)) != -1) out.write(buf, 0, n);
                }
                Files.deleteIfExists(tempFile);
                tempFile = decompressed;
            }

            // 5. Move to final destination
            Path dest = resolveDestination(outputDir, fileName);
            atomicMove(tempFile, dest);
            tempFile = null; // null means "successfully moved — don't delete on error"

            long durationMs = System.currentTimeMillis() - startMs;
            Logger.info("TCP received: " + dest.getFileName()
                    + " | " + formatSize(meta.getFileSizeBytes())
                    + " | " + durationMs + " ms | integrity OK");
            fire(TransferEvent.Kind.RECV_OK, fileName, peerIp,
                 meta.getProtocol(), meta.getFileSizeBytes(), "");

        } catch (IOException | ClassNotFoundException e) {
            Logger.error("TCP transfer failed for " + fileName, e);
            fire(TransferEvent.Kind.RECV_FAIL, fileName, peerIp,
                 meta != null ? meta.getProtocol() : Protocol.TCP,
                 0, e.getMessage());
            if (tempFile != null) {
                try { Files.deleteIfExists(tempFile); } catch (IOException ignored) {}
            }
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void fire(TransferEvent.Kind kind, String fileName, String peer,
                      Protocol proto, long size, String detail) {
        if (onEvent != null)
            onEvent.accept(new TransferEvent(kind, fileName, peer, proto, size, detail));
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    /**
     * Try atomic move first (single kernel op, no partial-file visible to readers).
     * Fall back to REPLACE_EXISTING if atomic is not supported across filesystems.
     */
    private static void atomicMove(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Work out where to write the received file.
     * - Rejects path-traversal attacks (e.g. "../../etc/passwd").
     * - Creates parent directories for nested paths (e.g. "project/src/Main.java").
     * - Appends a timestamp if the filename is already taken.
     */
    private static Path resolveDestination(Path dir, String fileName)
            throws IOException {
        // Normalise separators (Windows senders use \, others use /)
        String normalised = fileName.replace('\\', '/');
        Path dest = dir.resolve(normalised).normalize();

        // Security check: make sure the path stays inside outputDir
        if (!dest.startsWith(dir.normalize())) {
            throw new IOException("Path traversal rejected: " + fileName);
        }

        // Create any intermediate directories (needed for folder transfers)
        Files.createDirectories(dest.getParent());

        if (!Files.exists(dest)) return dest;

        // File already exists — append a timestamp before the extension
        String base = dest.getFileName().toString();
        int dot = base.lastIndexOf('.');
        String ts = "_" + System.currentTimeMillis();
        if (dot >= 0) {
            return dest.getParent().resolve(
                       base.substring(0, dot) + ts + base.substring(dot));
        }
        return dest.getParent().resolve(base + ts);
    }
}
```

---

## Step 5 — The `udp` module

---

### `PrecisionPacer.java`

Controls how fast UDP packets are sent. Without a rate cap a fast sender can
flood the receiver's socket buffer, causing the OS to silently drop packets.

```java
package com.filetransfer.udp;

import java.util.concurrent.locks.LockSupport;

public final class PrecisionPacer {

    private final long intervalNanos; // time between packets in nanoseconds
    private long nextSendNanos;       // absolute time we should send the next packet

    private PrecisionPacer(long intervalNanos) {
        this.intervalNanos = intervalNanos;
        this.nextSendNanos = System.nanoTime();
    }

    /**
     * Create a pacer that limits throughput to targetMbps megabits per second.
     * packetBytes = total bytes per packet including headers.
     * Pass targetMbps <= 0 for unlimited (no pacing).
     */
    public static PrecisionPacer forRate(double targetMbps, int packetBytes) {
        if (targetMbps <= 0) return new PrecisionPacer(0); // unlimited
        long bitsPerPacket  = (long) packetBytes * 8;
        long bitsPerSecond  = (long) (targetMbps * 1_000_000);
        // How long to wait between packets to achieve the target rate
        long nanos          = (bitsPerPacket * 1_000_000_000L) / bitsPerSecond;
        return new PrecisionPacer(Math.max(1L, nanos));
    }

    public static PrecisionPacer unlimited() {
        return new PrecisionPacer(0);
    }

    /**
     * Call this after sending each packet.
     * Blocks until it is time to send the next one.
     *
     * Strategy:
     *   - For long waits (> 200 µs): use LockSupport.parkNanos (CPU-efficient)
     *   - For the final short stretch: busy-spin for precision
     *
     * Why not just Thread.sleep()?
     *   Thread.sleep has ~1–2 ms jitter — too coarse for high-throughput pacing.
     *   parkNanos has ~50 µs jitter. Busy-spinning gives nanosecond accuracy
     *   at the cost of burning one CPU core for at most 200 µs per packet.
     */
    public void waitForSlot() {
        if (intervalNanos <= 0) return;

        nextSendNanos += intervalNanos; // advance the deadline
        long remaining = nextSendNanos - System.nanoTime();
        if (remaining <= 0) return;    // already past deadline, send immediately

        // Sleep for the bulk of the wait
        if (remaining > 200_000L) {
            LockSupport.parkNanos(remaining - 150_000L);
        }

        // Busy-spin for the last ≤200 µs
        //noinspection StatementWithEmptyBody
        while (System.nanoTime() < nextSendNanos) { /* tight spin */ }
    }
}
```

---

### `UdpSender.java`

Sends a file over UDP. Supports three reliability options that can be combined:
1. **Redundancy passes** — send each packet N times
2. **Overlap mode** — adjacent packets share byte ranges so one lost packet
   can be recovered from its neighbours
3. **Rate limiting** — PrecisionPacer prevents NIC flooding

```java
package com.filetransfer.udp;

import com.filetransfer.core.*;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;

public class UdpSender {

    private final PeerAddress peer;
    private final double      rateMbps;        // 0 = unlimited
    private final int         redundancyPasses;
    private final double      overlapRatio;    // 0.0 = standard

    public UdpSender(PeerAddress peer) {
        this(peer, 0.0, 1, 0.0);
    }

    public UdpSender(PeerAddress peer, double rateMbps,
                     int redundancyPasses, double overlapRatio) {
        this.peer             = peer;
        this.rateMbps         = rateMbps;
        this.redundancyPasses = Math.max(1, redundancyPasses);
        this.overlapRatio     = Math.min(0.9, Math.max(0.0, overlapRatio));
    }

    public void sendFile(TransferRequest request) throws IOException {
        File file      = request.getSourceFile();
        int  chunkSize = request.getChunkSizeBytes();
        long fileSize  = file.length();

        // --- compute stride ---
        // Standard mode: stride == chunkSize  (each chunk starts where last ended)
        // Overlap mode:  stride <  chunkSize  (chunks overlap, each byte in >1 packet)
        //
        // Example with chunkSize=1000, overlapRatio=0.5:
        //   stride = 500
        //   Chunk 0: bytes 0–999
        //   Chunk 1: bytes 500–1499   <- overlaps chunk 0 by 500 bytes
        //   Chunk 2: bytes 1000–1999  <- overlaps chunk 1 by 500 bytes
        // If chunk 1 is lost, bytes 500–999 are already in chunk 0.
        int stride = overlapRatio > 0.0
                ? Math.max(1, (int) (chunkSize * (1.0 - overlapRatio)))
                : chunkSize;

        int totalChunks = fileSize == 0 ? 0
                : (int) Math.ceil((double) fileSize / stride);

        String md5 = HashUtil.md5Hex(file);

        TransferMetadata meta = new TransferMetadata(
                request.getEffectiveFileName(), fileSize, totalChunks,
                chunkSize, request.getProtocol(), md5, false, stride);

        InetAddress addr = InetAddress.getByName(peer.getHost());
        int         port = peer.getUdpPort();

        // PrecisionPacer: header(16 bytes) + data = total packet size
        int          packetSize = 16 + chunkSize;
        PrecisionPacer pacer    = PrecisionPacer.forRate(rateMbps, packetSize);

        try (DatagramSocket socket = new DatagramSocket()) {

            // --- send metadata packet ---
            // Sentinel sequence number -1 tells the receiver this is metadata.
            // Send it once per pass so it arrives before data chunks.
            byte[]     metaBytes  = meta.serialize().getBytes("UTF-8");
            ByteBuffer metaBuf    = ByteBuffer.allocate(4 + metaBytes.length);
            metaBuf.putInt(-1);          // -1 = metadata marker
            metaBuf.put(metaBytes);
            byte[] metaPacket = metaBuf.array();

            for (int p = 0; p < redundancyPasses; p++) {
                socket.send(new DatagramPacket(metaPacket, metaPacket.length, addr, port));
            }

            // --- send data packets ---
            // Data packet layout: seqNum(4) + checksum(8) + length(4) + data(N)
            for (int pass = 0; pass < redundancyPasses; pass++) {
                // Use RandomAccessFile so we can seek to any offset.
                // This is necessary for overlap mode where chunks don't read sequentially.
                try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                    for (int seq = 0; seq < totalChunks; seq++) {
                        long   offset = (long) seq * stride;
                        int    length = (int) Math.min(chunkSize, fileSize - offset);
                        byte[] data   = new byte[length];
                        raf.seek(offset);
                        raf.readFully(data);

                        Chunk chunk = new Chunk(seq, data, length);

                        ByteBuffer bb = ByteBuffer.allocate(4 + 8 + 4 + length);
                        bb.putInt(chunk.getSequenceNumber()); // 4 bytes: sequence number
                        bb.putLong(chunk.getChecksum());      // 8 bytes: CRC-32
                        bb.putInt(chunk.getLength());         // 4 bytes: data length
                        bb.put(chunk.getData(), 0, length);  // N bytes: actual data

                        socket.send(new DatagramPacket(
                                bb.array(), bb.array().length, addr, port));
                        pacer.waitForSlot(); // respect rate limit
                    }
                }
            }
        }

        Logger.info("UDP sent: " + request.getEffectiveFileName() + " -> " + peer
                + (redundancyPasses > 1 ? " (" + redundancyPasses + " passes)" : "")
                + (overlapRatio > 0.0   ? " [overlap=" + overlapRatio + "]"    : "")
                + (rateMbps > 0         ? " [rate=" + rateMbps + " Mbps]"      : ""));
    }
}
```

---

### `UdpReceiver.java`

Listens on a UDP port and reassembles files from incoming datagrams.
Multiple senders can be transferring simultaneously — their state is kept in a
`ConcurrentHashMap` keyed on `"senderIP:senderPort"`.

```java
package com.filetransfer.udp;

import com.filetransfer.core.*;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.CRC32;

public class UdpReceiver implements Closeable {

    // Max UDP payload: 64 KB data + 16 bytes header
    private static final int MAX_DATAGRAM = 65536 + 16 + 4;

    // Incomplete transfers idle longer than this are discarded.
    private static final long TRANSFER_TIMEOUT_MS = 60_000;

    private final int    port;
    private final Path   outputDir;
    private final Consumer<TransferEvent> onEvent;

    private DatagramSocket socket;
    private volatile boolean running = false;
    private ScheduledExecutorService timeoutScheduler;

    // One TransferState per active sender (identified by IP:port)
    private final Map<String, TransferState> activeTransfers = new ConcurrentHashMap<>();

    public UdpReceiver(int port, Path outputDir) {
        this(port, outputDir, null);
    }

    public UdpReceiver(int port, Path outputDir, Consumer<TransferEvent> onEvent) {
        this.port      = port;
        this.outputDir = outputDir;
        this.onEvent   = onEvent;
    }

    public void listen() throws IOException {
        socket  = new DatagramSocket(port);
        running = true;
        // Start a background thread that evicts stalled transfers every 10 seconds.
        timeoutScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "udp-timeout-reaper");
            t.setDaemon(true);
            return t;
        });
        timeoutScheduler.scheduleAtFixedRate(this::reapStalledTransfers, 10, 10, TimeUnit.SECONDS);
        Logger.info("UdpReceiver listening on port " + port);

        byte[] buf = new byte[MAX_DATAGRAM];
        while (running) {
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(pkt); // blocks until a datagram arrives
            } catch (IOException e) {
                if (running) Logger.error("UDP receive error", e);
                continue;
            }

            // Identify which sender this came from
            String senderKey = pkt.getAddress().getHostAddress() + ":" + pkt.getPort();
            int    len       = pkt.getLength();
            if (len < 4) { Logger.warn("Packet too short from " + senderKey); continue; }

            ByteBuffer bb     = ByteBuffer.wrap(buf, 0, len);
            int        seqNum = bb.getInt(); // first 4 bytes = sequence number

            if (seqNum == -1) {
                // -1 is the metadata sentinel
                byte[] metaBytes = new byte[len - 4];
                bb.get(metaBytes);
                handleMetadata(senderKey, new String(metaBytes, "UTF-8"));
            } else {
                // Data chunk: verify format then hand off
                if (len < 4 + 8 + 4) {
                    Logger.warn("Malformed chunk seq=" + seqNum + " from " + senderKey);
                    continue;
                }
                long   checksum = bb.getLong();
                int    chunkLen = bb.getInt();
                if (bb.remaining() < chunkLen) {
                    Logger.warn("Truncated chunk seq=" + seqNum + " from " + senderKey);
                    continue;
                }
                byte[] chunkData = new byte[chunkLen];
                bb.get(chunkData);
                handleChunk(senderKey, seqNum, checksum, chunkData, chunkLen);
            }
        }
    }

    // -----------------------------------------------------------------------

    private void handleMetadata(String senderKey, String metaLine) {
        try {
            TransferMetadata meta = TransferMetadata.deserialize(metaLine);
            // Pre-allocate the output file to its final size.
            // This is necessary because handleChunk writes at arbitrary offsets.
            Path           tmp = Files.createTempFile(outputDir, ".udp-transfer-", ".tmp");
            RandomAccessFile raf = new RandomAccessFile(tmp.toFile(), "rw");
            if (meta.getFileSizeBytes() > 0) {
                raf.setLength(meta.getFileSizeBytes());
            }
            activeTransfers.put(senderKey, new TransferState(meta, tmp, raf));
            Logger.info("UDP receiving: " + meta.getFileName()
                    + " (" + meta.getTotalChunks() + " chunks) from " + senderKey);

            // Special case: empty file has 0 chunks so handleChunk never fires.
            // Complete it immediately.
            if (meta.getTotalChunks() == 0) {
                finalizeTransfer(senderKey, activeTransfers.get(senderKey));
            }
        } catch (IOException e) {
            Logger.error("Failed to init UDP transfer from " + senderKey, e);
        }
    }

    private void handleChunk(String senderKey, int seqNum, long checksum,
                              byte[] chunkData, int chunkLen) {
        TransferState state = activeTransfers.get(senderKey);
        if (state == null) {
            // Chunk arrived before metadata — could happen if metadata was lost
            Logger.warn("Chunk for unknown transfer seq=" + seqNum
                    + " from " + senderKey + " — dropping");
            return;
        }

        // Verify CRC-32 — discard corrupt chunks silently
        CRC32 crc = new CRC32();
        crc.update(chunkData, 0, chunkLen);
        if (crc.getValue() != checksum) {
            Logger.warn("CRC mismatch seq=" + seqNum + " from " + senderKey
                    + " — discarding");
            return;
        }

        // Write at the correct byte offset (handles out-of-order arrival)
        // In overlap mode stride < chunkSize, so offset = seqNum * stride
        long offset = (long) seqNum * state.meta.getStride();

        synchronized (state) {
            if (state.complete) return; // already finished (e.g. redundancy pass)
            try {
                state.raf.seek(offset);
                state.raf.write(chunkData, 0, chunkLen);
                state.received.set(seqNum); // mark this chunk as received
                state.lastActivityMs = System.currentTimeMillis(); // reset idle clock
            } catch (IOException e) {
                Logger.error("UDP write error seq=" + seqNum, e);
                return;
            }
            if (isComplete(state)) {
                finalizeTransfer(senderKey, state);
            }
        }
    }

    /**
     * Check whether the whole file has been received.
     *
     * Standard mode (stride == chunkSize):
     *   All N sequence numbers must be present in the BitSet.
     *
     * Overlap mode (stride < chunkSize):
     *   We need every byte of the file covered by at least one received chunk.
     *   Sweep the chunks in seqNum order, tracking the rightmost covered byte.
     *   A gap means the file is not yet complete.
     */
    private boolean isComplete(TransferState state) {
        int total     = state.meta.getTotalChunks();
        int stride    = state.meta.getStride();
        int chunkSize = state.meta.getChunkSizeBytes();

        if (stride == chunkSize) {
            // Standard mode: need all chunks
            if (state.received.cardinality() < total) return false;
            for (int i = 0; i < total; i++) {
                if (!state.received.get(i)) return false;
            }
            return true;
        }

        // Overlap mode: coverage sweep
        long fileSize = state.meta.getFileSizeBytes();
        long covered  = 0;
        for (int i = 0; i < total; i++) {
            if (!state.received.get(i)) continue;
            long start = (long) i * stride;
            if (start > covered) break; // gap found — not complete
            long end = Math.min(start + chunkSize, fileSize);
            if (end > covered) covered = end;
        }
        return covered >= fileSize;
    }

    private void finalizeTransfer(String senderKey, TransferState state) {
        state.complete = true;
        activeTransfers.remove(senderKey);
        try {
            state.raf.close();

            // Verify MD5 if sender included one
            String expectedMd5 = state.meta.getFileMd5();
            if (!expectedMd5.isEmpty()) {
                String actualMd5 = HashUtil.md5Hex(state.tmpFile);
                if (!actualMd5.equals(expectedMd5)) {
                    Logger.warn("MD5 mismatch for " + state.meta.getFileName()
                            + " — discarding");
                    Files.deleteIfExists(state.tmpFile);
                    if (onEvent != null) onEvent.accept(new TransferEvent(
                            TransferEvent.Kind.RECV_FAIL, state.meta.getFileName(),
                            senderKey, state.meta.getProtocol(), 0, "MD5 mismatch"));
                    return;
                }
                Logger.info("MD5 verified: " + state.meta.getFileName());
            }

            Path dest = resolveDestination(outputDir, state.meta.getFileName());
            atomicMove(state.tmpFile, dest);
            long durationMs = System.currentTimeMillis() - state.startTimeMs;
            Logger.info("UDP received: " + dest.getFileName()
                    + " | " + formatSize(state.meta.getFileSizeBytes())
                    + " | " + durationMs + " ms | integrity OK");
            if (onEvent != null) onEvent.accept(new TransferEvent(
                    TransferEvent.Kind.RECV_OK, state.meta.getFileName(),
                    senderKey, state.meta.getProtocol(),
                    state.meta.getFileSizeBytes(), ""));
        } catch (IOException e) {
            Logger.error("Failed to finalize UDP transfer", e);
            if (onEvent != null) onEvent.accept(new TransferEvent(
                    TransferEvent.Kind.RECV_FAIL, state.meta.getFileName(),
                    senderKey, state.meta.getProtocol(), 0, e.getMessage()));
        }
    }

    private static void atomicMove(Path src, Path dst) throws IOException {
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path resolveDestination(Path dir, String fileName) throws IOException {
        String normalised = fileName.replace('\\', '/');
        Path dest = dir.resolve(normalised).normalize();
        if (!dest.startsWith(dir.normalize()))
            throw new IOException("Path traversal rejected: " + fileName);
        Files.createDirectories(dest.getParent());
        if (!Files.exists(dest)) return dest;
        String base = dest.getFileName().toString();
        int dot = base.lastIndexOf('.');
        String ts = "_" + System.currentTimeMillis();
        return dot >= 0
            ? dest.getParent().resolve(base.substring(0, dot) + ts + base.substring(dot))
            : dest.getParent().resolve(base + ts);
    }

    /**
     * Called every 10 seconds by timeoutScheduler.
     * Any transfer that has received no chunks for 60 seconds is considered stalled:
     * the temp file is deleted and a RECV_FAIL event is fired.
     */
    private void reapStalledTransfers() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, TransferState> entry : activeTransfers.entrySet()) {
            TransferState state = entry.getValue();
            if (now - state.lastActivityMs > TRANSFER_TIMEOUT_MS) {
                Logger.warn("UDP transfer timed out: " + state.meta.getFileName()
                        + " from " + entry.getKey()
                        + " (" + state.received.cardinality()
                        + "/" + state.meta.getTotalChunks() + " chunks received)");
                activeTransfers.remove(entry.getKey(), state);
                synchronized (state) {
                    state.complete = true;
                    try { state.raf.close(); } catch (IOException ignored) {}
                    try { Files.deleteIfExists(state.tmpFile); } catch (IOException ignored) {}
                }
                if (onEvent != null) onEvent.accept(new TransferEvent(
                        TransferEvent.Kind.RECV_FAIL, state.meta.getFileName(),
                        entry.getKey(), state.meta.getProtocol(),
                        0, "Transfer timed out after 60s"));
            }
        }
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    @Override
    public void close() throws IOException {
        running = false;
        if (timeoutScheduler != null) timeoutScheduler.shutdownNow();
        if (socket != null && !socket.isClosed()) socket.close();
    }

    // -----------------------------------------------------------------------
    // Inner class: holds all state for one in-progress UDP transfer
    // -----------------------------------------------------------------------

    private static final class TransferState {
        final TransferMetadata meta;
        final Path             tmpFile;
        final RandomAccessFile raf;
        final BitSet           received;   // one bit per expected chunk
        final long             startTimeMs;
        volatile long          lastActivityMs;
        volatile boolean       complete = false;

        TransferState(TransferMetadata meta, Path tmpFile, RandomAccessFile raf) {
            this.meta          = meta;
            this.tmpFile       = tmpFile;
            this.raf           = raf;
            this.received      = new BitSet(Math.max(meta.getTotalChunks(), 1));
            this.startTimeMs   = System.currentTimeMillis();
            this.lastActivityMs = this.startTimeMs;
        }
    }
}
```

---

## Step 6 — The `cli` module

---

### `Config.java`

Reads `config.properties` from the current directory.

```java
package com.filetransfer.cli;

import com.filetransfer.core.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public class Config {

    private final Properties props;

    /** Load from config.properties in the current directory. */
    public Config() throws IOException {
        props = new Properties();
        try (InputStream is = new FileInputStream("config.properties")) {
            props.load(is);
        }
    }

    /** Constructor used in tests — inject a Properties object directly. */
    Config(Properties props) {
        this.props = props;
    }

    public int    getTcpPort()    { return Integer.parseInt(props.getProperty("node.tcp.port", "9000")); }
    public int    getUdpPort()    { return Integer.parseInt(props.getProperty("node.udp.port", "9001")); }
    public int    getDashboardPort() { return Integer.parseInt(props.getProperty("dashboard.port", "8080")); }
    public int    getChunkSizeBytes() { return Integer.parseInt(props.getProperty("chunk.size.bytes", "65536")); }
    public int    getUdpRedundancyPasses() { return Integer.parseInt(props.getProperty("udp.redundancy.passes", "1")); }
    public double getUdpRateMbps()    { return Double.parseDouble(props.getProperty("udp.rate.mbps", "0")); }
    public double getUdpOverlapRatio(){ return Double.parseDouble(props.getProperty("udp.overlap.ratio", "0.0")); }
    public boolean isTcpCompressionEnabled() {
        return "true".equalsIgnoreCase(props.getProperty("tcp.compression", "false"));
    }

    public Protocol getDefaultProtocol() {
        return Protocol.valueOf(props.getProperty("default.protocol", "TCP").toUpperCase());
    }

    /** Called by Main when --tcp or --udp is passed on the command line. */
    public void overrideDefaultProtocol(Protocol p) {
        props.setProperty("default.protocol", p.name());
    }

    public Path getInboxDir()     { return Paths.get(props.getProperty("inbox.dir",     "./inbox")); }
    public Path getCompletedDir() { return Paths.get(props.getProperty("completed.dir", "./completed")); }
    public Path getOutboxDir()    { return Paths.get(props.getProperty("outbox.dir",    "./outbox")); }

    /**
     * Parse the peers= line, e.g. "192.168.1.10:9000:9001,192.168.1.11:9000:9001"
     */
    public List<PeerAddress> getPeers() {
        String raw = props.getProperty("peers", "").trim();
        List<PeerAddress> list = new ArrayList<>();
        if (raw.isEmpty()) return list;
        for (String entry : raw.split(",")) {
            entry = entry.trim();
            if (entry.isEmpty()) continue;
            String[] parts = entry.split(":");
            if (parts.length != 3)
                throw new IllegalStateException(
                    "Bad peer entry (need host:tcpPort:udpPort): " + entry);
            list.add(new PeerAddress(parts[0].trim(),
                    Integer.parseInt(parts[1].trim()),
                    Integer.parseInt(parts[2].trim())));
        }
        return list;
    }
}
```

---

### `FolderWatcher.java`

Watches `inbox/` for new files and directories using the OS-native file-event API.

```java
package com.filetransfer.cli;

import com.filetransfer.core.Logger;

import java.io.IOException;
import java.nio.file.*;
import java.util.function.Consumer;

public class FolderWatcher {

    private final Path             watchDir;
    private final Consumer<Path>   onNewFile; // called when a stable file/dir appears

    public FolderWatcher(Path watchDir, Consumer<Path> onNewFile) {
        this.watchDir  = watchDir;
        this.onNewFile = onNewFile;
    }

    /** Start watching in a daemon background thread. */
    public void start() {
        Thread t = new Thread(this::run, "folder-watcher");
        t.setDaemon(true);
        t.start();
    }

    private void run() {
        try (WatchService ws = FileSystems.getDefault().newWatchService()) {
            watchDir.register(ws, StandardWatchEventKinds.ENTRY_CREATE);
            Logger.info("FolderWatcher watching: " + watchDir.toAbsolutePath());

            while (!Thread.currentThread().isInterrupted()) {
                WatchKey key;
                try {
                    key = ws.take(); // blocks until an event arrives
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }

                for (WatchEvent<?> event : key.pollEvents()) {
                    if (event.kind() == StandardWatchEventKinds.OVERFLOW) continue;

                    @SuppressWarnings("unchecked")
                    Path   name    = ((WatchEvent<Path>) event).context();
                    String nameStr = name.toString();

                    // Skip hidden files and our own temp files
                    if (nameStr.startsWith(".") || nameStr.endsWith(".tmp")) continue;

                    Path full = watchDir.resolve(name);

                    if (Files.isDirectory(full)) {
                        // Pass directories straight to the orchestrator; it walks them
                        onNewFile.accept(full);
                    } else if (Files.isRegularFile(full) && awaitStable(full)) {
                        // Wait for the file write to finish before sending
                        onNewFile.accept(full);
                    }
                }

                if (!key.reset()) {
                    Logger.warn("FolderWatcher: watch key invalidated (directory deleted?)");
                    break;
                }
            }
        } catch (IOException e) {
            Logger.error("FolderWatcher error", e);
        }
    }

    /**
     * Poll the file size every 300 ms until it is stable (same size twice in a row).
     * Returns false only if the thread is interrupted.
     *
     * This catches the case where the OS fires ENTRY_CREATE as soon as the file
     * is created, before the writing process has finished.
     */
    private static boolean awaitStable(Path path) {
        long prev = -1;
        for (int i = 0; i < 6; i++) {
            long size = path.toFile().length();
            if (size == prev && size >= 0) return true; // stable
            prev = size;
            try { Thread.sleep(300); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true; // give up polling and proceed anyway
    }
}
```

---

### `DashboardState.java`

The central event store. Components fire events into it; SSE clients drain their
own queues to receive them.

```java
package com.filetransfer.cli;

import com.filetransfer.core.TransferEvent;

import java.util.*;
import java.util.concurrent.*;

public class DashboardState {

    private static final int MAX_EVENTS = 200;

    // Rolling history: newest first
    private final Deque<TransferEvent> history = new ArrayDeque<>();

    // Each connected SSE client gets its own queue.
    // CopyOnWriteArrayList is safe to iterate while other threads add/remove entries.
    private final CopyOnWriteArrayList<BlockingQueue<TransferEvent>> subscribers =
            new CopyOnWriteArrayList<>();

    /** Called by TcpConnectionHandler, UdpReceiver, TransferOrchestrator. */
    public void addEvent(TransferEvent event) {
        synchronized (history) {
            history.addFirst(event);
            if (history.size() > MAX_EVENTS) history.removeLast();
        }
        // Non-blocking offer: a slow browser client drops events rather than
        // blocking the thread that is calling addEvent
        for (BlockingQueue<TransferEvent> q : subscribers) {
            q.offer(event);
        }
    }

    /** Snapshot of recent events, newest first. */
    public List<TransferEvent> getRecentEvents() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    /** Register a new SSE client. Returns the queue it should drain. */
    public BlockingQueue<TransferEvent> subscribe() {
        BlockingQueue<TransferEvent> q = new LinkedBlockingQueue<>();
        subscribers.add(q);
        return q;
    }

    public void unsubscribe(BlockingQueue<TransferEvent> q) {
        subscribers.remove(q);
    }
}
```

---

### `dashboard.html` (resource file)

Place this at `cli/src/main/resources/dashboard.html`. It is loaded by
`WebDashboard` and served to the browser at `http://localhost:8080`.

The file is the full HTML page from the project — see the source file in the repo.
The key JavaScript is:

```javascript
// Connect to the SSE endpoint
var src = new EventSource('/events');

src.onmessage = function(e) {
    var ev = JSON.parse(e.data);

    if (ev.type === 'nodeInfo') {
        // First message — update the status bar
        document.getElementById('statusBar').innerHTML = ...;
        return;
    }
    addRow(ev); // add a row to the transfer log table
};
```

`EventSource` is a browser built-in. It opens a persistent HTTP connection to
`/events` and fires `onmessage` each time the server sends a `data: ...` line.
The browser automatically reconnects if the connection drops.

---

### `WebDashboard.java`

Serves the HTML and streams events via SSE.

```java
package com.filetransfer.cli;

import com.filetransfer.core.*;
import com.sun.net.httpserver.*;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

public class WebDashboard {

    private static final int HEARTBEAT_SECONDS = 20;

    private final DashboardState state;
    private final Config         config;
    private final int            port;
    private HttpServer           server;
    private byte[]               cachedHtml;

    public WebDashboard(DashboardState state, Config config) {
        this.state  = state;
        this.config = config;
        this.port   = config.getDashboardPort();
    }

    public void start() throws IOException {
        cachedHtml = loadResource("dashboard.html");

        server = HttpServer.create(new InetSocketAddress(port), 0);
        // newCachedThreadPool: each SSE client holds one thread for its lifetime.
        // Fine for a handful of monitoring browser sessions.
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/events", this::handleEvents);
        server.createContext("/",       this::handleRoot);
        server.start();
        Logger.info("Dashboard: http://localhost:" + port);
    }

    public void stop() {
        if (server != null) server.stop(1);
    }

    private void handleRoot(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1); ex.close(); return;
        }
        if ("/favicon.ico".equals(ex.getRequestURI().getPath())) {
            ex.sendResponseHeaders(404, -1); ex.close(); return;
        }
        ex.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        ex.sendResponseHeaders(200, cachedHtml.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(cachedHtml); }
    }

    private void handleEvents(HttpExchange ex) throws IOException {
        if (!"GET".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(405, -1); ex.close(); return;
        }
        // SSE headers
        ex.getResponseHeaders().set("Content-Type",  "text/event-stream");
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.getResponseHeaders().set("Connection",    "keep-alive");
        ex.sendResponseHeaders(200, 0); // 0 = streaming / no content-length

        OutputStream out = ex.getResponseBody();
        try {
            // 1. Send node info (populates the status bar immediately)
            writeEvent(out, nodeInfoJson());

            // 2. Replay history oldest-first so rows appear in chronological order
            List<TransferEvent> existing = state.getRecentEvents();
            for (int i = existing.size() - 1; i >= 0; i--) {
                writeEvent(out, existing.get(i).toJson());
            }

            // 3. Stream new events as they arrive
            BlockingQueue<TransferEvent> queue = state.subscribe();
            try {
                while (!Thread.currentThread().isInterrupted()) {
                    TransferEvent ev = queue.poll(HEARTBEAT_SECONDS, TimeUnit.SECONDS);
                    if (ev == null) {
                        // No event — send a heartbeat comment to keep the connection alive
                        out.write(": ping\n\n".getBytes("UTF-8"));
                    } else {
                        writeEvent(out, ev.toJson());
                    }
                    out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                state.unsubscribe(queue);
            }
        } catch (IOException ignored) {
            // Client disconnected — normal
        } finally {
            ex.close();
        }
    }

    private static void writeEvent(OutputStream out, String json) throws IOException {
        // SSE format: "data: <json>\n\n"
        // The double newline signals end of event to the browser
        out.write(("data: " + json + "\n\n").getBytes("UTF-8"));
        out.flush();
    }

    private String nodeInfoJson() {
        String inboxEscaped = config.getInboxDir().toAbsolutePath()
                .toString().replace("\\", "\\\\");
        return "{\"type\":\"nodeInfo\","
             + "\"tcpPort\":"       + config.getTcpPort()  + ","
             + "\"udpPort\":"       + config.getUdpPort()  + ","
             + "\"inboxDir\":\""    + inboxEscaped         + "\","
             + "\"dashboardPort\":" + port + "}";
    }

    private static byte[] loadResource(String name) throws IOException {
        try (InputStream is = WebDashboard.class.getClassLoader()
                                                .getResourceAsStream(name)) {
            if (is == null) throw new IOException("Resource not found: " + name);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
            return baos.toByteArray();
        }
    }
}
```

---

### `TransferOrchestrator.java`

Responds to files detected by `FolderWatcher`. Handles echo prevention,
directory walking, and spawning one transfer task per peer.

```java
package com.filetransfer.cli;

import com.filetransfer.core.*;
import com.filetransfer.tcp.TcpSender;
import com.filetransfer.udp.UdpSender;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

public class TransferOrchestrator {

    // Don't re-send a file with the same name within 30 seconds of having sent it.
    // Prevents echo loops if completed/ and inbox/ are misconfigured to overlap.
    private static final long ECHO_COOLDOWN_MS = 30_000;

    private final Config                  config;
    private final Consumer<TransferEvent> onEvent;
    private final ExecutorService         executor;

    // filename → timestamp of last successful send
    private final ConcurrentHashMap<String, Long> recentlySent = new ConcurrentHashMap<>();

    public TransferOrchestrator(Config config) { this(config, null); }

    public TransferOrchestrator(Config config, Consumer<TransferEvent> onEvent) {
        this.config   = config;
        this.onEvent  = onEvent;
        this.executor = Executors.newFixedThreadPool(Math.max(1, config.getPeers().size()));
    }

    /** Called by FolderWatcher for every new file or directory in inbox/. */
    public void onFileDetected(Path path) {
        List<PeerAddress> peers = config.getPeers();
        if (peers.isEmpty()) {
            Logger.warn("No peers configured — skipping " + path.getFileName());
            return;
        }
        if (Files.isDirectory(path)) {
            onDirectoryDetected(path, peers);
        } else {
            onSingleFileDetected(path, peers);
        }
    }

    // --- single file ---

    private void onSingleFileDetected(Path file, List<PeerAddress> peers) {
        String fileName = file.getFileName().toString();

        if (isRecentlySent(fileName)) {
            Logger.info("Echo suppressed (sent recently): " + fileName);
            return;
        }
        Logger.info("File detected: " + fileName);

        for (PeerAddress peer : peers) {
            final TransferRequest req = new TransferRequest(
                    file.toFile(), Collections.singletonList(peer),
                    config.getDefaultProtocol(), config.getChunkSizeBytes(),
                    config.isTcpCompressionEnabled(), null);

            executor.submit(() -> {
                fire(TransferEvent.Kind.SEND_START, fileName, peer.getHost(),
                     file.toFile().length(), "");
                try {
                    sendFile(req, peer);
                    moveToCompleted(file);
                    recentlySent.put(fileName, System.currentTimeMillis());
                    fire(TransferEvent.Kind.SEND_OK, fileName, peer.getHost(),
                         file.toFile().length(), "");
                } catch (Exception e) {
                    Logger.error("Transfer failed: " + fileName + " -> " + peer, e);
                    fire(TransferEvent.Kind.SEND_FAIL, fileName, peer.getHost(), 0, e.getMessage());
                }
            });
        }
    }

    // --- directory ---

    private void onDirectoryDetected(Path dir, List<PeerAddress> peers) {
        // Collect all regular files under the directory
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.filter(Files::isRegularFile).forEach(files::add);
        } catch (IOException e) {
            Logger.error("Cannot walk directory: " + dir, e);
            return;
        }
        if (files.isEmpty()) return;
        Logger.info("Directory detected: " + dir.getFileName()
                + " (" + files.size() + " files)");

        int taskCount = files.size() * peers.size();
        CountDownLatch latch    = new CountDownLatch(taskCount);
        AtomicBoolean  anyFail  = new AtomicBoolean(false);

        for (Path file : files) {
            // Compute relative path from inbox/, e.g. "project/src/Main.java"
            String relName = config.getInboxDir().relativize(file)
                    .toString().replace('\\', '/');

            if (isRecentlySent(relName)) {
                for (int i = 0; i < peers.size(); i++) latch.countDown();
                continue;
            }

            for (PeerAddress peer : peers) {
                final TransferRequest req = new TransferRequest(
                        file.toFile(), Collections.singletonList(peer),
                        config.getDefaultProtocol(), config.getChunkSizeBytes(),
                        config.isTcpCompressionEnabled(), relName);

                executor.submit(() -> {
                    try {
                        fire(TransferEvent.Kind.SEND_START, relName, peer.getHost(),
                             file.toFile().length(), "");
                        sendFile(req, peer);
                        recentlySent.put(relName, System.currentTimeMillis());
                        fire(TransferEvent.Kind.SEND_OK, relName, peer.getHost(),
                             file.toFile().length(), "");
                    } catch (Exception e) {
                        anyFail.set(true);
                        Logger.error("Transfer failed: " + relName + " -> " + peer, e);
                        fire(TransferEvent.Kind.SEND_FAIL, relName, peer.getHost(),
                             0, e.getMessage());
                    } finally {
                        latch.countDown(); // always count down, even on failure
                    }
                });
            }
        }

        // Once all per-file tasks finish, move the whole directory to completed/
        new Thread(() -> {
            try { latch.await(10, TimeUnit.MINUTES); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!anyFail.get()) moveToCompleted(dir);
        }, "dir-cleanup").start();
    }

    // --- shared helpers ---

    private void sendFile(TransferRequest req, PeerAddress peer) throws IOException {
        Protocol proto = req.getProtocol();
        long startMs = System.currentTimeMillis();
        if (proto == Protocol.TCP) {
            try (TcpSender sender = new TcpSender(peer)) {
                sender.connect();
                sender.sendFile(req);
            }
        } else {
            new UdpSender(peer,
                    config.getUdpRateMbps(),
                    config.getUdpRedundancyPasses(),
                    config.getUdpOverlapRatio()).sendFile(req);
        }
        long durationMs = System.currentTimeMillis() - startMs;
        Logger.info("Sent: " + req.getEffectiveFileName()
                + " | " + formatSize(req.getSourceFile().length())
                + " | " + durationMs + " ms -> " + peer.getHost()
                + " [" + proto + "]");
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format("%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f MB", bytes / (1024.0 * 1024));
        return String.format("%.2f GB", bytes / (1024.0 * 1024 * 1024));
    }

    private void moveToCompleted(Path path) {
        Path dest = config.getCompletedDir().resolve(
                config.getInboxDir().relativize(path));
        try {
            try {
                Files.move(path, dest, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(path, dest, StandardCopyOption.REPLACE_EXISTING);
            }
            Logger.info("Moved to completed: " + dest.getFileName());
        } catch (NoSuchFileException e) {
            // Another peer task already moved it — fine
        } catch (IOException e) {
            Logger.error("Could not move to completed: " + path.getFileName(), e);
        }
    }

    private boolean isRecentlySent(String name) {
        Long ts = recentlySent.get(name);
        if (ts == null) return false;
        if (System.currentTimeMillis() - ts > ECHO_COOLDOWN_MS) {
            recentlySent.remove(name, ts); // lazy cleanup
            return false;
        }
        return true;
    }

    private void fire(TransferEvent.Kind kind, String fileName, String peer,
                      long size, String detail) {
        if (onEvent != null) onEvent.accept(
            new TransferEvent(kind, fileName, peer,
                              config.getDefaultProtocol(), size, detail));
    }

    public void shutdown() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(30, TimeUnit.SECONDS))
                executor.shutdownNow();
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
```

---

### `Main.java`

The entry point. Creates every component, wires them together, and blocks.

```java
package com.filetransfer.cli;

import com.filetransfer.core.*;
import com.filetransfer.tcp.TcpReceiver;
import com.filetransfer.udp.UdpReceiver;

import java.io.IOException;
import java.nio.file.Files;
import java.util.function.Consumer;

public class Main {

    public static void main(String[] args) {
        // 1. Parse optional --tcp or --udp flag.
        //    --tcp  → start only the TCP receiver; all sends use TCP.
        //    --udp  → start only the UDP receiver; all sends use UDP.
        //    (none) → start both; default.protocol in config controls sends.
        Protocol modeProtocol = null;
        for (String arg : args) {
            if ("--tcp".equals(arg)) { modeProtocol = Protocol.TCP; break; }
            if ("--udp".equals(arg)) { modeProtocol = Protocol.UDP; break; }
        }

        // 2. Load config
        Config config;
        try {
            config = new Config();
        } catch (IOException e) {
            Logger.error("Cannot load config.properties", e);
            System.exit(1);
            return;
        }

        // Override the protocol so TransferOrchestrator always picks the right one.
        if (modeProtocol != null) {
            config.overrideDefaultProtocol(modeProtocol);
        }

        // 3. Create working directories if they don't exist
        try {
            Files.createDirectories(config.getInboxDir());
            Files.createDirectories(config.getCompletedDir());
            Files.createDirectories(config.getOutboxDir());
        } catch (IOException e) {
            Logger.error("Cannot create working directories", e);
            System.exit(1);
            return;
        }

        // 4. Create the dashboard state — all components share this one instance
        DashboardState            dashboardState = new DashboardState();
        Consumer<TransferEvent>   onEvent        = dashboardState::addEvent;

        // 5. Start TCP receiver (skipped in --udp mode)
        TcpReceiver tcpReceiver = null;
        if (modeProtocol == null || modeProtocol == Protocol.TCP) {
            tcpReceiver = new TcpReceiver(config.getTcpPort(), config.getCompletedDir(), onEvent);
            final TcpReceiver r = tcpReceiver;
            Thread t = new Thread(() -> {
                try { r.listen(); }
                catch (IOException e) { Logger.error("TcpReceiver fatal", e); }
            }, "tcp-receiver");
            t.setDaemon(true);
            t.start();
        }

        // 6. Start UDP receiver (skipped in --tcp mode)
        UdpReceiver udpReceiver = null;
        if (modeProtocol == null || modeProtocol == Protocol.UDP) {
            udpReceiver = new UdpReceiver(config.getUdpPort(), config.getCompletedDir(), onEvent);
            final UdpReceiver r = udpReceiver;
            Thread t = new Thread(() -> {
                try { r.listen(); }
                catch (IOException e) { Logger.error("UdpReceiver fatal", e); }
            }, "udp-receiver");
            t.setDaemon(true);
            t.start();
        }

        // 7. Start folder watcher
        TransferOrchestrator orchestrator = new TransferOrchestrator(config, onEvent);
        new FolderWatcher(config.getInboxDir(), orchestrator::onFileDetected).start();

        // 8. Start web dashboard
        WebDashboard dashboard = new WebDashboard(dashboardState, config);
        try {
            dashboard.start();
        } catch (IOException e) {
            Logger.warn("Could not start dashboard: " + e.getMessage());
        }

        String modeLabel = modeProtocol == null ? "TCP+UDP" : modeProtocol.name() + " only";
        String portInfo  = "";
        if (modeProtocol == null || modeProtocol == Protocol.TCP) portInfo += " — TCP:" + config.getTcpPort();
        if (modeProtocol == null || modeProtocol == Protocol.UDP) portInfo += "  UDP:" + config.getUdpPort();
        Logger.info("Node started [" + modeLabel + "]" + portInfo
                + "  watching:" + config.getInboxDir().toAbsolutePath());

        // 9. Register shutdown hook — runs on Ctrl+C or SIGTERM
        final TcpReceiver finalTcp = tcpReceiver;
        final UdpReceiver finalUdp = udpReceiver;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            Logger.info("Shutting down...");
            if (finalTcp != null) {
                try { finalTcp.close(); } catch (IOException e) {
                    Logger.error("Error closing TCP receiver", e);
                }
            }
            if (finalUdp != null) {
                try { finalUdp.close(); } catch (IOException e) {
                    Logger.error("Error closing UDP receiver", e);
                }
            }
            orchestrator.shutdown(); // waits up to 30s for in-flight transfers
            dashboard.stop();
        }, "shutdown-hook"));

        // 10. Block main thread forever
        // join() on the current thread blocks until it is interrupted.
        // The shutdown hook does the cleanup; main just needs to stay alive.
        try {
            Thread.currentThread().join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
```

---

## Step 7 — Tests

### `ChunkTest.java` — unit tests for Chunk

```java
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
        data[0] ^= 0xFF;                          // flip all bits in first byte
        Chunk corrupted = new Chunk(0, data, data.length);
        assertNotEquals(originalChecksum, corrupted.getChecksum());
    }

    @Test
    public void equalityBasedOnSequenceNumber() {
        Chunk c1 = new Chunk(7, "foo".getBytes(), 3);
        Chunk c2 = new Chunk(7, "bar".getBytes(), 3); // different data, same seqNum
        Chunk c3 = new Chunk(8, "foo".getBytes(), 3); // same data, different seqNum
        assertEquals(c1, c2);
        assertNotEquals(c1, c3);
    }
}
```

### `TcpIntegrationTest.java` — end-to-end TCP test

```java
package com.filetransfer.tcp;

import com.filetransfer.core.*;
import org.junit.*;
import java.io.IOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

import static org.junit.Assert.*;

public class TcpIntegrationTest {

    private static final int PORT = 19502;

    private Path        tempDir;
    private TcpReceiver receiver;
    private Thread      receiverThread;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("tcp-int-test");
        receiver = new TcpReceiver(PORT, tempDir);
        receiverThread = new Thread(() -> {
            try { receiver.listen(); } catch (IOException ignored) {}
        }, "test-tcp-receiver");
        receiverThread.setDaemon(true);
        receiverThread.start();
        Thread.sleep(150); // wait for ServerSocket to bind
    }

    @After
    public void tearDown() throws Exception {
        receiver.close();
        receiverThread.interrupt();
    }

    @Test
    public void smallTextFile() throws Exception {
        transferAndVerify("hello.txt", "Hello, TCP!".getBytes("UTF-8"));
    }

    @Test
    public void binaryFile() throws Exception {
        byte[] content = new byte[4096];
        new Random(42).nextBytes(content);
        transferAndVerify("random.bin", content);
    }

    @Test
    public void multiChunkFile() throws Exception {
        byte[] content = new byte[3 * 1024];
        new Random(7).nextBytes(content);
        transferAndVerify("multi.bin", content, 1024); // force 3 chunks
    }

    @Test
    public void emptyFile() throws Exception {
        transferAndVerify("empty.bin", new byte[0]);
    }

    // -----------------------------------------------------------------------

    private void transferAndVerify(String name, byte[] content) throws Exception {
        transferAndVerify(name, content, 65536);
    }

    private void transferAndVerify(String name, byte[] content, int chunkSize)
            throws Exception {
        // Put source file in a subdirectory so its name is exactly `name`
        // (not something like "src-12345-hello.txt")
        Path sourceDir = Files.createTempDirectory(tempDir, "src-");
        Path source    = sourceDir.resolve(name);
        Files.write(source, content);

        PeerAddress peer = new PeerAddress("127.0.0.1", PORT, 0);
        TransferRequest req = new TransferRequest(
                source.toFile(), Collections.singletonList(peer),
                Protocol.TCP, chunkSize);

        try (TcpSender sender = new TcpSender(peer)) {
            sender.connect();
            sender.sendFile(req);
        }

        Thread.sleep(500); // let handler thread finish writing and moving

        Path received = tempDir.resolve(name);
        assertTrue("File must exist: " + name, Files.exists(received));
        assertArrayEquals("SHA-256 must match",
                sha256(content), sha256(Files.readAllBytes(received)));
    }

    private static byte[] sha256(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }
}
```

---

## Step 8 — Build and run

```bash
# Build everything and run all tests
./gradlew build

# The fat JAR is at:
cli/build/libs/cli-1.0.0-all.jar

# Copy the example config and edit it
cp config.properties.example config.properties
# Set peers=<other_node_ip>:9000:9001

# Run (both protocols)
java -jar cli/build/libs/cli-1.0.0-all.jar

# Or run a single protocol
java -jar cli/build/libs/cli-1.0.0-all.jar --tcp
java -jar cli/build/libs/cli-1.0.0-all.jar --udp

# Open the dashboard
open http://localhost:8080

# Drop a file to send it
cp myfile.pdf inbox/
```

---

## Quick reference — how the pieces connect

```
inbox/ (filesystem)
    │
    │  OS file event (inotify / FSEvents / ReadDirectoryChangesW)
    ▼
FolderWatcher
    │  Consumer<Path>
    ▼
TransferOrchestrator ──────────► echo cooldown check
    │                            directory walk (Files.walk)
    │  one task per file×peer
    ▼
ExecutorService (thread pool)
    │
    ├─── Protocol.TCP ──► TcpSender.connect() → sendFile()
    │                         │
    │                         │  ObjectOutputStream over TCP socket
    │                         ▼
    │                     TcpConnectionHandler (daemon thread)
    │                         │
    │                         ▼
    │                     completed/ (atomic file move)
    │
    └─── Protocol.UDP ──► UdpSender.sendFile()
                              │
                              │  DatagramSocket packets
                              ▼
                          UdpReceiver (single socket, ConcurrentHashMap of state)
                              │
                              ▼
                          completed/ (atomic file move after all chunks received)

All components → Consumer<TransferEvent> → DashboardState → SSE queues → browser
```
