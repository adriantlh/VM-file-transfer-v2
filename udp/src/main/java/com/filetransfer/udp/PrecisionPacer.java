package com.filetransfer.udp;

import java.util.concurrent.locks.LockSupport;

/**
 * Hybrid spin-park rate limiter for UDP packet pacing.
 *
 * For inter-packet delays above 200 µs it parks the thread (cheap, OS-scheduled).
 * For the sub-200 µs tail it busy-spins on System.nanoTime() to avoid the ~50 µs
 * wakeup jitter inherent in LockSupport.parkNanos.
 *
 * Usage:
 *   PrecisionPacer pacer = PrecisionPacer.forRate(50.0, 65552);  // 50 Mbps, ~64 KB packets
 *   for each packet: { send(packet); pacer.waitForSlot(); }
 */
public final class PrecisionPacer {

    /** Nanos between consecutive packet sends; 0 means unlimited (no pacing). */
    private final long intervalNanos;
    private long nextSendNanos;

    private PrecisionPacer(long intervalNanos) {
        this.intervalNanos = intervalNanos;
        this.nextSendNanos = System.nanoTime();
    }

    /**
     * Creates a pacer targeting the given throughput.
     *
     * @param targetMbps    desired send rate in megabits per second; ≤0 means unlimited
     * @param packetBytes   total on-wire byte count of each packet (headers + payload)
     */
    public static PrecisionPacer forRate(double targetMbps, int packetBytes) {
        if (targetMbps <= 0) {
            return new PrecisionPacer(0);
        }
        long bitsPerPacket  = (long) packetBytes * 8;
        long bitsPerSecond  = (long) (targetMbps * 1_000_000);
        long nanos          = (bitsPerPacket * 1_000_000_000L) / bitsPerSecond;
        return new PrecisionPacer(Math.max(1L, nanos));
    }

    /** Creates a pacer with no rate limit. */
    public static PrecisionPacer unlimited() {
        return new PrecisionPacer(0);
    }

    /**
     * Blocks until it is time to send the next packet.
     * Call this immediately after each send so the pacer tracks wall-clock time
     * rather than accumulating drift.
     */
    public void waitForSlot() {
        if (intervalNanos <= 0) return;

        nextSendNanos += intervalNanos;
        long remaining = nextSendNanos - System.nanoTime();
        if (remaining <= 0) return;

        // Park for the bulk of the wait (saves CPU on long intervals).
        if (remaining > 200_000L) {
            LockSupport.parkNanos(remaining - 150_000L);
        }

        // Busy-spin for the final ≤200 µs to meet the deadline precisely.
        //noinspection StatementWithEmptyBody
        while (System.nanoTime() < nextSendNanos) { /* spin */ }
    }
}
