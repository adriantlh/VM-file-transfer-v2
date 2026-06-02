package com.filetransfer.cli;

import com.filetransfer.core.TransferEvent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * Thread-safe store for transfer events.
 * Keeps a rolling history of the last MAX_EVENTS events, and fans each new
 * event out to all connected SSE clients via per-client BlockingQueues.
 */
public class DashboardState {

    private static final int MAX_EVENTS = 200;

    private final Deque<TransferEvent> history = new ArrayDeque<>();
    private final CopyOnWriteArrayList<BlockingQueue<TransferEvent>> subscribers =
            new CopyOnWriteArrayList<>();

    public void addEvent(TransferEvent event) {
        synchronized (history) {
            history.addFirst(event);
            if (history.size() > MAX_EVENTS) history.removeLast();
        }
        // Non-blocking offer: a slow client simply misses the event rather than
        // blocking the sender thread.
        for (BlockingQueue<TransferEvent> q : subscribers) {
            q.offer(event);
        }
    }

    /** Returns a snapshot of recent events, newest first. */
    public List<TransferEvent> getRecentEvents() {
        synchronized (history) {
            return new ArrayList<>(history);
        }
    }

    /** Registers a new SSE client and returns the queue it should drain. */
    public BlockingQueue<TransferEvent> subscribe() {
        BlockingQueue<TransferEvent> q = new LinkedBlockingQueue<>();
        subscribers.add(q);
        return q;
    }

    public void unsubscribe(BlockingQueue<TransferEvent> q) {
        subscribers.remove(q);
    }
}
