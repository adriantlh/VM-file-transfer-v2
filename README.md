# File Transfer

A peer-to-peer file transfer application written in Java 8 with **no external runtime
dependencies**. Any node can act as both sender and receiver simultaneously. Files or
entire directories dropped into a watched `inbox/` folder are automatically detected
and sent to all configured peers.

---

## Features

| Category | What's included |
|---|---|
| **Transport** | TCP (reliable, ordered) and UDP (fast, best-effort); run both or one via `--tcp` / `--udp` |
| **Integrity** | CRC-32 per chunk (UDP) + MD5 whole-file verification (both) |
| **Compression** | GZIP on TCP transfers (configurable; skips already-compressed types) |
| **UDP reliability** | Redundancy passes — resend every packet N times |
| **UDP overlap mode** | Each byte covered by multiple consecutive packets; recovers lost packets without retransmit |
| **UDP timeout** | Stalled transfers (no progress for 60 s) are automatically discarded and temp files cleaned up |
| **Rate control** | PrecisionPacer — sub-200 µs accuracy; caps UDP throughput to avoid flooding the NIC |
| **Folder transfer** | Drop a directory; entire tree sent and reconstructed on the receiver |
| **Echo prevention** | 30-second cooldown stops a just-received file from being immediately re-sent |
| **File stability** | Polls file size before sending to detect incomplete writes |
| **TCP resilience** | 5 connect attempts with 2-second delay between retries |
| **Duration logging** | Every transfer logs file size and wall-clock duration on both sender and receiver |
| **Dashboard** | Embedded web dashboard at `http://localhost:8080` with live SSE event feed |

---

## Project structure

```
file-transfer/
├── core/   — shared models
│             Chunk, TransferMetadata, TransferRequest, TransferEvent,
│             HashUtil, Logger, Protocol, PeerAddress
├── tcp/    — TcpSender, TcpReceiver, TcpConnectionHandler
├── udp/    — UdpSender, UdpReceiver, PrecisionPacer
└── cli/    — Main, Config, FolderWatcher, TransferOrchestrator,
              DashboardState, WebDashboard
```

---

## Build

```bash
./gradlew build          # compile + all tests (Linux / macOS)
gradlew.bat build        # Windows

./gradlew test           # tests only
./gradlew cli:jar        # fat JAR → cli/build/libs/cli-1.0.0-all.jar
```

`build` runs all four test suites:

| Suite | What it tests |
|---|---|
| `ChunkTest` | CRC-32 computation and corruption detection |
| `TransferMetadataTest` | Serialize/deserialize round-trips including special chars, MD5, and legacy format compat |
| `UdpReceiverTest` | Corrupt chunk discard, valid chunk write, out-of-order reassembly |
| `TcpIntegrationTest` | End-to-end send/receive over localhost verified with SHA-256 (4 cases) |

---

## Quick start

```bash
cp config.properties.example config.properties
# Edit peers= to point at the other node

java -jar cli/build/libs/cli-1.0.0-all.jar           # both TCP and UDP (default)
java -jar cli/build/libs/cli-1.0.0-all.jar --tcp     # TCP only
java -jar cli/build/libs/cli-1.0.0-all.jar --udp     # UDP only
```

`--tcp` and `--udp` restrict which receiver starts and which protocol the sender uses.
With no flag both receivers start and `default.protocol` in `config.properties` controls sends.

Then open **http://localhost:8080** in a browser to see the live transfer dashboard.

---

## Sending files

**Single file**
```bash
cp /path/to/report.pdf inbox/
```

**Entire directory** (structure is preserved on the receiver)
```bash
cp -r /path/to/project/ inbox/
```

The node detects the new entry, waits for the write to finish, then sends it to every
configured peer. On the receiver the file (or directory tree) appears in `completed/`.

---

## Protocol choice

| `default.protocol` | When to use |
|---|---|
| `TCP` | Reliable delivery. Default. Use for all critical files. |
| `UDP` | Lower latency on trusted LANs. Tune `udp.overlap.ratio` or `udp.redundancy.passes` for lossy links. |

---

## Configuration reference

| Property | Default | Description |
|---|---|---|
| `node.tcp.port` | `9000` | TCP listening port |
| `node.udp.port` | `9001` | UDP listening port |
| `peers` | *(empty)* | Comma-separated `host:tcpPort:udpPort` entries |
| `default.protocol` | `TCP` | `TCP` or `UDP` |
| `chunk.size.bytes` | `65536` | Chunk size in bytes (64 KB) |
| `tcp.compression` | `false` | GZIP-compress payload before TCP transfer |
| `udp.redundancy.passes` | `1` | Times each UDP packet is transmitted |
| `udp.overlap.ratio` | `0.0` | Overlap ratio 0.0–0.9 (0.5 = each byte in ~2 packets) |
| `udp.rate.mbps` | `0` | UDP send rate cap in Mbps; 0 = unlimited |
| `inbox.dir` | `./inbox` | Directory watched for outgoing files/folders |
| `completed.dir` | `./completed` | Where received files are placed |
| `outbox.dir` | `./outbox` | Reserved for manual staging (not auto-watched) |
| `dashboard.port` | `8080` | Web dashboard HTTP port |
