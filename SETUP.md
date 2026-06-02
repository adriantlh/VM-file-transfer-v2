# Setup Guide — Two-Node File Transfer

## Prerequisites (both nodes)

- Java 8 JDK — verify with `java -version` and `javac -version`
- Network connectivity between both nodes
- Firewall rules allowing inbound traffic on four ports:

| Port | Protocol | Purpose |
|---|---|---|
| `node.tcp.port` (default 9000) | TCP | Incoming file transfers |
| `node.udp.port` (default 9001) | UDP | Incoming UDP file transfers |
| `dashboard.port` (default 8080) | TCP | Web dashboard (local access only is fine) |

The Gradle wrapper (`gradlew` / `gradlew.bat`) is included; no Gradle pre-install needed.

---

## Step 1 — Clone and build (both nodes)

```bash
git clone <repo-url>
cd file-transfer
./gradlew build          # Linux / macOS
gradlew.bat build        # Windows
```

This compiles all modules and runs all tests. The runnable JAR is produced at:

```
cli/build/libs/cli-1.0.0-all.jar
```

---

## Step 2 — Configure Node A

```bash
cp config.properties.example config.properties
```

Edit `config.properties`:

```properties
node.tcp.port=9000
node.udp.port=9001
peers=<NODE_B_IP>:9000:9001
default.protocol=TCP
dashboard.port=8080
```

---

## Step 3 — Configure Node B

Same steps as Node A, but point `peers` back at Node A:

```properties
node.tcp.port=9000
node.udp.port=9001
peers=<NODE_A_IP>:9000:9001
default.protocol=TCP
dashboard.port=8080
```

---

## Step 4 — Verify network connectivity

```bash
# TCP port check (from Node A toward Node B)
nc -zv <NODE_B_IP> 9000

# UDP port check
nc -zvu <NODE_B_IP> 9001
```

If `nc` is not available:

```bash
telnet <NODE_B_IP> 9000
```

---

## Step 5 — Start both nodes

```bash
# Run both TCP and UDP (default — uses default.protocol from config.properties)
java -jar cli/build/libs/cli-1.0.0-all.jar

# TCP only — only the TCP receiver starts; sender always uses TCP
java -jar cli/build/libs/cli-1.0.0-all.jar --tcp

# UDP only — only the UDP receiver starts; sender always uses UDP
java -jar cli/build/libs/cli-1.0.0-all.jar --udp
```

For Part A (TCP) use `--tcp` on both nodes. For Part B (UDP) use `--udp` on both nodes.
This keeps each application cleanly separate.

On startup each node:

1. Creates `inbox/`, `outbox/`, and `completed/` if they do not exist.
2. Starts listening on the configured TCP port, UDP port, or both (depending on the flag).
3. Starts watching `inbox/` for new files and directories.
4. Starts the web dashboard (default `http://localhost:8080`).

---

## Step 6 — Transfer a file

On Node A:

```bash
cp /path/to/myfile.pdf inbox/
```

On Node B the file appears in `completed/` once the transfer finishes.

To send an entire directory:

```bash
cp -r /path/to/project inbox/
# completed/project/ is recreated on Node B with the same structure
```

---

## Step 7 — Verify the transfer

On Node B:

```bash
ls completed/
sha256sum completed/myfile.pdf
```

Compare with the original on Node A:

```bash
sha256sum inbox-original/myfile.pdf   # or wherever you kept a copy
```

Both hashes must match. You can also watch transfers live in the dashboard:
`http://localhost:8080`

---

## Firewall quick reference

**Linux — ufw:**

```bash
sudo ufw allow 9000/tcp
sudo ufw allow 9001/udp
sudo ufw allow 8080/tcp   # dashboard — restrict to local subnet if preferred
```

**Linux — iptables:**

```bash
sudo iptables -A INPUT -p tcp --dport 9000 -j ACCEPT
sudo iptables -A INPUT -p udp --dport 9001 -j ACCEPT
sudo iptables -A INPUT -p tcp --dport 8080 -j ACCEPT
```

**Windows Defender Firewall (PowerShell, run as Administrator):**

```powershell
New-NetFirewallRule -DisplayName "FileTransfer TCP"       -Direction Inbound -Protocol TCP -LocalPort 9000 -Action Allow
New-NetFirewallRule -DisplayName "FileTransfer UDP"       -Direction Inbound -Protocol UDP -LocalPort 9001 -Action Allow
New-NetFirewallRule -DisplayName "FileTransfer Dashboard" -Direction Inbound -Protocol TCP -LocalPort 8080 -Action Allow
```

---

## Troubleshooting

**"Connection refused" on TCP**
→ Node B is not running, or port 9000 is blocked. Confirm the app is running on Node B and
the firewall allows inbound TCP on 9000.

**File appears in `inbox/` but nothing happens**
→ Check stdout/stderr logs. On some systems `WatchService` misses events for files that are
*moved* rather than *copied*. Use `cp` instead of `mv`.

**File sent but receiver reports MD5 mismatch**
→ Network corruption. Switch to `default.protocol=TCP` if currently using UDP, or increase
`udp.redundancy.passes` or `udp.overlap.ratio`.

**UDP transfer completes but file is empty or truncated**
→ The metadata packet (sequence −1) was lost so the receiver never allocated the transfer
state. Increase `udp.redundancy.passes=3` so the metadata is sent multiple times.

**UDP transfer never appears in `completed/`**
→ Packets were lost and the transfer stalled. The receiver automatically discards and
cleans up any UDP transfer that makes no progress for 60 seconds — you will see a
`WARN UDP transfer timed out` line in the log. Increase `udp.redundancy.passes` or
`udp.overlap.ratio` and retry.

**Dashboard not loading**
→ Check that port 8080 is not in use by another process. Change `dashboard.port` in
`config.properties` if needed.

**Port already in use**
→ Change `node.tcp.port`, `node.udp.port`, or `dashboard.port` and update the matching
`peers=` entry on the other node.

**`java.lang.UnsupportedClassVersionError`**
→ JAR was compiled with a newer JDK. Confirm both nodes run Java 8: `java -version`.

**Echo loop — file keeps being re-sent**
→ `inbox/` and `completed/` must be different directories. If they overlap, every received
file immediately re-triggers the watcher. The built-in 30-second echo cooldown covers most
accidental cases, but a misconfigured directory layout overrides it.
