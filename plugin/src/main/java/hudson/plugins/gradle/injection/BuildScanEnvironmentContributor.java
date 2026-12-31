package hudson.plugins.gradle.injection;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import hudson.EnvVars;
import hudson.Extension;
import hudson.model.EnvironmentContributor;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.PasswordParameterValue;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.plugins.gradle.DevelocityLogger;
import hudson.plugins.gradle.injection.DevelocityAccessCredentials.HostnameAccessKey;
import hudson.plugins.gradle.injection.token.ShortLivedTokenClient;
import hudson.plugins.gradle.injection.token.ShortLivedTokenClientFactory;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.Secret;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Extension
public class BuildScanEnvironmentContributor extends EnvironmentContributor {

    private static final Logger LOGGER = LoggerFactory.getLogger(BuildScanEnvironmentContributor.class);

    private final ShortLivedTokenClientFactory shortLivedTokenClientFactory;

    public BuildScanEnvironmentContributor() {
        this.shortLivedTokenClientFactory = new ShortLivedTokenClientFactory();
    }

    // required for testing
    public BuildScanEnvironmentContributor(ShortLivedTokenClientFactory shortLivedTokenClientFactory) {
        this.shortLivedTokenClientFactory = shortLivedTokenClientFactory;
    }

    @Override
    public void buildEnvironmentFor(@Nonnull Run run, @Nonnull EnvVars envs, @Nonnull TaskListener listener) throws InterruptedException {
        if (alreadyExecuted(run)) {
            return;
        }

        String accessKeyCredentialId = InjectionConfig.get().getAccessKeyCredentialId();
        String gradlePluginRepositoryCredentialId = InjectionConfig.get().getGradlePluginRepositoryCredentialId();

        Secret secretPassword = Optional.ofNullable(gradlePluginRepositoryCredentialId)
                .map(it -> CredentialsProvider.findCredentialById(it, StandardUsernamePasswordCredentials.class, run))
                .map(StandardUsernamePasswordCredentials::getPassword)
                .orElse(null);

        if (accessKeyCredentialId == null && secretPassword == null) {
            return;
        }
        DevelocityLogger logger = new DevelocityLogger(listener);

        Secret shortLivedToken = accessKeyCredentialId == null ? null : getShortLivedToken(accessKeyCredentialId, run, logger);

        // Added even if there is no token, so that a failure is neither retried nor logged each time the environment is built
        run.addAction(DevelocityParametersAction.of(logger, shortLivedToken, secretPassword));
    }

    private @Nullable Secret getShortLivedToken(String credentialId, Run<?, ?> run, DevelocityLogger logger) throws InterruptedException {
        StringCredentials credential = CredentialsProvider.findCredentialById(credentialId, StringCredentials.class, run);
        if (credential == null) {
            logger.error("Develocity access key credential '" + credentialId
                    + "' was not found, or is not a secret text or OpenID Connect id token credential");
            return null;
        }
        return OidcIdTokenSupport.isIdToken(credential)
                ? exchangeIdToken(credential, logger)
                : exchangeAccessKeys(credential.getSecret(), logger);
    }

    private @Nullable Secret exchangeIdToken(StringCredentials credential, DevelocityLogger logger) throws InterruptedException {
        String audience = OidcIdTokenSupport.getAudience(credential);
        String audienceOrigin = ServerOrigin.of(audience).orElse(null);
        String description = "OpenID Connect id token credential '" + credential.getId() + "'";
        if (audienceOrigin == null) {
            logger.error("The audience of " + description + " must be the URL of the Develocity server, but is '"
                    + Objects.toString(audience, "") + "'");
            return null;
        }

        String serverUrl = InjectionConfig.get().getServer();
        if (serverUrl == null) {
            serverUrl = audienceOrigin;
        } else if (!ServerOrigin.isSame(audience, serverUrl)) {
            // Whoever receives the token can use it at the server named by its audience, so don't even create it
            logger.error("The audience '" + audience + "' of " + description
                    + " does not match the Develocity server URL '" + serverUrl + "'");
            return null;
        }

        String idToken = createIdToken(credential, description, logger);
        if (idToken == null) {
            return null;
        }

        logger.info("Using " + description + " to authenticate with " + serverUrl);
        ShortLivedTokenClient tokenClient = shortLivedTokenClientFactory.create(InjectionConfig.get().isAllowUntrusted());
        return requestShortLivedToken(tokenClient, serverUrl, HostnameAccessKey.of(getHostnameFromServerUrl(serverUrl), idToken), logger)
                .map(it -> Secret.fromString(it.getRaw()))
                .orElse(null);
    }

    private static @Nullable String createIdToken(StringCredentials credential, String description, DevelocityLogger logger) throws InterruptedException {
        // Finding the issuer reads the credentials store, which the user running the build may not be allowed to do.
        // Whether the build may use this credential was already checked when looking it up.
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            return credential.getSecret().getPlainText();
        } catch (RuntimeException e) {
            // The oidc-provider plugin wraps the interruption of a build that is being aborted
            if (ExceptionUtils.indexOfType(e, InterruptedException.class) >= 0) {
                throw (InterruptedException) new InterruptedException("Interrupted while creating an id token").initCause(e);
            }
            // The message can contain values from the build environment, so keep it out of the build log
            LOGGER.debug("Could not create an id token from {}", description, e);
            logger.error("Could not create a token from " + description + " (" + e.getClass().getSimpleName()
                    + "). Check its issuer and the OpenID Connect claim templates in the Jenkins security configuration");
            return null;
        }
    }

    private static Optional<HostnameAccessKey> requestShortLivedToken(ShortLivedTokenClient tokenClient, String serverUrl, HostnameAccessKey key, DevelocityLogger logger) {
        Optional<HostnameAccessKey> token = tokenClient.get(serverUrl, key, InjectionConfig.get().getShortLivedTokenExpiry());
        if (!token.isPresent()) {
            logger.error("Could not get a short-lived access token from " + serverUrl + ". See the Jenkins system log for details");
        }
        return token;
    }

    private @Nullable Secret exchangeAccessKeys(@Nullable Secret secretKey, DevelocityLogger logger) {
        if (secretKey == null) {
            return null;
        }
        if (!DevelocityAccessCredentials.isValid(secretKey.getPlainText())) {
            logger.error("Develocity access key format is not valid");
            return null;
        }
        DevelocityAccessCredentials allKeys = DevelocityAccessCredentials.parse(secretKey.getPlainText());
        if (allKeys.isEmpty()) {
            return null;
        }
        String serverUrl = InjectionConfig.get().getServer();
        ShortLivedTokenClient tokenClient = shortLivedTokenClientFactory.create(InjectionConfig.get().isAllowUntrusted());

        // If we know the URL or there's only one access key configured corresponding to the right URL
        if (InjectionConfig.get().isEnforceUrl() || allKeys.isSingleKey()) {
            String hostname = getHostnameFromServerUrl(serverUrl);
            if (hostname == null) {
                logger.error("Could not extract hostname from Develocity server URL");
                return null;
            }
            return allKeys.find(hostname)
                    .flatMap(k -> requestShortLivedToken(tokenClient, serverUrl, k, logger))
                    .map(k -> Secret.fromString(k.getRaw()))
                    .orElse(null);
        }

        // We're not sure exactly which DV URL will be effectively used so as best effort:
        // let's translate all access keys to short-lived tokens
        List<HostnameAccessKey> shortLivedTokens = allKeys.stream()
                .map(k -> requestShortLivedToken(tokenClient, "https://" + k.getHostname(), k, logger))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .collect(Collectors.toList());

        return shortLivedTokens.isEmpty() ? null : Secret.fromString(DevelocityAccessCredentials.of(shortLivedTokens).getRaw());
    }

    private String getHostnameFromServerUrl(String serverUrl) {
        try {
            return new URL(serverUrl).getHost();
        } catch (MalformedURLException e) {
            return null;
        }
    }

    private static boolean alreadyExecuted(@Nonnull Run run) {
        return run.getAction(DevelocityParametersAction.class) != null;
    }

    public static class DevelocityParametersAction extends ParametersAction {

        private static final String GRADLE_ENTERPRISE_ACCESS_KEY = "GRADLE_ENTERPRISE_ACCESS_KEY";
        private static final String DEVELOCITY_ACCESS_KEY = "DEVELOCITY_ACCESS_KEY";
        private static final String GRADLE_PLUGIN_REPOSITORY_PASSWORD = InitScriptVariables.GRADLE_PLUGIN_REPOSITORY_PASSWORD.getEnvVar();

        private static final DevelocityParametersAction EMPTY = new DevelocityParametersAction();

        DevelocityParametersAction(List<ParameterValue> parameters, Collection<String> additionalSafeParameters) {
            super(parameters, additionalSafeParameters);
        }

        DevelocityParametersAction() {
            super(Collections.emptyList());
        }

        static DevelocityParametersAction empty() {
            return EMPTY;
        }

        private static DevelocityParametersAction of(DevelocityLogger logger, @Nullable Secret shortLivedToken, @Nullable Secret repoPassword) {
            List<ParameterValue> values = new ArrayList<>();
            if (shortLivedToken != null) {
                values.add(new PasswordParameterValue(GRADLE_ENTERPRISE_ACCESS_KEY, shortLivedToken.getPlainText()));
                values.add(new PasswordParameterValue(DEVELOCITY_ACCESS_KEY, shortLivedToken.getPlainText()));
            }
            if (repoPassword != null) {
                values.add(new PasswordParameterValue(GRADLE_PLUGIN_REPOSITORY_PASSWORD, repoPassword.getPlainText()));
            }
            if (values.isEmpty()) {
                return DevelocityParametersAction.empty();
            }
            return new DevelocityParametersAction(
                    values,
                    Stream.of(GRADLE_ENTERPRISE_ACCESS_KEY, DEVELOCITY_ACCESS_KEY, GRADLE_PLUGIN_REPOSITORY_PASSWORD).collect(Collectors.toSet())
            );
        }
    }
}
