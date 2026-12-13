package be.enrosed.inbox;

import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.Response;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;

import java.util.List;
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
        System.out.println("Sender preferences and List-Unsubscribe checks passed.");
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
