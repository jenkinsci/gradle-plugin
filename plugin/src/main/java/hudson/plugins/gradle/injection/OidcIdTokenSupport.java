package hudson.plugins.gradle.injection;

import io.jenkins.plugins.oidc_provider.IdTokenStringCredentials;
import org.jenkinsci.plugins.plaincredentials.StringCredentials;

import javax.annotation.CheckForNull;

/**
 * Recognizes the id token credentials of the optional {@code oidc-provider} plugin.
 * <p>
 * This must stay the only class that refers to that plugin's types, so that everything else loads without it.
 */
final class OidcIdTokenSupport {

    private OidcIdTokenSupport() {
    }

    /**
     * Whether reading the secret of this credential creates a new id token.
     */
    static boolean isIdToken(StringCredentials credential) {
        try {
            return credential instanceof IdTokenStringCredentials;
        } catch (LinkageError e) {
            // The oidc-provider plugin is not installed, so this can't be one of its credentials
            return false;
        }
    }

    /**
     * Reads the audience of an id token credential, without creating a token.
     */
    @CheckForNull
    static String getAudience(StringCredentials idTokenCredential) {
        return ((IdTokenStringCredentials) idTokenCredential).getAudience();
    }
}
