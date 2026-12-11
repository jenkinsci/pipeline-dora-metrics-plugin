package io.jenkins.plugins.dorametrics.export;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The endpoint and region an S3 upload signs for, read from the endpoint setting alone. */
class S3EndpointTest {

    @Test
    void regionsAreReadFromTheCommonEndpointForms() {
        assertEquals("us-east-1", S3ExportConfig.extractRegion("https://s3.amazonaws.com"));
        assertEquals("eu-west-1", S3ExportConfig.extractRegion("https://s3.eu-west-1.amazonaws.com"));
        assertEquals("us-west-2", S3ExportConfig.extractRegion("https://s3.us-west-2.amazonaws.com"));
        assertEquals("eu-west-1", S3ExportConfig.extractRegion("https://s3-eu-west-1.amazonaws.com"));
        assertEquals("eu-west-1", S3ExportConfig.extractRegion("https://s3.dualstack.eu-west-1.amazonaws.com"));
        assertEquals("ap-south-1", S3ExportConfig.extractRegion("https://my-bucket.s3.ap-south-1.amazonaws.com/"));
        assertEquals("us-east-005", S3ExportConfig.extractRegion("https://s3.us-east-005.backblazeb2.com"));
        assertEquals("us-east-005", S3ExportConfig.extractRegion("https://s3.us-east-005.backblazeb2.com/"));
        assertEquals("nyc3", S3ExportConfig.extractRegion("https://nyc3.digitaloceanspaces.com"));
        assertEquals("us-east-1", S3ExportConfig.extractRegion("https://minio.local:9000"));
        assertEquals("us-east-1", S3ExportConfig.extractRegion("http://minio.local:9000"));
        assertEquals("us-east-1", S3ExportConfig.extractRegion(null));
        assertEquals("us-east-1", S3ExportConfig.extractRegion(""));
    }

    @Test
    void anEmptyEndpointMeansAws() {
        assertEquals("https://s3.amazonaws.com", S3ExportConfig.endpointOrDefault(""));
        assertEquals("https://s3.amazonaws.com", S3ExportConfig.endpointOrDefault(null));
        assertEquals("https://s3.eu-west-1.amazonaws.com", S3ExportConfig.endpointOrDefault("https://s3.eu-west-1.amazonaws.com//"));
    }
}
