package mcp.server.zap.core.exception;

/** A definitive refusal before any start request. Retrying cannot change the recorded destination. */
public final class QueueRoutingException extends IllegalStateException {
    public static final String PREFIX = "Queue routing refused. ";

    public QueueRoutingException(String reason) {
        super(PREFIX + reason + " No start request was sent.");
    }
}
