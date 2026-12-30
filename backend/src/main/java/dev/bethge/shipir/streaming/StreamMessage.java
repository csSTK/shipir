package dev.bethge.shipir.streaming;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.bethge.shipir.common.stream.RunStatus;

/**
 * JSON frame sent to subscribers of {@code /topic/deployments/{id}}. {@code seq} is strictly increasing per
 * deployment (clients can detect gaps); the last frame has {@code type=STATUS}. A run the server does not know
 * (backend restarted, or finished and evicted) is answered with a single {@code type=UNAVAILABLE} frame, {@code seq} 0.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record StreamMessage(long seq, Type type, String line, RunStatus status) {

    public enum Type { LINE, STATUS, UNAVAILABLE }
}
