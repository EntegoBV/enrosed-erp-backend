package be.enrosed.inbox;

import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;

/**
 * Standalone JDK 25 check using only an in-memory H2 database and synthetic messages.
 * mvn test-compile dependency:build-classpath -Dmdep.outputFile=target/test.cp
 * java -cp "target/classes:target/test-classes:$(cat target/test.cp)" be.enrosed.inbox.InboxSenderCheck
 */
public final class InboxSenderCheck {
    public static void main(String[] args) throws Exception {
        String link = "https://news.example.org/unsubscribe?t=abc%2B1";
        equal(link, MailUnsubscribe.fromHeader("<" + link + ">"));
        equal(link, MailUnsubscribe.fromHeader("<mailto:leave@example.org>, <" + link + ">"));
        equal(link, MailUnsubscribe.fromHeader("<" + link + ">, <mailto:leave@example.org>"));
        equal(null, MailUnsubscribe.fromHeader(null));
        for (String invalid : List.of("", "ambiguous", link, "<" + link + ">,", "<" + link + "> junk",
                "<" + link + ">, <https://other.example.org/>", "<mailto:leave@example.org>",
                "<http://news.example.org/>", "<https://me:password@news.example.org/>",
                "<https://127.0.0.1/>", "<https://localhost/>", "<https://device.local/>",
                "<https://news.example.org:8080/>", "<https://news.example.org/>\r\nBcc: other@example.org")) {
            equal(null, MailUnsubscribe.fromHeader(invalid));
        }

        Configuration config = new Configuration()
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:senders")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop")
                .addAnnotatedClass(InboxSettingEntity.class);
        // Quarkus enhances the production entities at build time. Plain Hibernate in this check needs no proxies.
        config.getStandardServiceRegistryBuilder().addService(org.hibernate.bytecode.spi.BytecodeProvider.class,
                new org.hibernate.bytecode.internal.none.BytecodeProviderImpl());
        try (SessionFactory db = config.buildSessionFactory()) {
            String first = "a".repeat(90) + "1";
            String second = "a".repeat(90) + "2";
            equal(Map.of(), categories(db, first, null, null));
            equal(Map.of("contact-1", "esta", "supplier-2", "esta"), categories(db, first, List.of("contact-1", "supplier-2"), "esta"));
            equal(Map.of(), categories(db, second, null, null));
            equal(Map.of("supplier-2", "esta"), categories(db, first, List.of("contact-1"), "auto"));
            equal(Map.of("supplier-2", "payments"), categories(db, first, List.of("supplier-2", "supplier-2"), "payments"));
            for (String invalid : List.of("invalid", "e-abc\tother", "contact-7\ncontact-3", "e-")) {
                try {
                    categories(db, first, List.of("contact-1", invalid), "sales");
                    throw new AssertionError("Invalid chat accepted");
                } catch (BadRequestException expected) { /* atomic rejection */ }
            }
            equal(Map.of("supplier-2", "payments"), categories(db, first, null, null));
            try {
                categories(db, first, List.of("contact-1"), "unknown");
                throw new AssertionError("Invalid category accepted");
            } catch (BadRequestException expected) { /* expected */ }
            try (var devices = Executors.newFixedThreadPool(2)) {
                var a = devices.submit(() -> categories(db, second, List.of("e-news@example.org"), "other"));
                var b = devices.submit(() -> categories(db, second, List.of("supplier-2"), "tica"));
                a.get();
                b.get();
            }
            equal(Map.of("supplier-2", "tica", "e-news@example.org", "other"), categories(db, second, null, null));
            String sender = "news+sale@example.org";
            equal(List.of(), call(db, first, null, null));
            equal(List.of(sender), call(db, first, " News+Sale@Example.ORG ", true));
            equal(List.of(sender), call(db, first, sender, true));
            equal(List.of(sender), call(db, first, null, null));
            equal(List.of(), call(db, second, null, null));
            equal(List.of("a@example.org", sender), call(db, first, "a@example.org", true));
            equal(List.of(sender), call(db, first, "a@example.org", false));
            equal(List.of(), call(db, first, sender, false));
            equal(List.of(), call(db, first, sender, false));
            try (var devices = Executors.newFixedThreadPool(2)) {
                var a = devices.submit(() -> call(db, second, "a@example.org", true));
                var b = devices.submit(() -> call(db, second, "b@example.org", true));
                a.get();
                b.get();
            }
            equal(List.of("a@example.org", "b@example.org"), call(db, second, null, null));
            try {
                call(db, first, sender, null);
                throw new AssertionError("Missing hidden flag accepted");
            } catch (BadRequestException expected) { /* expected */ }
            for (String invalid : List.of("", "bad", "*@example.org", "A <a@example.org>", "a@example.org,b@example.org",
                    "a@example.org\nb@example.org", "a".repeat(256) + "@example.org", "a@localhost")) {
                try {
                    call(db, first, invalid, true);
                    throw new AssertionError("Invalid address accepted");
                } catch (BadRequestException expected) { /* expected */ }
            }
            equal(List.of(), call(db, first, null, null));
        }
        System.out.println("Personal categories, sender preferences and List-Unsubscribe checks passed.");
    }

    private static Map<String,String> categories(SessionFactory db, String user, List<String> keys, String label) {
        return db.fromTransaction(session -> {
            ChatCategoryResource resource = new ChatCategoryResource();
            resource.em = session;
            resource.inbox = new InboxService() {
                @Override String me() { return user; }
            };
            try (Response response = keys == null ? resource.get() : resource.change(new ChatCategoryResource.Input(keys, label))) {
                equal("no-store", response.getHeaderString("Cache-Control"));
                return ((ChatCategoryResource.Categories) response.getEntity()).categories();
            }
        });
    }

    private static List<String> call(SessionFactory db, String user, String email, Boolean hidden) {
        return db.fromTransaction(session -> {
            HiddenSendersResource resource = new HiddenSendersResource();
            resource.em = session;
            resource.inbox = new InboxService() {
                @Override String me() { return user; }
            };
            try (Response response = email == null ? resource.get() : resource.change(new HiddenSendersResource.Input(email, hidden))) {
                equal("no-store", response.getHeaderString("Cache-Control"));
                return ((HiddenSendersResource.Senders) response.getEntity()).emails();
            }
        });
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
