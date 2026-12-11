package io.jenkins.plugins.dorametrics.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The link the dashboard gives a job, built from its full name alone. */
class JobUrlTest {

    @Test
    void jobUrlConvertsCorrectly() {
        DoraDashboardAction action = new DoraDashboardAction();
        assertEquals("job/production/job/api-gateway", action.jobUrl("production/api-gateway"));
        assertEquals("job/simple-job", action.jobUrl("simple-job"));
        assertEquals("job/a/job/b/job/c", action.jobUrl("a/b/c"));
        assertEquals("", action.jobUrl(null));
    }

    @Test
    void linksWorkForNamesThatNeedEncoding() {
        DoraDashboardAction dashboard = new DoraDashboardAction();
        assertEquals("job/team/job/feature%252Fx", dashboard.jobUrl("team/feature%2Fx"));
        assertEquals("job/my%20app", dashboard.jobUrl("my app"));
        assertEquals("job/prod/job/api", dashboard.jobUrl("prod/api"));
    }
}
