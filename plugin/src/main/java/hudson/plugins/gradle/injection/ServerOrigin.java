package hudson.plugins.gradle.injection;

import okhttp3.HttpUrl;

import javax.annotation.Nullable;
import java.util.Optional;

/**
 * The scheme, host and port of an HTTP(S) URL. Id tokens are only sent to the origin named by their audience.
 */
final class ServerOrigin {

    private ServerOrigin() {
    }

    /**
     * Returns the normalized origin, or empty if the value is not an HTTP(S) URL. The path is ignored.
     */
    static Optional<String> of(@Nullable String url) {
        HttpUrl parsed = url == null ? null : HttpUrl.parse(url);
        if (parsed == null || !parsed.encodedUsername().isEmpty() || !parsed.encodedPassword().isEmpty()) {
            return Optional.empty();
        }
        String origin = new HttpUrl.Builder()
                .scheme(parsed.scheme())
                .host(parsed.host())
                .port(parsed.port())
                .build()
                .toString();
        return Optional.of(origin.substring(0, origin.length() - 1));
    }

    static boolean isSame(@Nullable String url, @Nullable String otherUrl) {
        Optional<String> origin = of(url);
        return origin.isPresent() && origin.equals(of(otherUrl));
    }
}
