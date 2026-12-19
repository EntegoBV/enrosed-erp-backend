package be.enrosed.inbox;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Offline transport check. No transaction, mailbox, provider or AI is needed. */
public final class OutboxLanguageCheck {
    public static void main(String[] args) throws Exception {
        var view = new OutboxView();
        view.json = new ObjectMapper();
        var original = new SendPlan(7L, "sender@example.invalid", "Sender",
                List.of(new RemoteMail.Address("Buyer", "buyer@example.invalid")), null, null,
                "Subject", null, null, false, SendPlan.FULL, "OK", "CUSTOMER", 42L, null);
        var row = new InboxOutboxEntity();
        row.id = 12L;
        row.username = "staff";
        row.displayName = "Staff";
        row.chatKey = "customer-42";
        row.state = InboxOutboxEntity.HELD;
        row.fromEmail = original.fromEmail();
        row.fromName = original.fromName();
        row.toJson = MailAddresses.toJson(view.json, original.to());
        row.mailboxId = original.mailboxId();
        row.subject = original.subject();
        row.body = original.body();
        row.partyType = original.partyType();
        row.partyId = original.partyId();
        var oldInput = view.json.readValue("{\"body\":\"OK\"}", OutboxDtos.OutboxInput.class);
        equal(null, oldInput.mailLanguage());
        for (String code : List.of("nl", "fr", "en", "de", "es", "it", "pt", "tr", "pl", "el")) {
            var input = view.json.readValue("""
                    {"body":"OK","mailLanguage":" %s ","dutch":"Prima"}
                    """.formatted(code.toUpperCase(Locale.ROOT)), OutboxDtos.OutboxInput.class);
            var plan = original.withMailLanguage(input.mailLanguage());
            row.signature = plan.storedSignature();
            equal("FULL:" + code, row.signature);
            var reloaded = view.plan(row);
            equal(plan, reloaded);
            equal(code, reloaded.answering(19L, 23L).mailLanguage());
            equal(code, reloaded.forwarding(27L).mailLanguage());
            equal(row.signature, reloaded.storedSignature());
            var item = view.item(row, List.of(), row.username, null);
            var json = view.json.readTree(view.json.writeValueAsString(item));
            equal(SendPlan.FULL, json.path("signature").asText());
            equal(code, json.path("mailLanguage").asText());
            equal("OK", json.path("body").asText());
        }
        for (String mode : List.of(SendPlan.FULL, SendPlan.NAME, SendPlan.NONE)) {
            row.signature = mode;
            var restored = view.plan(row);
            equal(mode, restored.storedSignature());
            equal(null, restored.mailLanguage());
            equal(mode, view.item(row, List.of(), row.username, null).signature());
            if (!SendPlan.FULL.equals(mode)) equal(mode, restored.withMailLanguage("fr").storedSignature());
        }
        for (String unknown : List.of("", "xx", "name", "fr:none", "fr\nde")) {
            equal("FULL", original.withMailLanguage(unknown).storedSignature());
        }
        row.signature = "FULL:zz";
        equal(original, view.plan(row));
        System.out.println("Outbox language OK, ten languages, legacy modes, reply and forward.");
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
