package be.enrosed.inbox;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A candidate to review in the mail client. Never dereference a sender-provided URL here. */
final class MailUnsubscribe {
    private MailUnsubscribe() {}

    private static final Pattern ENTRY = Pattern.compile("[ \\t]*<([^\\s<>]+)>[ \\t]*(,|\\z)");
    private static final Pattern DOMAIN = Pattern.compile("(?:[a-z0-9-]{1,63}\\.)+(?:[a-z]{2,63}|xn--[a-z0-9-]{2,59})");
    private static final Pattern PRIVATE = Pattern.compile("\\.(?:localhost|local|internal|lan|home|arpa|onion|invalid|test)$");

    /** One HTTPS destination, optionally alongside a mailto alternative. Ambiguity yields no link. */
    static String fromHeader(String header) {
        if (header == null || header.isBlank() || header.length() > 8192) return null;
        Matcher entries = ENTRY.matcher(header);
        String link = null;
        int position = 0;
        try {
            while (position < header.length()) {
                if (!entries.region(position, header.length()).lookingAt()) return null;
                String value = entries.group(1);
                URI url = new URI(value);
                if (!"mailto".equalsIgnoreCase(url.getScheme())) {
                    if (link != null || !"https".equalsIgnoreCase(url.getScheme()) || url.getHost() == null
                            || url.getRawUserInfo() != null || (url.getPort() != -1 && url.getPort() != 443)
                            || url.getRawAuthority().endsWith(":") || value.length() > 4096) return null;
                    String host = url.getHost().toLowerCase(Locale.ROOT);
                    if (host.length() > 253 || !DOMAIN.matcher(host).matches() || PRIVATE.matcher(host).find()) return null;
                    link = value;
                }
                if (entries.group(2).isEmpty()) return link;
                position = entries.end();
            }
        } catch (URISyntaxException ignored) {
            // Malformed input, including a tokenised URL, must not reach logs.
        }
        return null;
    }
}
