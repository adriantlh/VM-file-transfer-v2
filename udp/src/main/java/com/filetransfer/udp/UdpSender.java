package com.filetransfer.udp;

import com.filetransfer.core.Chunk;
import com.filetransfer.core.HashUtil;
import com.filetransfer.core.Logger;
import com.filetransfer.core.PeerAddress;
import com.filetransfer.core.TransferMetadata;
import com.filetransfer.core.TransferRequest;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;

public class UdpSender {

    private final PeerAddress peer;
    /** Target send rate in Mbps; 0 = unlimited. */
    private final double rateMbps;
    private final int redundancyPasses;
    /**
     * Overlap ratio in [0.0, 0.9].  0.0 = standard (stride == chunkSize).
     * 0.5 = each byte appears in ~2 consecutive packets, recovering one lost packet.
     */
    private final double overlapRatio;

    public UdpSender(PeerAddress peer) {
        this(peer, 0.0, 1, 0.0);
    }

    public UdpSender(PeerAddress peer, double rateMbps, int redundancyPasses, double overlapRatio) {
        this.peer          = peer;
        this.rateMbps      = rateMbps;
        this.redundancyPasses = Math.max(1, redundancyPasses);
        this.overlapRatio  = Math.min(0.9, Math.max(0.0, overlapRatio));
    }

    public void sendFile(TransferRequest request) throws IOException {
        java.io.File file  = request.getSourceFile();
        int chunkSize      = request.getChunkSizeBytes();
        long fileSize      = file.length();

        // Stride is smaller than chunkSize when overlap is enabled.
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
        int port = peer.getUdpPort();

        // Header overhead per data packet: seqNum(4) + checksum(8) + length(4) = 16 bytes
        int packetSize = 16 + chunkSize;
        PrecisionPacer pacer = PrecisionPacer.forRate(rateMbps, packetSize);

        try (DatagramSocket socket = new DatagramSocket()) {
            // Build metadata packet: sentinel(-1, 4 bytes) + UTF-8 payload.
            byte[] metaBytes  = meta.serialize().getBytes("UTF-8");
            ByteBuffer metaBuf = ByteBuffer.allocate(4 + metaBytes.length);
            metaBuf.putInt(-1);
            metaBuf.put(metaBytes);
            byte[] metaPacket = metaBuf.array();

            // Send metadata once per pass — receiver needs it before chunks arrive.
            for (int p = 0; p < redundancyPasses; p++) {
                socket.send(new DatagramPacket(metaPacket, metaPacket.length, addr, port));
            }

            // Send data passes.  Uses seek-based reads so overlap strides work correctly.
            for (int pass = 0; pass < redundancyPasses; pass++) {
                try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                    for (int seq = 0; seq < totalChunks; seq++) {
                        long offset = (long) seq * stride;
                        int  length = (int) Math.min(chunkSize, fileSize - offset);
                        byte[] data = new byte[length];
                        raf.seek(offset);
                        raf.readFully(data);

                        Chunk chunk = new Chunk(seq, data, length);
                        ByteBuffer bb = ByteBuffer.allocate(4 + 8 + 4 + length);
                        bb.putInt(chunk.getSequenceNumber());
                        bb.putLong(chunk.getChecksum());
                        bb.putInt(chunk.getLength());
                        bb.put(chunk.getData(), 0, chunk.getLength());

                        socket.send(new DatagramPacket(bb.array(), bb.array().length, addr, port));
                        pacer.waitForSlot();
                    }
                }
            }
        }

        Logger.info("UDP sent: " + request.getEffectiveFileName() + " -> " + peer
                + (redundancyPasses > 1 ? " (" + redundancyPasses + " passes)" : "")
                + (overlapRatio > 0.0 ? " [overlap=" + overlapRatio + "]" : "")
                + (rateMbps > 0 ? " [rate=" + rateMbps + " Mbps]" : ""));
    }
}

