package dev.bethge.shipir.streaming;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

/** Bound from {@code shipir.streaming.exec.*}: interactive console limits. */
@ConfigurationProperties("shipir.streaming.exec")
public record ExecProperties(
        /** A console without any input (keystroke or resize) for this long is closed. */
        @DefaultValue("15m") Duration idleTimeout,
        /** Open consoles per user. */
        @DefaultValue("3") int maxSessionsPerUser,
        /** Output kept for a client that has not subscribed yet; the oldest bytes are dropped first. */
        @DefaultValue("262144") int maxBufferBytes,
        /** Largest accepted input frame. */
        @DefaultValue("65536") int maxInputBytes,
        /** How often idle and abandoned consoles are looked for. */
        @DefaultValue("10s") Duration sweepInterval,
        /** Lets OPERATORs with an OPERATE grant (host or owning deployment) open consoles; ADMINs always may. */
        @DefaultValue("false") boolean operatorEnabled,
        /**
         * Output of one console that may be on its way to the client (encoded bytes not yet written to the socket).
         * At the limit the container's terminal is not read any further until the client takes more.
         */
        @DefaultValue("1048576") int maxPendingBytes) {

    /** Room for the STOMP command and headers of an input frame (the body is sent as raw bytes). */
    private static final int FRAME_HEADER_BYTES = 1024;

    /** Largest WebSocket message that carries an input frame: what the socket buffers must be able to take. */
    public int maxFrameBytes() {
        return Math.addExact(maxInputBytes, FRAME_HEADER_BYTES);
    }
}
