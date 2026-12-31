package hudson.plugins.gradle.injection

import com.cloudbees.hudson.plugins.folder.Folder
import com.cloudbees.hudson.plugins.folder.properties.FolderCredentialsProvider
import com.cloudbees.plugins.credentials.CredentialsProvider
import com.cloudbees.plugins.credentials.CredentialsScope
import com.cloudbees.plugins.credentials.SystemCredentialsProvider
import com.cloudbees.plugins.credentials.domains.Domain
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl
import groovy.json.JsonSlurper
import hudson.EnvVars
import hudson.Launcher
import hudson.model.AbstractBuild
import hudson.model.BuildListener
import hudson.model.Computer
import hudson.model.EnvironmentContributor
import hudson.model.FreeStyleProject
import hudson.model.Item
import hudson.model.Run
import hudson.model.TaskListener
import hudson.model.User
import hudson.plugins.gradle.BaseJenkinsIntegrationTest
import hudson.plugins.gradle.injection.BuildScanEnvironmentContributor.DevelocityParametersAction
import hudson.util.FormValidation
import hudson.util.Secret
import io.jenkins.plugins.oidc_provider.IdTokenStringCredentials
import io.jenkins.plugins.oidc_provider.config.IdTokenConfiguration
import jenkins.model.Jenkins
import jenkins.model.ModifiableTopLevelItemGroup
import jenkins.security.QueueItemAuthenticatorConfiguration
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition
import org.jenkinsci.plugins.workflow.job.WorkflowJob
import org.jvnet.hudson.test.MockAuthorizationStrategy
import org.jvnet.hudson.test.MockQueueItemAuthenticator
import org.jvnet.hudson.test.TestBuilder
import org.jvnet.hudson.test.TestExtension
import ratpack.groovy.test.embed.GroovyEmbeddedApp
import spock.lang.AutoCleanup

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Uses the real oidc-provider plugin, and a server that answers like Develocity does.
 */
class OidcIdTokenIntegrationTest extends BaseJenkinsIntegrationTest {

    private static final String CREDENTIAL_ID = 'develocity-id-token'
    private static final String SHORT_LIVED_TOKEN = 'the-short-lived-token'

    List<String> receivedTokens = new CopyOnWriteArrayList<>()
    int responseStatus = 200

    @AutoCleanup
    GroovyEmbeddedApp develocity = GroovyEmbeddedApp.of {
        handlers {
            post('api/auth/token') {
                receivedTokens << request.headers.get('Authorization') - 'Bearer '
                response.status(responseStatus)
                response.send(SHORT_LIVED_TOKEN)
            }
        }
    }

    String getServerUrl() {
        develocity.address.toString()
    }

    def cleanup() {
        InterruptingContributor.enabled = false
    }

    def "exchanges an id token for a short-lived token if server URL is #server"() {
        given:
        addIdTokenCredential(serverUrl)
        configure(server == 'set' ? serverUrl : null)
        def job = createJob()

        when:
        def run = j.buildAndAssertSuccess(job)

        then:
        exportedAccessKey(run) == "localhost=$SHORT_LIVED_TOKEN"
        j.assertLogContains("[Develocity] - Using OpenID Connect id token credential '$CREDENTIAL_ID' to authenticate with", run)

        and:
        receivedTokens.size() == 1
        def claims = claims(receivedTokens.first())
        [claims.aud].flatten() == [serverUrl]
        claims.sub == job.absoluteUrl
        claims.build_number == run.number

        and:
        j.assertLogNotContains(receivedTokens.first(), run)
        j.assertLogNotContains(SHORT_LIVED_TOKEN, run)

        where:
        server << ['set', 'blank']
    }

    def "Pipeline steps get the short-lived token and only one id token is created"() {
        given:
        addIdTokenCredential(serverUrl)
        configure(serverUrl)
        def job = j.createProject(WorkflowJob)
        job.definition = new CpsFlowDefinition('''
            node { echo "length: ${env.DEVELOCITY_ACCESS_KEY.length()}" }
            node { echo "again: ${env.GRADLE_ENTERPRISE_ACCESS_KEY.length()}" }
        '''.stripIndent(), false)

        when:
        def run = j.buildAndAssertSuccess(job)

        then:
        def length = "localhost=$SHORT_LIVED_TOKEN".length()
        j.assertLogContains("length: $length", run)
        j.assertLogContains("again: $length", run)
        receivedTokens.size() == 1
    }

    def "does not create an id token if its audience is '#audience' and server URL is set: #server"() {
        given: 'an oidc-provider configuration that fails when creating a token'
        IdTokenConfiguration.get().setBuildClaimTemplates([])
        addIdTokenCredential(audience)
        configure(server ? serverUrl : null)

        when:
        def run = j.buildAndAssertSuccess(createJob())

        then:
        j.assertLogContains(message, run)
        j.assertLogNotContains('Could not create a token', run)
        receivedTokens.empty
        run.getAction(DevelocityParametersAction).is(DevelocityParametersAction.empty())

        where:
        audience                | server || message
        'https://other.example' | true   || "The audience 'https://other.example' of OpenID Connect id token credential '$CREDENTIAL_ID' does not match the Develocity server URL"
        null                    | true   || 'must be the URL of the Develocity server'
        null                    | false  || 'must be the URL of the Develocity server'
        'sts.amazonaws.com'     | false  || 'must be the URL of the Develocity server'
    }

    def "build continues without a token if the id token can't be created"() {
        given:
        IdTokenConfiguration.get().setBuildClaimTemplates([])
        addIdTokenCredential(serverUrl)
        configure(serverUrl)

        when:
        def run = j.buildAndAssertSuccess(createJob())

        then:
        occurrences(run, "Could not create a token from OpenID Connect id token credential '$CREDENTIAL_ID' (SecurityException)") == 1
        receivedTokens.empty
        run.getAction(DevelocityParametersAction).is(DevelocityParametersAction.empty())
    }

    def "build continues without a token if Develocity rejects the #type"() {
        given:
        responseStatus = 401
        if (type == 'id token') {
            addIdTokenCredential(serverUrl)
        } else {
            addSystemCredential(new StringCredentialsImpl(CredentialsScope.GLOBAL, CREDENTIAL_ID, null, Secret.fromString('localhost=key')))
        }
        configure(serverUrl)

        when:
        def run = j.buildAndAssertSuccess(createJob())

        then:
        occurrences(run, "Could not get a short-lived access token from $serverUrl") == 1
        receivedTokens.size() == 1
        run.getAction(DevelocityParametersAction).is(DevelocityParametersAction.empty())

        where:
        type << ['id token', 'access key']
    }

    def "logs once that the credential is #problem"() {
        given:
        if (problem == 'of another type') {
            addSystemCredential(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, CREDENTIAL_ID, null, 'user', 'a-long-password'))
        }
        configure(serverUrl)

        when:
        def run = j.buildAndAssertSuccess(createJob())

        then:
        occurrences(run, "Develocity access key credential '$CREDENTIAL_ID' was not found, or is not a secret text") == 1

        where:
        problem << ['missing', 'of another type']
    }

    def "uses an id token credential of the folder"() {
        given:
        def folder = j.createProject(Folder, 'team')
        CredentialsProvider.lookupStores(folder)
                .find { it.provider instanceof FolderCredentialsProvider }
                .addCredentials(Domain.global(), idTokenCredential(serverUrl))
        configure(serverUrl)

        when:
        def run = j.buildAndAssertSuccess(createJob(folder))

        then:
        exportedAccessKey(run) == "localhost=$SHORT_LIVED_TOKEN"
        claims(receivedTokens.first()).iss.endsWith('/oidc/job/team')

        when: 'a job outside of the folder is built'
        def otherRun = j.buildAndAssertSuccess(createJob())

        then:
        receivedTokens.size() == 1
        j.assertLogContains('was not found', otherRun)
    }

    def "creates the id token for a build that runs as a user who can't view credentials"() {
        given:
        addIdTokenCredential(serverUrl)
        configure(serverUrl)
        def job = createJob()

        and:
        j.jenkins.securityRealm = j.createDummySecurityRealm()
        j.jenkins.authorizationStrategy = new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ, Item.BUILD, Computer.BUILD, CredentialsProvider.USE_ITEM).everywhere().to('dev')
        QueueItemAuthenticatorConfiguration.get().authenticators.add(
                new MockQueueItemAuthenticator().authenticate(job.fullName, User.getById('dev', true).impersonate2()))

        when:
        def run = j.buildAndAssertSuccess(job)

        then:
        j.assertLogContains('Running as dev', run)
        exportedAccessKey(run) == "localhost=$SHORT_LIVED_TOKEN"
    }

    def "stays interrupted if the build is aborted while the id token is created"() {
        given:
        def run = j.buildAndAssertSuccess(createJob())
        addIdTokenCredential(serverUrl)
        configure(serverUrl)
        InterruptingContributor.enabled = true

        when:
        new BuildScanEnvironmentContributor().buildEnvironmentFor(run, new EnvVars(), TaskListener.NULL)

        then:
        thrown(InterruptedException)
        run.getAction(DevelocityParametersAction) == null
    }

    def "validates the audience '#audience' without creating an id token if the server is '#server'"() {
        given: 'an oidc-provider configuration that fails when creating a token'
        IdTokenConfiguration.get().setGlobalClaimTemplates([])
        addIdTokenCredential(audience)

        when:
        def validation = InjectionConfig.get().doCheckAccessKeyCredentialId(CREDENTIAL_ID, server)

        then:
        validation.kind == (message ? FormValidation.Kind.ERROR : FormValidation.Kind.OK)
        message == null || validation.message.contains(message)

        where:
        audience                | server                  || message
        'https://dv.example'    | 'https://dv.example/'   || null
        'https://dv.example'    | ''                      || null
        'https://dv.example'    | null                    || null
        'https://other.example' | 'https://dv.example'    || 'does not match the Develocity server URL'
        null                    | 'https://dv.example'    || 'must be the URL of the Develocity server'
        'sts.amazonaws.com'     | null                    || 'must be the URL of the Develocity server'
    }

    def "configuration page validates the audience against the server URL in the form"() {
        given:
        addIdTokenCredential('https://other.example')
        configure('https://dv.example')
        def webClient = j.createWebClient()

        when:
        def page = webClient.goTo('configure')
        webClient.waitForBackgroundJavaScript(10_000)

        then:
        page.asNormalizedText().contains("The audience 'https://other.example' of the id token credential does not match")
    }

    def "only offers credentials that can be used, and the current one"() {
        given:
        addIdTokenCredential(serverUrl)
        addSystemCredential(new StringCredentialsImpl(CredentialsScope.GLOBAL, 'access-key', null, Secret.fromString('localhost=key')))
        addSystemCredential(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, 'password', null, 'user', 'a-long-password'))

        expect:
        InjectionConfig.get().doFillAccessKeyCredentialIdItems(null, current)*.value as Set == expected as Set
        InjectionConfig.get().doFillGradlePluginRepositoryCredentialIdItems(null)*.value.contains('password')

        where:
        current      || expected
        null         || ['', CREDENTIAL_ID, 'access-key']
        ''           || ['', CREDENTIAL_ID, 'access-key']
        'access-key' || ['', CREDENTIAL_ID, 'access-key']
        'password'   || ['', CREDENTIAL_ID, 'access-key', 'password']
    }

    private FreeStyleProject createJob(ModifiableTopLevelItemGroup parent = j.jenkins) {
        def job = parent.createProject(j.jenkins.getDescriptorByType(FreeStyleProject.DescriptorImpl), 'job', false)
        job.buildersList.add(new ReadEnvironmentTwice())
        job
    }

    private void configure(String server) {
        withInjectionConfig {
            it.server = server
            it.accessKeyCredentialId = CREDENTIAL_ID
        }
    }

    private static IdTokenStringCredentials idTokenCredential(String audience) {
        def credential = new IdTokenStringCredentials(CredentialsScope.GLOBAL, CREDENTIAL_ID, null)
        credential.audience = audience
        credential
    }

    private static void addIdTokenCredential(String audience) {
        addSystemCredential(idTokenCredential(audience))
    }

    private static void addSystemCredential(credential) {
        SystemCredentialsProvider.getInstance().getCredentials().add(credential)
        SystemCredentialsProvider.getInstance().save()
    }

    private static String exportedAccessKey(Run<?, ?> run) {
        def parameters = run.getAction(DevelocityParametersAction).allParameters
        def values = ['DEVELOCITY_ACCESS_KEY', 'GRADLE_ENTERPRISE_ACCESS_KEY'].collect { name ->
            parameters.find { it.name == name }.value.plainText
        }.unique()
        assert values.size() == 1
        values.first()
    }

    private static int occurrences(Run<?, ?> run, String message) {
        run.getLog(1000).count { it.contains(message) }
    }

    private static Map claims(String idToken) {
        new JsonSlurper().parse(Base64.urlDecoder.decode(idToken.split('\\.')[1])) as Map
    }

    static class ReadEnvironmentTwice extends TestBuilder {

        @Override
        boolean perform(AbstractBuild<?, ?> build, Launcher launcher, BuildListener listener) {
            2.times { build.getEnvironment(listener) }
            true
        }
    }

    /**
     * Interrupts oidc-provider while it reads the build environment, but not the build itself.
     */
    @TestExtension
    static class InterruptingContributor extends EnvironmentContributor {

        static volatile boolean enabled

        @Override
        void buildEnvironmentFor(Run run, EnvVars envs, TaskListener listener) throws InterruptedException {
            if (enabled) {
                throw new InterruptedException()
            }
        }
    }
}
