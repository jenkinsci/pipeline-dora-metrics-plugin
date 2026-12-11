package io.jenkins.plugins.dorametrics;

import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.platform.commons.support.AnnotationSupport;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsExtension;
import org.kohsuke.stapler.MetaClass;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.AnnotatedElement;
import java.util.Arrays;
import java.util.stream.Stream;

/**
 * Lets Stapler keep compiled views in Jenkins tests, as a running controller does. JenkinsRule's
 * static block turns that cache off, so every page would parse its views again. Jenkins boots
 * when a JenkinsRule parameter is resolved, which can be after this callback, so JenkinsRule is
 * initialised here first. Only tests that run the Jenkins extension are touched, so plain unit
 * tests never load JenkinsRule.
 */
public class ViewCacheOn implements BeforeEachCallback {

    @Override
    public void beforeEach(ExtensionContext context) throws IllegalAccessException {
        if (runsJenkins(context)) {
            MethodHandles.lookup().ensureInitialized(JenkinsRule.class);
            MetaClass.NO_CACHE = false;
        }
    }

    /** Found the way JUnit registers it: on the method or the class, through annotations and superclasses. */
    static boolean runsJenkins(ExtensionContext context) {
        return Stream.<AnnotatedElement>concat(context.getTestMethod().stream(), Stream.of(context.getRequiredTestClass()))
                .flatMap(element -> AnnotationSupport.findRepeatableAnnotations(element, ExtendWith.class).stream())
                .anyMatch(extendWith -> Arrays.asList(extendWith.value()).contains(JenkinsExtension.class));
    }
}
