package be.enrosed.inbox.demo;

import be.enrosed.inbox.InboxDirectory;
import be.enrosed.inbox.InboxMailboxEntity;
import be.enrosed.inbox.InboxThreadEntity;
import be.enrosed.inbox.RemoteMail;
import be.enrosed.inbox.ThreadStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Fills the example mailbox: about fourteen conversations over the last ten days, written as real customers,
 * suppliers and a prospect of the directory would write them, so the grouping per relation shows. Nothing is sent and
 * nothing is fetched; the rows go through the same ThreadStore as Gmail mail.
 */
@ApplicationScoped
public class DemoSeeder {
    public static final String ADDRESS = "voorbeeld@enrosed.test";
    public static final String NAME = "Voorbeeldmailbox";
    private static final ZoneId ZONE = ZoneId.of("Europe/Brussels");

    private final ThreadStore store;
    private final InboxDirectory directory;
    private final EntityManager em;

    public DemoSeeder(ThreadStore store, InboxDirectory directory, EntityManager em) {
        this.store = store;
        this.directory = directory;
        this.em = em;
    }

    private record Person(String name, String email, String language) {}

    /** Runs in the caller's transaction. */
    public InboxMailboxEntity create(String ownerUsername) {
        Instant now = Instant.now();
        InboxMailboxEntity mailbox = new InboxMailboxEntity();
        mailbox.provider = InboxMailboxEntity.DEMO;
        mailbox.email = ADDRESS;
        mailbox.displayName = NAME;
        mailbox.ownerUsername = ownerUsername;
        mailbox.visibility = InboxMailboxEntity.TEAM;
        mailbox.status = InboxMailboxEntity.CONNECTED;
        mailbox.aliases = "[]";
        mailbox.signatureText = "Met vriendelijke groet,\nEnrosed\nwww.enrosed.com";
        mailbox.backfillDone = true;
        mailbox.lastSyncAt = now;
        mailbox.createdAt = now;
        mailbox.updatedAt = now;
        mailbox.persist();
        directory.invalidate();

        Map<Long, String> languages = customerLanguages();
        ThreadStore.Own own = store.own();
        /* A customer whose address is one of ours (a test record) would make an internal thread, not a conversation. */
        List<InboxDirectory.Party> customers = new ArrayList<>(directory.customersWithAddress().stream()
                .filter(party -> !own.contains(party.email())).toList());
        Set<Long> used = new HashSet<>();
        int conversationIndex = 0;
        for (DemoContent.Conversation conversation : DemoContent.conversations()) {
            conversationIndex++;
            Person person = switch (conversation.role()) {
                case "CUSTOMER" -> customer(customers, languages, used, conversation.language(), conversationIndex);
                case "SUPPLIER" -> partyOr(InboxDirectory.SUPPLIER, used, conversation, own);
                case "PROSPECT" -> partyOr(InboxDirectory.PROSPECT, used, conversation, own);
                default -> invented(conversation.role(), conversation.language(), conversationIndex);
            };
            RemoteMail.Thread thread = thread(conversation, person, now, conversationIndex);
            ThreadStore.Stored stored = store.store(mailbox, thread, ThreadStore.Origin.INCREMENTAL);
            InboxThreadEntity row = InboxThreadEntity.findById(stored.threadId());
            if (row == null) continue;
            row.state = conversation.state();
            row.followUpOn = conversation.followUpDays() == null ? null
                    : LocalDate.now(ZONE).plusDays(conversation.followUpDays());
        }
        return mailbox;
    }

    /** One new unread conversation from a customer of the directory, at once. Runs in the caller's transaction. */
    public void newMail(InboxMailboxEntity mailbox) {
        ThreadStore.Own own = store.own();
        List<InboxDirectory.Party> customers = directory.customersWithAddress().stream()
                .filter(party -> !own.contains(party.email())).toList();
        Person person;
        if (customers.isEmpty()) {
            person = invented("CUSTOMER", "NL", ThreadLocalRandom.current().nextInt(100, 999));
        } else {
            InboxDirectory.Party party = customers.get(ThreadLocalRandom.current().nextInt(customers.size()));
            String language = customerLanguages().getOrDefault(party.id(), "EN");
            person = new Person(nameOf(party), party.email(), language);
        }
        String[] mail = DemoContent.newMail(supported(person.language()));
        String text = mail[1].replace("{name}", person.name());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("from", "\"" + person.name().replace("\"", "") + "\" <" + person.email() + ">");
        headers.put("to", "\"" + NAME + "\" <" + mailbox.email + ">");
        headers.put("subject", mail[0]);
        headers.put("message-id", "<" + UUID.randomUUID() + "@demo.enrosed.test>");
        RemoteMail.Message message = new RemoteMail.Message("demo-" + UUID.randomUUID(), List.of("INBOX", "UNREAD"),
                firstLine(text), Instant.now(), headers, new RemoteMail.Body(text, null, List.of()), false);
        store.store(mailbox, new RemoteMail.Thread("demo-" + UUID.randomUUID(), List.of(message), true),
                ThreadStore.Origin.INCREMENTAL);
    }

    private RemoteMail.Thread thread(DemoContent.Conversation conversation, Person person, Instant now, int index) {
        List<RemoteMail.Message> messages = new ArrayList<>();
        String previousId = null;
        StringBuilder references = new StringBuilder();
        Instant previousAt = null;
        int mailIndex = 0;
        for (DemoContent.Mail mail : conversation.mails()) {
            mailIndex++;
            Instant at = now.minusSeconds(mail.minutesAgo() * 60L);
            String date = previousAt == null ? "" : DateTimeFormatter.ofPattern("EEE, d MMM yyyy 'at' HH:mm", Locale.ENGLISH)
                    .format(previousAt.atZone(ZONE));
            String text = mail.text().replace("{name}", person.name()).replace("{date}", date);
            String html = mail.html() == null ? null
                    : mail.html().replace("{name}", escape(person.name())).replace("{date}", escape(date));
            String messageId = "<demo-" + index + "-" + mailIndex + "-" + UUID.randomUUID() + "@demo.enrosed.test>";
            Map<String, String> headers = new LinkedHashMap<>();
            String them = "\"" + person.name().replace("\"", "") + "\" <" + person.email() + ">";
            String us = "\"Enrosed\" <" + ADDRESS + ">";
            headers.put("from", mail.out() ? us : them);
            headers.put("to", mail.out() ? them : us);
            headers.put("subject", mailIndex == 1 ? conversation.subject() : ThreadStore.replySubject(conversation.subject()));
            headers.put("message-id", messageId);
            if (previousId != null) {
                headers.put("in-reply-to", previousId);
                headers.put("references", references.toString().strip());
            }
            if ("NOTIFICATION".equals(conversation.role())) {
                headers.put("list-unsubscribe", "<https://track.pakketdienst.example/afmelden>");
                headers.put("auto-submitted", "auto-generated");
            }
            List<String> labels = new ArrayList<>();
            if (mail.out()) {
                labels.add("SENT");
            } else {
                labels.add("INBOX");
                if (mail.unread()) labels.add("UNREAD");
                if ("NOTIFICATION".equals(conversation.role())) labels.add("CATEGORY_UPDATES");
            }
            if (conversation.starred() && mailIndex == conversation.mails().size()) labels.add("STARRED");
            List<RemoteMail.Part> parts = new ArrayList<>();
            if (mail.fileName() != null) {
                parts.add(new RemoteMail.Part("demo-1", mail.fileName(), mail.fileType(),
                        DemoFiles.bytesFor(mail.fileName(), mail.fileType()).length, null, false));
            }
            messages.add(new RemoteMail.Message("demo-" + UUID.randomUUID(), labels, firstLine(text), at, headers,
                    new RemoteMail.Body(text, html, parts), !parts.isEmpty()));
            previousId = messageId;
            references.append(' ').append(messageId);
            previousAt = at;
        }
        return new RemoteMail.Thread("demo-" + UUID.randomUUID(), messages, true);
    }

    private Person customer(List<InboxDirectory.Party> customers, Map<Long, String> languages, Set<Long> used,
                            String language, int index) {
        InboxDirectory.Party pick = null;
        for (InboxDirectory.Party party : customers) {
            if (!used.contains(party.id()) && language.equals(languages.get(party.id()))) {
                pick = party;
                break;
            }
        }
        if (pick == null) {
            for (InboxDirectory.Party party : customers) {
                if (!used.contains(party.id())) {
                    pick = party;
                    break;
                }
            }
        }
        if (pick == null) return invented("CUSTOMER", language, index);
        used.add(pick.id());
        return new Person(nameOf(pick), pick.email(), language);
    }

    private Person partyOr(String type, Set<Long> used, DemoContent.Conversation conversation, ThreadStore.Own own) {
        for (InboxDirectory.Party party : directory.withAddress(type)) {
            if (own.contains(party.email())) continue;
            /* Type and id together: a supplier and a customer can share an id. */
            long key = party.id() * 4 + (InboxDirectory.SUPPLIER.equals(type) ? 1 : 2);
            if (used.contains(-key)) continue;
            used.add(-key);
            return new Person(nameOf(party), party.email(), conversation.language());
        }
        String[] invented = DemoContent.stranger(conversation.role());
        return new Person(invented[0], invented[1], conversation.language());
    }

    private static Person invented(String role, String language, int index) {
        String[] invented = DemoContent.stranger(role);
        if ("CUSTOMER".equals(role)) {
            return new Person("Klant " + index, "klant" + index + "@voorbeeldklant.example", language);
        }
        return new Person(invented[0], invented[1], language);
    }

    private static String nameOf(InboxDirectory.Party party) {
        if (party.contact() != null && !party.contact().isBlank() && !party.contact().contains("@")) return party.contact().strip();
        return party.name();
    }

    @SuppressWarnings("unchecked")
    private Map<Long, String> customerLanguages() {
        Map<Long, String> languages = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, language from customer").getResultList()) {
            if (row[0] != null && row[1] != null) languages.put(((Number) row[0]).longValue(), row[1].toString());
        }
        return languages;
    }

    private static String supported(String language) {
        return language == null ? "EN" : switch (language) {
            case "NL", "FR", "DE", "EN" -> language;
            default -> "EN";
        };
    }

    private static String firstLine(String text) {
        String flat = text.replaceAll("\\s+", " ").strip();
        return escape(flat.length() > 180 ? flat.substring(0, 180) : flat);
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
