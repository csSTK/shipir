package dev.bethge.shipir.streaming;

import dev.bethge.shipir.common.stream.ReplayBudget;
import dev.bethge.shipir.docker.dto.LogLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Logic shared by {@link LogStreamHandler} (one container) and {@link DeploymentLogStreamService} (one Compose
 * project): SUBSCRIBE header parsing, line capping and the per-second rate window. The reference counting and locking
 * stay in the two services, because their stream shapes differ (one follow vs. a worker with many followers).
 */
final class LogStreamSupport {

    private static final Logger log = LoggerFactory.getLogger(LogStreamSupport.class);

    private LogStreamSupport() {
    }

    /** {@code tail} header: 100, 200, 500, 1000 or all (-1); null = {@code defaultTail}. Anything else is refused. */
    static int parseTail(String header, int defaultTail) {
        if (header == null) {
            return defaultTail;
        }
        return switch (header) {
            case "100" -> 100;
            case "200" -> 200;
            case "500" -> 500;
            case "1000" -> 1000;
            case "all" -> -1;
            default -> throw new IllegalArgumentException("Invalid tail");
        };
    }

    /** {@code timestamps} header: true or false; null = false. Anything else is refused. */
    static boolean parseTimestamps(String header) {
        if (header == null) {
            return false;
        }
        return switch (header) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid timestamps");
        };
    }

    /** Cuts a line to {@code maxLength} characters and marks the cut. */
    static String capLength(String text, int maxLength) {
        return text.length() > maxLength ? text.substring(0, maxLength) + " [truncated]" : text;
    }

    /** ISO instant of the line, only when the subscriber asked for timestamps. */
    static String timestampOf(LogLine line, boolean wanted) {
        return line.timestamp() == null || !wanted ? null : line.timestamp().toString();
    }

    static String skippedMarker(int dropped) {
        return "[" + dropped + " lines skipped: rate limit]";
    }

    static String backlogMarker(int dropped) {
        return "[" + dropped + " older lines skipped: view limit]";
    }

    static void closeQuietly(Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Exception e) {
            // closing is best effort, the stream is gone either way
        }
    }

    /**
     * Lower bound for re-following an ended stream. Docker compares {@code since} with the daemon clock, which may
     * differ from Shipir's on a remote host: prefer the daemon's own timestamp of the last delivered line
     * ({@code lastDaemonTimestamp}, null when timestamps were off), else Shipir's end time backed off by {@code margin}
     * (covers a daemon clock behind by up to the margin; a clock ahead only produces repeated lines).
     */
    static Instant followSince(Instant lastDaemonTimestamp, Instant endedAt, Duration margin) {
        return lastDaemonTimestamp != null ? lastDaemonTimestamp : endedAt.minus(margin);
    }

    /** Lines and bytes per wall-clock second with a counter of what was dropped. Not thread safe; callers hold the stream lock. */
    static final class RateWindow {
        private long second = Long.MIN_VALUE;
        private int lines;
        private int bytes;
        private int dropped;

        /** Moves to {@code nowSecond}; returns how many lines the previous second dropped (0 if the second is unchanged). */
        int roll(long nowSecond) {
            if (nowSecond == second) {
                return 0;
            }
            second = nowSecond;
            lines = 0;
            bytes = 0;
            int d = dropped;
            dropped = 0;
            return d;
        }

        /** Returns the dropped count not yet reported and resets it (for the end of a stream). */
        int takeDropped() {
            int d = dropped;
            dropped = 0;
            return d;
        }

        boolean isFull(int maxLines) {
            return lines >= maxLines;
        }

        /** Whether a frame of {@code cost} bytes is more than the second may still carry. */
        boolean isOverBytes(int cost) {
            return bytes + cost > ReplayBudget.WINDOW_BYTES;
        }

        void take() {
            lines++;
        }

        void take(int cost) {
            lines++;
            bytes += cost;
        }

        void drop() {
            dropped++;
        }
    }

    /** How long after a follow opens its lines count as the replay of the requested tail. */
    static final Duration BACKLOG_WINDOW = Duration.ofSeconds(5);
    /** A held replay is over once no line arrived for this long. */
    static final Duration BACKLOG_IDLE = Duration.ofMillis(500);
    /** How often the services look for held replays and unreported skip counts. */
    private static final long FLUSH_DELAY_MILLIS = 250;

    /**
     * Runs {@code flush} on a daemon thread of its own: the application's task scheduler has one thread, which a long
     * job (backup, update check) would block for minutes. A failed run is logged and the later ones still happen.
     * The caller shuts the executor down.
     */
    static ScheduledExecutorService startFlusher(String threadName, Runnable flush) {
        ScheduledExecutorService flusher = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name(threadName).factory());
        flusher.scheduleWithFixedDelay(() -> {
            try {
                flush.run();
            } catch (RuntimeException e) {
                log.warn("Flushing held log lines failed: {}", e.getClass().getSimpleName());
            }
        }, FLUSH_DELAY_MILLIS, FLUSH_DELAY_MILLIS, TimeUnit.MILLISECONDS);
        return flusher;
    }

    /** A line of a held replay, already capped. */
    record HeldLine(String stream, String text, String timestamp) {
    }

    /** The budget of one stream's numeric tail (see {@link Backlog}). */
    static ReplayBudget.Allowance tailAllowance() {
        return new ReplayBudget.Allowance(BACKLOG_WINDOW.toMillis());
    }

    /**
     * The lines Docker replays when a follow opens. They arrive at once, so the live rate limit would cut their newest
     * end; they are exempt from it, once per follow and only within {@link #BACKLOG_WINDOW}.
     *
     * <p>With a numeric tail the first {@code tail} lines pass unlimited, as long as the stream's {@link
     * ReplayBudget.Allowance} lasts. With tail all the size is unknown: the lines are held in a ring that keeps the
     * newest ones (bounded in lines and bytes) until the replay goes quiet, the window is over or the stream ends.
     * Not thread safe; callers hold the stream lock.
     */
    static final class Backlog {
        private final long deadline;
        private final int lineBytes;
        private final ReplayBudget.Allowance allowance;
        private int exempt;
        private ReplayBudget.Buffer<HeldLine> held;
        private long lastLineAt;

        /** {@code lineBytes}: what a frame adds to text and timestamp besides the fixed allowance (origin names). */
        Backlog(int tail, long nowMillis, int maxLines, int maxBytes, int lineBytes,
                ReplayBudget.Allowance allowance) {
            this.deadline = nowMillis + BACKLOG_WINDOW.toMillis();
            this.lineBytes = lineBytes;
            this.allowance = allowance;
            this.exempt = Math.max(0, tail);
            this.held = tail < 0 ? new ReplayBudget.Buffer<>(maxLines, maxBytes) : null;
        }

        /** True while lines have to be given to {@link #hold} instead of being published. */
        boolean isHolding() {
            return held != null;
        }

        void hold(HeldLine line, long nowMillis) {
            held.add(line, cost(line.text(), line.timestamp()));
            lastLineAt = nowMillis;
        }

        /** Whether the held lines should be released now. */
        boolean isDue(long nowMillis) {
            return held != null && (nowMillis >= deadline
                    || !held.isEmpty() && nowMillis - lastLineAt >= BACKLOG_IDLE.toMillis());
        }

        /** Ends holding; returns the kept lines, preceded by a marker line if older ones were dropped. */
        List<HeldLine> release() {
            if (held == null) {
                return List.of();
            }
            List<HeldLine> lines = new ArrayList<>(held.size() + 1);
            if (held.dropped() > 0) {
                lines.add(new HeldLine("STDERR", backlogMarker(held.dropped()), null));
            }
            lines.addAll(held);
            held = null;
            return lines;
        }

        /** Whether a line arriving now is part of a numeric tail and therefore not rate limited. */
        boolean takeExempt(long nowMillis, String text, String timestamp) {
            if (exempt > 0 && nowMillis < deadline && allowance.take(cost(text, timestamp), nowMillis)) {
                exempt--;
                return true;
            }
            return false;
        }

        private int cost(String text, String timestamp) {
            return ReplayBudget.cost(text, timestamp) + lineBytes;
        }
    }
}
