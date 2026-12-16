package io.jenkins.plugins.dorametrics.ui;

import io.jenkins.plugins.dorametrics.DoraGlobalConfiguration;
import io.jenkins.plugins.dorametrics.dora.DoraCalculator;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * What the figures of one page or one answer are worked out with: one instant, Production Stage
 * Pattern as the settings held it when the request first asked, and one calculator for each job or
 * for all jobs, so the cards of a page cover the same period, read each count once, and a setting
 * saved while the request reads changes none of its figures. Outside a request each call gets its
 * own.
 */
final class RequestFigures {

    private static final String KEY = RequestFigures.class.getName();

    final long now = System.currentTimeMillis();
    /** Production Stage Pattern when only builds that ran a stage matching it are deployments, or null. */
    final String stagePattern = DoraGlobalConfiguration.stagePatternInUse(DoraGlobalConfiguration.get());
    private final Map<String, DoraCalculator> calculators = new HashMap<>();

    private RequestFigures() {}

    static RequestFigures get() {
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        if (req == null) {
            return new RequestFigures();
        }
        Object kept = req.getAttribute(KEY);
        if (kept instanceof RequestFigures figures) {
            return figures;
        }
        RequestFigures figures = new RequestFigures();
        req.setAttribute(KEY, figures);
        return figures;
    }

    /** The calculator for {@code key}, made once a request and counting deployments with {@link #stagePattern}. */
    DoraCalculator calculator(String key, Supplier<DoraCalculator> make) {
        return calculators.computeIfAbsent(key, k -> make.get().countingStagesOf(stagePattern));
    }
}
