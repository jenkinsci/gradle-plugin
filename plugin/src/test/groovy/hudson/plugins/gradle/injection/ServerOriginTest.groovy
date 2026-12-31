package hudson.plugins.gradle.injection

import spock.lang.Specification

class ServerOriginTest extends Specification {

    def "origin of '#url' is #origin"() {
        expect:
        ServerOrigin.of(url).orElse(null) == origin

        where:
        url                                  || origin
        'https://develocity.example.com'     || 'https://develocity.example.com'
        'https://develocity.example.com/'    || 'https://develocity.example.com'
        'https://develocity.example.com/a?b' || 'https://develocity.example.com'
        'https://develocity.example.com:443' || 'https://develocity.example.com'
        'https://develocity.example.com:444' || 'https://develocity.example.com:444'
        'HTTPS://Develocity.Example.com'     || 'https://develocity.example.com'
        'http://localhost:5086'              || 'http://localhost:5086'
        'http://[::1]:5086'                  || 'http://[::1]:5086'
        'https://user:pw@example.com'        || null
        'https://:pw@example.com'            || null
        'https://exa mple.com'               || null
        'https://'                           || null
        'develocity.example.com'             || null
        'sts.amazonaws.com'                  || null
        'ftp://develocity.example.com'       || null
        ''                                   || null
        null                                 || null
    }

    def "'#url' and '#otherUrl' have the same origin: #same"() {
        expect:
        ServerOrigin.isSame(url, otherUrl) == same
        ServerOrigin.isSame(otherUrl, url) == same

        where:
        url                   | otherUrl                   || same
        'https://example.com' | 'https://example.com:443/' || true
        'https://example.com' | 'http://example.com'       || false
        'https://example.com' | 'https://example.com:8443' || false
        'https://example.com' | 'https://example.com.evil' || false
        'https://example.com' | null                       || false
        null                  | null                       || false
        'invalid'             | 'invalid'                  || false
    }
}
