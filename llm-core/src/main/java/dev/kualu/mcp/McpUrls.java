package dev.kualu.mcp;

import java.net.URI;
import java.util.Locale;

/** URL rules for remote (HTTP) MCP servers. */
public final class McpUrls {

    private McpUrls() {
    }

    /**
     * Remote servers must use HTTPS so credentials never cross the network in
     * plaintext; loopback is the single exception (local development). Public so
     * config layers can reject a bad URL at save time, not just at connect time.
     */
    public static String requireTrustedUrl(String url) {
        URI uri = URI.create(url);
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if ("https".equals(scheme)) {
            return url;
        }
        if ("http".equals(scheme) && isLoopback(uri.getHost())) {
            return url;
        }
        throw new IllegalArgumentException("mcp url must be https (loopback excepted): " + url);
    }

    private static boolean isLoopback(String host) {
        if (host == null) {
            return false;
        }
        String normalized = host.toLowerCase(Locale.ROOT);
        return normalized.equals("localhost") || normalized.equals("127.0.0.1") || normalized.equals("::1")
                || normalized.equals("[::1]");
    }
}
