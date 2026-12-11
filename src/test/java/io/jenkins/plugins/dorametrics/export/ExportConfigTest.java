package io.jenkins.plugins.dorametrics.export;

import hudson.model.Descriptor;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class ExportConfigTest {

    private JenkinsRule j;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        j = rule;
    }

    @Test
    void s3DescriptorRegistered() {
        Descriptor<?> d = Jenkins.get().getDescriptor(S3ExportConfig.class);
        assertNotNull(d, "S3ExportConfig descriptor should be registered");
        assertEquals("S3-Compatible (AWS S3, Backblaze B2, MinIO)", d.getDisplayName());
    }

    @Test
    void httpDescriptorRegistered() {
        Descriptor<?> d = Jenkins.get().getDescriptor(HttpExportConfig.class);
        assertNotNull(d, "HttpExportConfig descriptor should be registered");
        assertEquals("HTTP Endpoint", d.getDisplayName());
    }

    @Test
    void s3FillCredentialsReturnsNonNull() {
        S3ExportConfig.DescriptorImpl d = (S3ExportConfig.DescriptorImpl)
                Jenkins.get().getDescriptor(S3ExportConfig.class);
        assertNotNull(d);

        ListBoxModel items = d.doFillCredentialsIdItems("");
        assertNotNull(items, "Credentials list should not be null");
        // Should have at least the empty value option
        assertFalse(items.isEmpty(), "Should include empty value option");
        assertEquals("", items.get(0).value, "First option should be empty value");
    }

    @Test
    void httpFillCredentialsReturnsNonNull() {
        HttpExportConfig.DescriptorImpl d = (HttpExportConfig.DescriptorImpl)
                Jenkins.get().getDescriptor(HttpExportConfig.class);
        assertNotNull(d);

        ListBoxModel items = d.doFillCredentialsIdItems("");
        assertNotNull(items, "Credentials list should not be null");
        assertFalse(items.isEmpty(), "Should include empty value option");
        assertEquals("", items.get(0).value, "First option should be empty value");
    }

    @Test
    void s3ConfigFieldsWork() {
        S3ExportConfig config = new S3ExportConfig();
        config.setEndpoint("https://s3.us-east-005.backblazeb2.com");
        config.setBucket("my-bucket");
        config.setCredentialsId("my-creds");

        assertEquals("https://s3.us-east-005.backblazeb2.com", config.getEndpoint());
        assertEquals("my-bucket", config.getBucket());
        assertEquals("my-creds", config.getCredentialsId());
        assertEquals("S3", config.getStorageType());
    }

    @Test
    void httpConfigFieldsWork() {
        HttpExportConfig config = new HttpExportConfig();
        config.setUrl("https://example.com/webhook");
        config.setCredentialsId("http-creds");

        assertEquals("https://example.com/webhook", config.getUrl());
        assertEquals("http-creds", config.getCredentialsId());
        assertEquals("HTTP", config.getStorageType());
    }

    /** The Storage Type dropdown on the settings page offers the types in this list. */
    @Test
    void bothStorageTypesAreOfferedInTheSettings() {
        S3ExportConfig s3 = new S3ExportConfig();
        HttpExportConfig http = new HttpExportConfig();
        assertInstanceOf(ExportStorageConfig.class, s3, "S3 config should be an ExportStorageConfig");
        assertInstanceOf(ExportStorageConfig.class, http, "HTTP config should be an ExportStorageConfig");

        List<Descriptor<ExportStorageConfig>> offered = DoraGlobalConfiguration.get().getExportStorageDescriptors();
        assertEquals(Set.of(S3ExportConfig.class, HttpExportConfig.class),
                offered.stream().map(d -> d.clazz).collect(Collectors.toSet()), "storage types offered");
        assertEquals(2, offered.size(), "each type offered once");
        assertTrue(offered.contains(s3.getDescriptor()), "a saved S3 setting finds its type in the list");
        assertTrue(offered.contains(http.getDescriptor()), "a saved HTTP setting finds its type in the list");
    }
}
