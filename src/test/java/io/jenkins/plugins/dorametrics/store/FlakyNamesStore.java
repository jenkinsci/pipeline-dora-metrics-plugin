package io.jenkins.plugins.dorametrics.store;

import java.nio.file.Path;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A store on a database file of its own whose job name reads can be made to fail for real.
 * While they fail, the JDBC driver is not registered for the read, so opening the connection
 * throws an SQLException inside the store's own read, as on a lost file handle, and the read
 * throws {@link StoreUnavailableException}.
 */
public final class FlakyNamesStore extends MetricsStore {

    private final String url;
    private final AtomicInteger failedNameReads = new AtomicInteger();
    private volatile boolean failNameReads;

    public FlakyNamesStore(Path dir) {
        this("jdbc:sqlite:" + dir.resolve("metrics.db"));
    }

    private FlakyNamesStore(String url) {
        super(url);
        this.url = url;
    }

    /** Whether every job name read from now on fails. */
    public void failNameReads(boolean fail) {
        failNameReads = fail;
    }

    /** How many job name reads have failed so far. */
    public int failedNameReads() {
        return failedNameReads.get();
    }

    @Override
    public List<String> getAllJobNames() {
        if (!failNameReads) {
            return super.getAllJobNames();
        }
        Driver driver;
        try {
            driver = DriverManager.getDriver(url);
            DriverManager.deregisterDriver(driver);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        List<String> names;
        try {
            names = super.getAllJobNames();
        } catch (StoreUnavailableException e) {
            failedNameReads.incrementAndGet();
            throw e;
        } finally {
            try {
                DriverManager.registerDriver(driver);
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("the job name read was meant to fail but returned " + names);
    }
}
