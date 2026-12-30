package dev.bethge.shipir.streaming;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * The output of one console that is on its way to the client: handed to the sender and not yet written to the socket.
 * {@link #reserve} makes the producer wait while that is at its limit, so the backlog of a slow or stalled client stays
 * in the container's terminal instead of the heap. {@link #close} wakes the producer for good.
 */
final class ExecOutputWindow {

    private final int limit;
    // guarded by this
    private final Deque<Integer> unwritten = new ArrayDeque<>();
    private long pending;
    private boolean closed;

    ExecOutputWindow(int limit) {
        this.limit = limit;
    }

    /**
     * Counts a frame of {@code size} as on its way, waiting until it fits. A frame larger than the limit passes once
     * nothing else is pending. False if the window is closed (or the thread interrupted): the frame must not be sent.
     */
    synchronized boolean reserve(int size) {
        while (!closed && pending > 0 && pending + size > limit) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        if (closed) {
            return false;
        }
        add(size);
        return true;
    }

    /** Like {@link #reserve} without waiting, for the bounded replay of the output that preceded the subscription. */
    synchronized void add(int size) {
        unwritten.addLast(size);
        pending += size;
    }

    /** The oldest frame was written to the socket (frames of a console are written in the order they were sent). */
    synchronized void written() {
        Integer size = unwritten.pollFirst();
        if (size != null) {
            pending -= size;
            notifyAll();
        }
    }

    synchronized void close() {
        closed = true;
        unwritten.clear();
        pending = 0;
        notifyAll();
    }
}
