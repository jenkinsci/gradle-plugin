package hudson.plugins.gradle.injection

import com.cloudbees.plugins.credentials.CredentialsScope
import hudson.util.Secret
import org.jenkinsci.plugins.plaincredentials.StringCredentials
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl
import spock.lang.Specification

class OidcIdTokenSupportTest extends Specification {

    def "does not recognize any credential as an id token if oidc-provider is not installed"() {
        given:
        def withoutOidcProvider = new WithoutOidcProviderClassLoader(getClass().classLoader)
        def isIdToken = withoutOidcProvider.loadClass(OidcIdTokenSupport.name).getDeclaredMethod('isIdToken', StringCredentials)
        isIdToken.accessible = true
        def credential = new StringCredentialsImpl(CredentialsScope.GLOBAL, 'id', null, Secret.fromString('secret'))

        when:
        withoutOidcProvider.loadClass('io.jenkins.plugins.oidc_provider.IdTokenStringCredentials')

        then:
        thrown(ClassNotFoundException)

        expect:
        isIdToken.declaringClass.classLoader.is(withoutOidcProvider)
        isIdToken.invoke(null, credential) == false
        isIdToken.invoke(null, credential) == false
    }

    def "only one class refers to oidc-provider"() {
        given:
        def classes = new File(OidcIdTokenSupport.protectionDomain.codeSource.location.toURI())

        when:
        def references = []
        classes.eachFileRecurse {
            if (it.name.endsWith('.class') && it.getText('ISO-8859-1').contains('io/jenkins/plugins/oidc_provider')) {
                references << it.name
            }
        }

        then:
        references == ['OidcIdTokenSupport.class']
    }

    /**
     * Loads this plugin's class itself, so that its references are resolved without the oidc-provider plugin.
     */
    static class WithoutOidcProviderClassLoader extends ClassLoader {

        WithoutOidcProviderClassLoader(ClassLoader parent) {
            super(parent)
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.startsWith('io.jenkins.plugins.oidc_provider.')) {
                throw new ClassNotFoundException(name)
            }
            if (name == OidcIdTokenSupport.name) {
                def loaded = findLoadedClass(name)
                if (loaded != null) {
                    return loaded
                }
                def bytes = parent.getResourceAsStream(name.replace('.', '/') + '.class').bytes
                return defineClass(name, bytes, 0, bytes.length)
            }
            return super.loadClass(name, resolve)
        }
    }
}
