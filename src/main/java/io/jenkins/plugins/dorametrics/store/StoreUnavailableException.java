package io.jenkins.plugins.dorametrics.store;

/**
 * A read of the metrics database failed, so there is no answer rather than an empty one. The
 * message is safe for anyone who can read the metrics: it carries no path and no SQLite text.
 * Those are in the cause, which goes to the log and to the administrative monitor only.
 */
public final class StoreUnavailableException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public static final String MESSAGE = "The DORA metrics database cannot be read right now. "
            + "An administrator can see why under Manage Jenkins.";

    public StoreUnavailableException(Throwable cause) {
        super(MESSAGE, cause);
    }

    /**
     * Without the cause, for an answer built from the innermost cause's message, as the MCP Server
     * plugin builds a tool error. The store has already logged the cause.
     */
    public StoreUnavailableException() {
        super(MESSAGE);
    }
}
