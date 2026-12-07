package be.enrosed.inbox;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeUtility;

import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Address headers in and out: lenient parsing of what mail clients write, JSON for the message rows. */
public final class MailAddresses {
    private MailAddresses() {}

    private static final TypeReference<List<Map<String, String>>> LIST = new TypeReference<>() {};

    /** Every address in a header value, lower case, with the decoded display name when there is one. */
    public static List<RemoteMail.Address> parse(String headerValue) {
        List<RemoteMail.Address> result = new ArrayList<>();
        if (headerValue == null || headerValue.isBlank()) return result;
        /* A header longer than this is not an address list anyone wrote; the cap also bounds the fallback below. */
        if (headerValue.length() > 20_000) headerValue = headerValue.substring(0, 20_000);
        try {
            for (InternetAddress address : InternetAddress.parseHeader(headerValue, false)) {
                String email = address.getAddress() == null ? "" : ThreadStore.safe(address.getAddress().strip().toLowerCase(Locale.ROOT));
                if (email.length() > 254) continue;
                if (email.isEmpty() || !email.contains("@")) continue;
                String name = address.getPersonal();
                result.add(new RemoteMail.Address(cleanName(name, email), email));
            }
        } catch (AddressException unreadable) {
            /* A broken header: keep whatever looks like an address in it. */
            for (String email : InboxDirectory.addresses(headerValue.replaceAll("[<>\"]", " "))) {
                result.add(new RemoteMail.Address(null, email));
            }
        }
        return result;
    }

    public static RemoteMail.Address first(String headerValue) {
        List<RemoteMail.Address> all = parse(headerValue);
        return all.isEmpty() ? null : all.get(0);
    }

    /** A typed recipient: one valid address, or null. */
    public static String validRecipient(String typed) {
        if (typed == null || typed.isBlank()) return null;
        try {
            InternetAddress address = new InternetAddress(typed.strip(), true);
            address.validate();
            String email = address.getAddress().strip().toLowerCase(Locale.ROOT);
            return email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$") && email.length() <= 254 ? email : null;
        } catch (AddressException invalid) {
            return null;
        }
    }

    public static String decode(String value) {
        if (value == null) return null;
        if (!value.contains("=?")) return value;
        try {
            return MimeUtility.decodeText(value);
        } catch (UnsupportedEncodingException | RuntimeException undecodable) {
            return value;
        }
    }

    /** getPersonal() already decoded the name, after the list was parsed: it is never decoded a second time. */
    private static String cleanName(String name, String email) {
        if (name == null) return null;
        String cleaned = ThreadStore.safe(name).replaceAll("[\\r\\n\\t]+", " ").strip();
        if (cleaned.length() >= 2 && cleaned.startsWith("'") && cleaned.endsWith("'")) {
            cleaned = cleaned.substring(1, cleaned.length() - 1).strip();
        }
        if (cleaned.isEmpty() || cleaned.equalsIgnoreCase(email)) return null;
        return cleaned.length() > 200 ? cleaned.substring(0, 200) : cleaned;
    }

    public static String toJson(ObjectMapper json, List<RemoteMail.Address> addresses) {
        List<Map<String, String>> rows = new ArrayList<>();
        for (RemoteMail.Address address : addresses) {
            Map<String, String> row = new LinkedHashMap<>();
            row.put("name", address.name());
            row.put("email", address.email());
            rows.add(row);
        }
        try {
            return json.writeValueAsString(rows);
        } catch (Exception impossible) {
            return "[]";
        }
    }

    public static List<RemoteMail.Address> fromJson(ObjectMapper json, String value) {
        List<RemoteMail.Address> result = new ArrayList<>();
        if (value == null || value.isBlank()) return result;
        try {
            for (Map<String, String> row : json.readValue(value, LIST)) {
                if (row.get("email") != null) result.add(new RemoteMail.Address(row.get("name"), row.get("email")));
            }
        } catch (Exception unreadable) {
            /* Rows are written by this class only; an unreadable one reads as empty rather than failing a screen. */
        }
        return result;
    }

    public static List<String> stringList(ObjectMapper json, String value) {
        if (value == null || value.isBlank()) return List.of();
        try {
            return json.readValue(value, new TypeReference<List<String>>() {});
        } catch (Exception unreadable) {
            return List.of();
        }
    }
}
