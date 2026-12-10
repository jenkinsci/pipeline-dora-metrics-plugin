package io.jenkins.plugins.dorametrics.ui;

import hudson.PluginWrapper;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The MCP Server plugin is an optional dependency: on a controller without it this plugin
 * loads as before, skips the MCP tools quietly and serves its API.
 */
class WithoutMcpServerTest {

    // no inbound agent port, as the pom sets for the other tests: stopping Jenkins wakes that listener by
    // connecting to the wildcard address, which on some hosts blocks until the TCP connect timeout
    @RegisterExtension
    private final RealJenkinsExtension rr = new RealJenkinsExtension().omitPlugins("mcp-server")
            .javaOptions("-Djenkins.model.Jenkins.slaveAgentPort=-1", "-Djenkins.model.Jenkins.slaveAgentPortEnforce=true");

    @Test
    void loadsAndServesTheApiWithoutTheMcpServerPlugin() throws Throwable {
        rr.then(WithoutMcpServerTest::check);
    }

    private static void check(JenkinsRule r) throws Throwable {
        assertNull(r.jenkins.getPluginManager().getPlugin("mcp-server"));
        PluginWrapper dora = r.jenkins.getPluginManager().getPlugin("pipeline-dora-metrics");
        assertNotNull(dora);
        assertTrue(dora.isActive());
        assertTrue(r.jenkins.getPluginManager().getFailedPlugins().isEmpty(),
                () -> "failed plugins: " + r.jenkins.getPluginManager().getFailedPlugins());
        assertThrows(ClassNotFoundException.class,
                () -> dora.classLoader.loadClass("io.jenkins.plugins.mcp.server.McpServerExtension"));

        JSONObject overview = JSONObject.fromObject(r.createWebClient()
                .goTo("dora-api/overview?days=7", "application/json").getWebResponse().getContentAsString());
        assertEquals(7, overview.getInt("period_days"));

        for (LogRecord record : Jenkins.logRecords) {
            if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                String text = record.getLoggerName() + " " + record.getMessage() + " " + record.getThrown();
                assertFalse(text.contains("dorametrics") || text.contains("DoraMcpTools"), text);
            }
        }
    }
}
