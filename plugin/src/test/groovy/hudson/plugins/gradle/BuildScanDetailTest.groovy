package hudson.plugins.gradle

import hudson.model.FreeStyleBuild
import hudson.model.User
import jenkins.model.experimentalflags.UserExperimentalFlagsProperty
import org.htmlunit.html.DomElement
import org.htmlunit.html.HtmlPage
import org.junit.Rule
import org.jvnet.hudson.test.JenkinsRule
import spock.lang.Specification

class BuildScanDetailTest extends Specification {

    @Rule
    public final JenkinsRule j = new JenkinsRule()

    private boolean newBuildPage

    def setup() {
        j.jenkins.securityRealm = j.createDummySecurityRealm()
        User.getById("alice", true)
    }

    def "new build page links a single build scan from the details"() {
        given:
        newBuildPage = true
        def build = buildWithScans("https://scans.gradle.com/s/one")

        when:
        def page = goTo(build)

        then:
        summaryHeadings(page).empty
        def link = detail(page, "https://scans.gradle.com/s/one")
        link != null
        link.textContent.contains("Build scan")
    }

    def "new build page links several build scans to the build scans page"() {
        given:
        newBuildPage = true
        def build = buildWithScans("https://scans.gradle.com/s/one", "https://scans.gradle.com/s/two")

        when:
        def page = goTo(build)

        then:
        summaryHeadings(page).empty
        detail(page, "https://scans.gradle.com/s/one") == null
        def link = detail(page, "/jenkins/${build.url}buildScans")
        link != null
        link.textContent.contains("2 build scans")
    }

    def "new build page shows build agent errors in the details"() {
        given:
        newBuildPage = true
        def build = buildWithScans()
        build.getAction(BuildScanAction).addBuildAgentError(new BuildAgentError(BuildToolType.MAVEN))
        build.save()

        when:
        def page = goTo(build)

        then:
        page.querySelectorAll(".alert-danger").empty
        def link = detail(page, "/jenkins/${build.url}console")
        link != null
        link.textContent.contains("Develocity Maven extension errors")
    }

    def "classic build page keeps the build scans summary"() {
        given:
        def build = buildWithScans("https://scans.gradle.com/s/one")

        when:
        def page = goTo(build)

        then:
        summaryHeadings(page) == ["Build Scans"]
        page.querySelector("a[href='https://scans.gradle.com/s/one']").textContent == "https://scans.gradle.com/s/one"
    }

    private FreeStyleBuild buildWithScans(String... scanUrls) {
        def build = j.buildAndAssertSuccess(j.createFreeStyleProject())
        def action = new BuildScanAction()
        scanUrls.each { action.addScanUrl(it) }
        build.addAction(action)
        build.save()
        return build
    }

    private HtmlPage goTo(FreeStyleBuild build) {
        User.getById("alice", false).addProperty(
            new UserExperimentalFlagsProperty(["new-build-page.flag": newBuildPage.toString()]))
        def wc = j.createWebClient().withJavaScriptEnabled(false).login("alice")
        return wc.goTo(build.url)
    }

    /**
     * A link in the details of the build page, whose class differs between core versions.
     */
    private static DomElement detail(HtmlPage page, String href) {
        return page.querySelector("a[class*='details__item'][href='${href}']") as DomElement
    }

    private static List<String> summaryHeadings(HtmlPage page) {
        return page.querySelectorAll("h2").collect { it.textContent.trim() }.findAll { it == "Build Scans" }
    }
}
