package io.jenkins.plugins.dorametrics.export;

import hudson.model.Describable;
import hudson.model.Descriptor;
import jenkins.model.Jenkins;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Base class for export storage configurations.
 * Each storage type extends this with its own fields and upload logic.
 * Third-party plugins can add new export types by extending this class.
 */
public abstract class ExportStorageConfig implements Describable<ExportStorageConfig> {

    public abstract String getStorageType();

    public abstract String getCredentialsId();

    /**
     * Upload data to the configured storage backend.
     * Each implementation handles its own credential resolution and upload protocol.
     */
    public abstract void upload(String data, String fileName) throws IOException, InterruptedException;

    /** A snapshot to upload, UTF-8 JSON of a known length. */
    public interface Snapshot {

        /** Its size in bytes. */
        long length();

        /** Its content from the first byte. Each call starts again from there. */
        InputStream open() throws IOException;
    }

    /**
     * Uploads {@code data}. The storage types of this plugin send it as they read it. This
     * default reads it into memory and passes it to {@link #upload(String, String)}, so a type
     * that only implements that one keeps working. Override it to send large snapshots without
     * holding them in memory.
     */
    public void upload(Snapshot data, String fileName) throws IOException, InterruptedException {
        try (InputStream in = data.open()) {
            upload(new String(in.readAllBytes(), StandardCharsets.UTF_8), fileName);
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public Descriptor<ExportStorageConfig> getDescriptor() {
        return Jenkins.get().getDescriptorOrDie(getClass());
    }
}
