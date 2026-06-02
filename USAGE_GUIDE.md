# Usage Guide

This guide covers day-to-day operation once the application is already running.
For first-time setup see [SETUP.md](SETUP.md).

---

## Starting the node

```bash
java -jar cli/build/libs/cli-1.0.0-all.jar
```

Expected startup output:

```
[2026-06-02 14:00:01] INFO  TcpReceiver listening on port 9000
[2026-06-02 14:00:01] INFO  UdpReceiver listening on port 9001
[2026-06-02 14:00:01] INFO  FolderWatcher watching: /home/user/file-transfer/inbox
[2026-06-02 14:00:01] INFO  Dashboard: http://localhost:8080
[2026-06-02 14:00:01] INFO  Node started — TCP:9000  UDP:9001  watching:/home/user/file-transfer/inbox
```

Open **http://localhost:8080** in a browser to see the live dashboard. The dot in the
header turns green when the SSE connection is established.

---

## Sending a single file

Drop any file into `inbox/`. The watcher detects it, waits for the write to finish,
and sends it to every peer listed in `config.properties`.

```bash
cp report.pdf inbox/
```

On the receiver the file appears in `completed/report.pdf`.

The node waits for the file's size to be stable across two consecutive 300 ms readings
before triggering the send. This prevents sending a file that is still being written.

---

## Sending a directory

Drop an entire directory into `inbox/`. The directory tree is walked recursively and
each file is sent individually. The receiver reconstructs the full structure under
`completed/`.

```bash
cp -r project/ inbox/
```

If `inbox/project/` contains:
```
src/Main.java
src/util/Helper.java
README.md
```

The receiver writes:
```
completed/project/src/Main.java
completed/project/src/util/Helper.java
completed/project/README.md
```

The source directory is moved to `completed/` on the sender once **all** files finish
transferring. If any file fails, the directory stays in `inbox/` for manual retry.

---

## Choosing TCP vs UDP

Set `default.protocol` in `config.properties` before starting:

```properties
default.protocol=TCP    # reliable, ordered — use for critical files
default.protocol=UDP    # lower latency — tune for your network conditions
```

| Characteristic | TCP | UDP |
|---|---|---|
| Delivery guarantee | Yes | No (tune with overlap / redundancy) |
| Order guarantee | Yes | No (receiver reassembles by offset) |
| Connection overhead | Yes | No |
| Best for | Critical files, WAN | Large files on trusted LANs |

---

## TCP compression (GZIP)

Enable in `config.properties`:

```properties
tcp.compression=true
```

The sender compresses the file with GZIP before chunking it. The receiver
decompresses after receiving all chunks and verifying the MD5.

**When it helps:** text files, log files, source code, CSV, XML, JSON.  
**When it doesn't help:** JPEG, MP4, ZIP, already-compressed archives — GZIP cannot
compress them further and adds CPU overhead for no benefit. Leave `tcp.compression=false`
for those.

---

## UDP tuning

### Redundancy passes

Resend every packet N times. The receiver's BitSet deduplicates arrivals, so duplicate
packets are harmless.

```properties
udp.redundancy.passes=2   # each packet sent twice — recovers ~50% packet loss
udp.redundancy.passes=3   # recovers ~66% packet loss
```

Total bandwidth used = original × N.

### Overlap mode

Adjacent packets cover overlapping byte ranges. A single lost packet can be reconstructed
from the data already present in its neighbours — without resending anything.

```properties
udp.overlap.ratio=0.5   # each byte covered by ~2 packets
udp.overlap.ratio=0.25  # lighter — each byte covered by ~1.33 packets
```

- `0.0` — standard mode (no overlap, minimum bandwidth).
- `0.5` — any single lost packet is fully recovered as long as it is not the very
  first or last packet in the stream.
- `0.9` — maximum redundancy; each byte covered by ~10 packets.

Overlap increases the number of packets sent by a factor of `1 / (1 - ratio)`.
At `0.5` you send twice as many packets for the same file.

**Overlap vs redundancy passes:** overlap provides *structural* recovery — the missing
data is already present in adjacent packets. Redundancy passes provide *temporal*
recovery — the same packet is sent again later. Use overlap for bursty loss, passes for
random loss.

### Rate cap

Prevent the sender from flooding the NIC on a shared link:

```properties
udp.rate.mbps=50    # cap at 50 Mbps
udp.rate.mbps=100   # cap at 100 Mbps
udp.rate.mbps=0     # unlimited (default)
```

Rate limiting uses `PrecisionPacer`, which enforces the inter-packet interval with
sub-200 µs accuracy using a hybrid park + busy-spin strategy.

### Combining options

Options are independent and can be combined:

```properties
default.protocol=UDP
udp.redundancy.passes=2
udp.overlap.ratio=0.25
udp.rate.mbps=80
```

This sends each overlapping chunk twice at up to 80 Mbps.

---

## Web dashboard

Open **http://localhost:8080** at any time while the node is running.

The dashboard shows:

- **Status bar** — TCP port, UDP port, inbox directory, dashboard port.
- **Transfer log** — live feed of every SEND_START, SEND_OK, SEND_FAIL, RECV_OK, and
  RECV_FAIL event, newest at the top.
- Each row shows: timestamp, event kind, filename, peer IP, protocol, file size, and
  any error detail.

Events are streamed via Server-Sent Events (SSE) — no polling, no page reload needed.
When you open a new tab the last 200 events are replayed so you immediately see recent
history.

The connection indicator (dot in the header) is:

- **Green + pulsing** — connected and receiving events.
- **Red** — connection lost; browser reconnects automatically.

---

## Working directories

| Directory | Purpose |
|---|---|
| `inbox/` | Drop files or folders here to send them. After a successful transfer the entry is moved to `completed/`. |
| `completed/` | Where received files land. Also where sent files are moved after a successful transfer. |
| `outbox/` | Reserved; not watched. Available for manual staging. |

Do not overlap these directories. If `inbox/` and `completed/` point to the same
path, received files will immediately trigger re-sends (the 30-second echo cooldown
will suppress most of them, but it is not a substitute for correct configuration).

---

## Echo suppression

If a filename appears in `inbox/` within 30 seconds of the node having sent a file
with the same name, the watcher skips it. This prevents feedback loops in topologies
where `completed/` is symlinked into another node's `inbox/`.

The cooldown is per filename (not full path). It resets after 30 seconds, so a
legitimate re-send of the same filename works fine — just wait 30 seconds.

---

## Integrity verification

Both protocols verify file integrity automatically:

1. **CRC-32** — computed on each chunk before sending (UDP). Corrupt chunks are
   discarded silently with a `WARN` log line.
2. **MD5** — computed on the whole file before sending, included in the transfer
   metadata. The receiver recomputes and compares after reassembly. A mismatch is
   logged as an error and the temp file is deleted.

You do not need to run a separate checksum tool; integrity is verified end-to-end on
every transfer.

---

## Stopping the node

Send `SIGINT` (Ctrl+C) or `SIGTERM`. The shutdown hook:

1. Closes the TCP `ServerSocket` (unblocks the accept loop).
2. Closes the UDP `DatagramSocket`.
3. Waits up to 30 seconds for in-flight transfers to complete.
4. Stops the web dashboard.

In-progress transfers that have not completed by the time the node shuts down will
leave a `.transfer-*.tmp` or `.udp-transfer-*.tmp` file in `completed/`. These are
safe to delete manually.
