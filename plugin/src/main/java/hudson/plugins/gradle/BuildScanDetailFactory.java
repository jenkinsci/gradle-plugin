package hudson.plugins.gradle;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Run;
import jenkins.model.details.Detail;
import jenkins.model.details.DetailFactory;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;

import java.util.ArrayList;
import java.util.List;

/**
 * Shows the build scans of a run, and any Develocity build agent errors, in the details of the build page.
 */
@Extension
public class BuildScanDetailFactory extends DetailFactory<Run> {

    private static final String BUILD_SCAN_ICON = "/plugin/gradle/images/svgs/gradle-build-scan.svg";

    @Override
    public Class<Run> type() {
        return Run.class;
    }

    @NonNull
    @Override
    public List<? extends Detail> createFor(@NonNull Run target) {
        BuildScanAction action = target.getAction(BuildScanAction.class);
        if (action == null) {
            return List.of();
        }
        List<Detail> details = new ArrayList<>();
        List<String> scanUrls = action.getScanUrls();
        if (scanUrls.size() == 1) {
            details.add(new LinkDetail(target, BUILD_SCAN_ICON, Messages.BuildScanDetail_One(), scanUrls.get(0)));
        } else if (scanUrls.size() > 1) {
            details.add(new LinkDetail(target, BUILD_SCAN_ICON, Messages.BuildScanDetail_Many(scanUrls.size()),
                runUrl(target) + action.getUrlName()));
        }
        if (action.getHasMavenErrors()) {
            details.add(new LinkDetail(target, "symbol-status-red", Messages.BuildScanDetail_MavenErrors(),
                runUrl(target) + "console"));
        }
        if (action.getHasGradleErrors()) {
            details.add(new LinkDetail(target, "symbol-status-red", Messages.BuildScanDetail_GradleErrors(),
                runUrl(target) + "console"));
        }
        return details;
    }

    private static String runUrl(Run<?, ?> run) {
        StaplerRequest2 request = Stapler.getCurrentRequest2();
        String contextPath = request != null ? request.getContextPath() : "";
        return contextPath + "/" + run.getUrl();
    }

    static final class LinkDetail extends Detail {
        private final String icon;
        private final String displayName;
        private final String link;

        LinkDetail(Run<?, ?> run, String icon, String displayName, String link) {
            super(run);
            this.icon = icon;
            this.displayName = displayName;
            this.link = link;
        }

        @Override
        public String getIconClassName() {
            return icon;
        }

        @Override
        public String getDisplayName() {
            return displayName;
        }

        @Override
        public String getLink() {
            return link;
        }
    }
}
