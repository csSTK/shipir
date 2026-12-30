package dev.bethge.shipir.common.stream;

import java.util.AbstractCollection;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;

/**
 * How much of a log or run output may be replayed to one WebSocket session at once, counted in bytes on the wire, and
 * the send buffer that holds it. Every replay is bounded with this: the buffers for late viewers, the lines held for
 * tail all and the share of a numeric tail that is not rate limited. A browser opens one socket per topic, so a
 * session holds one replay.
 *
 * <p>Rate limited log lines are bounded per second too ({@link #WINDOW_BYTES}), so a replay plus one second of lines
 * always fits the buffer. Consecutive seconds do not: a sustained flood to a reader slower than it ends in a
 * disconnect.
 */
public final class ReplayBudget {

    /**
     * Bytes of one replay. Holds 5000 plain ASCII log lines of 4,000,000 characters or 2000 run output lines of the
     * same size; text that JSON or UTF-8 expands (control characters take six bytes) gets fewer lines, the newest ones.
     */
    public static final int BYTES = 13 * 512 * 1024;

    /** Unsent bytes a session may queue before it is closed: a replay plus 1.5 MiB for the lines arriving meanwhile. */
    public static final int SEND_BUFFER_BYTES = BYTES + 3 * 512 * 1024;

    /**
     * Bytes of rate limited log lines per second: what the buffer holds besides a replay, less a margin for marker
     * frames. Above 2000 lines of 200 characters, so ordinary lines reach the line limit first.
     */
    public static final int WINDOW_BYTES = SEND_BUFFER_BYTES - BYTES - 64 * 1024;

    /** Fixed allowance per frame for the STOMP headers and the JSON field names and values besides the texts. */
    private static final int FRAME_BYTES = 400;

    private ReplayBudget() {
    }

    /** Bytes of a frame carrying these texts (null ones are left out). */
    public static int cost(String... texts) {
        int bytes = FRAME_BYTES;
        for (String text : texts) {
            bytes += escapedBytes(text);
        }
        return bytes;
    }

    /** UTF-8 bytes of the text inside a JSON string, escapes included; 0 for null. One pass, nothing allocated. */
    public static int escapedBytes(String text) {
        if (text == null) {
            return 0;
        }
        int bytes = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                bytes += 2;
            } else if (c < 0x20) {
                bytes += c == '\b' || c == '\t' || c == '\n' || c == '\f' || c == '\r' ? 2 : 6;
            } else if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800 || Character.isSurrogate(c)) {
                bytes += 2; // a surrogate pair is four bytes
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /**
     * The newest items within a line and a byte limit; adding drops the oldest ones. The newest item always stays.
     * Not thread safe.
     */
    public static final class Buffer<T> extends AbstractCollection<T> {
        private record Entry<T>(T item, int cost) {
        }

        private final Deque<Entry<T>> entries = new ArrayDeque<>();
        private final int maxLines;
        private final int maxBytes;
        private long bytes;
        private int dropped;

        public Buffer(int maxLines, int maxBytes) {
            this.maxLines = maxLines;
            this.maxBytes = maxBytes;
        }

        public void add(T item, int cost) {
            entries.addLast(new Entry<>(item, cost));
            bytes += cost;
            while (entries.size() > 1 && (entries.size() > maxLines || bytes > maxBytes)) {
                bytes -= entries.removeFirst().cost();
                dropped++;
            }
        }

        /** How many items were dropped so far. */
        public int dropped() {
            return dropped;
        }

        @Override
        public Iterator<T> iterator() {
            Iterator<Entry<T>> all = entries.iterator();
            return new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return all.hasNext();
                }

                @Override
                public T next() {
                    return all.next().item();
                }
            };
        }

        @Override
        public int size() {
            return entries.size();
        }
    }

    /** One replay budget for lines that are sent as they arrive; it is full again after a window. Not thread safe. */
    public static final class Allowance {
        private final long windowMillis;
        private long windowEnd = Long.MIN_VALUE;
        private int left;

        public Allowance(long windowMillis) {
            this.windowMillis = windowMillis;
        }

        /** Takes {@code cost} bytes; false if that much is not left. */
        public boolean take(int cost, long nowMillis) {
            if (nowMillis >= windowEnd) {
                windowEnd = nowMillis + windowMillis;
                left = BYTES;
            }
            if (cost > left) {
                return false;
            }
            left -= cost;
            return true;
        }
    }
}
