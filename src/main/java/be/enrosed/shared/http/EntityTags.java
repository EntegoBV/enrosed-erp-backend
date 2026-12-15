package be.enrosed.shared.http;

/** If-None-Match by the weak comparison of RFC 9110 13.1.2: a list of tags, W/ ignored, "*" matches anything. */
public final class EntityTags {
    private EntityTags() {}

    public static boolean matches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank() || etag == null) return false;
        String wanted = opaque(etag);
        for (String part : ifNoneMatch.split(",")) {
            String candidate = part.strip();
            if ("*".equals(candidate) || opaque(candidate).equals(wanted)) return true;
        }
        return false;
    }

    private static String opaque(String tag) {
        String value = tag.strip();
        return value.startsWith("W/") ? value.substring(2) : value;
    }
}
