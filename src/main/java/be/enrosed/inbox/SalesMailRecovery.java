package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import be.enrosed.shared.mail.MailboxRoute;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Staff can recover one older document mail. Require a real team receipt, a matching sales history entry,
 * the same customer and a unique original from Brevo. The receipt's internal text never enters the chat.
 * No external calls on reads of the dossier. No send, no change to the sales document or the team's inbox.
 */
@ApplicationScoped
public class SalesMailRecovery {
    private static final Logger LOG = Logger.getLogger(SalesMailRecovery.class);
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final String BASE = "https://api.brevo.com/v3/smtp/emails";
    private static final String UNAVAILABLE = "Geen unieke verzonden klantmail gevonden. Er is niets opnieuw verstuurd.";
    private static final Duration WINDOW = Duration.ofMinutes(2);

    @Inject EntityManager em;
    @Inject InboxService inbox;
    @Inject SalesMailArchive archive;
    @Inject ObjectMapper json;
    @ConfigProperty(name = "enrosed.mail.brevo-api-key") Optional<String> apiKey;
    @ConfigProperty(name = "quarkus.mailer.mock", defaultValue = "false") boolean mock;
    @ConfigProperty(name = "quarkus.mailer.from") String from;

    private record Receipt(long id, long mailbox, long customer, String number, String type, String email,
                           Instant at, long attachment, String fileName, String sender) {}
    private record Original(String subject, String messageId, Instant at, String html) {}
    public record Restored(long messageId) {}

    Long offer(long document, List<DocumentMails.Item> visible) {
        if (mock || apiKey.isEmpty()) return null;
        List<Long> ids = visible.stream().filter(item -> item.internal() && !item.files().isEmpty()
                        && item.subject() != null && item.subject().contains(" verzonden naar "))
                .map(DocumentMails.Item::id).toList();
        if (ids.isEmpty()) return null;
        Receipt found = receipt(document, ids);
        return found == null ? null : found.id();
    }

    /** The staff member must still see the same receipt when saving the result of the network reads. */
    public Restored restore(long document, long mail) {
        if (mock || apiKey.isEmpty()) throw new BusinessRuleException(UNAVAILABLE);
        Receipt receipt = QuarkusTransaction.requiringNew().call(() -> receipt(document, List.of(mail)));
        if (receipt == null) throw new BusinessRuleException(UNAVAILABLE);
        Original original = original(receipt);
        InboxService.Download pdf = inbox.attachment(receipt.attachment());
        if (!pdf.fileName().equals(receipt.fileName()) || pdf.bytes().length < 5
                || !new String(pdf.bytes(), 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")) {
            throw new BusinessRuleException("De oorspronkelijke PDF kon niet worden gecontroleerd.");
        }
        var attachment = new MailboxRoute.Attachment(pdf.fileName(), pdf.bytes(), "application/pdf");
        var outgoing = new MailboxRoute.Outgoing(receipt.email(), null, null, original.subject(), original.html(),
                List.of(attachment), document, receipt.customer(), receipt.number(), "OFFERTE".equals(receipt.type()));
        return QuarkusTransaction.requiringNew().call(() -> {
            if (!receipt.equals(receipt(document, List.of(mail)))) throw new BusinessRuleException(UNAVAILABLE);
            Long saved = archive.keep(receipt.mailbox(), outgoing, receipt.sender(), original.messageId(),
                    SalesMailArchive.key(original.messageId()), original.at(), null, true);
            if (saved == null) throw new BusinessRuleException(UNAVAILABLE);
            LOG.infof("Inbox: restored sent mail for document %d from receipt %d", document, mail);
            return new Restored(saved);
        });
    }

    /** Do not use a status alone. A manually marked invoice has no provider receipt. Skip ambiguous resends. */
    @SuppressWarnings("unchecked")
    private Receipt receipt(long document, List<Long> ids) {
        RemoteMail.Address sender = MailAddresses.first(from);
        if (sender == null) return null;
        var hidden = HiddenSendersResource.of(em, inbox.me());
        List<Object[]> rows = em.createNativeQuery("""
                select m.id, m.mailbox_id, o.customerid, o.number, coalesce(o.doctype,'OFFERTE'), c.email,
                       m.sent_at, a.id, a.file_name, m.from_email, t.counterpart_email, m.subject, o.sentat
                from sales_order o join customer c on c.id = o.customerid
                join inbox_message m on m.id in (:ids)
                join inbox_mailbox b on b.id = m.mailbox_id
                join inbox_thread t on t.id = m.thread_id
                join inbox_attachment a on a.message_id = m.id
                where o.id = :document and o.deleted_at is null and o.sentat is not null
                  and b.visibility = 'TEAM' and b.provider = 'GMAIL'
                  and t.kind = 'INTERNAL' and t.removed_as is null and m.direction = 'IN'
                  and m.from_email = :sender and a.inline_part = false and a.mime_type = 'application/pdf'
                  and lower(a.file_name) = lower(concat(o.number, '.pdf'))
                order by m.sent_at desc, m.id desc
                """).setParameter("document", document).setParameter("ids", ids).setParameter("sender", sender.email())
                .getResultList();
        for (Object[] row : rows) {
            String email = MailAddresses.validRecipient((String) row[5]);
            String number = (String) row[3];
            String type = (String) row[4];
            String word = switch (type) {
                case "OFFERTE" -> "Offerte";
                case "FACTUUR" -> "Factuur";
                case "CREDITNOTA" -> "Creditnota";
                default -> null;
            };
            if (word == null || number == null || email == null || hidden.contains(email) || hidden.contains(row[9])
                    || hidden.contains(row[10]) || !String.valueOf(row[11]).startsWith(word + " " + number + " verzonden naar ")) continue;
            Instant at = InboxMoments.instant(row[6]);
            if (Duration.between(at, InboxMoments.instant(row[12])).abs().compareTo(WINDOW) > 0) continue;
            List<?> events = em.createNativeQuery("""
                    select e.detail from quote_event e where e.salesorderid = :document and e.type = 'VERSTUURD'
                      and e.at between :start and :end
                    """).setParameter("document", document).setParameter("start", at.minus(WINDOW))
                    .setParameter("end", at.plus(WINDOW)).setMaxResults(2).getResultList();
            if (events.size() != 1) continue;
            // A quote records the actual recipient. Do not recover another login's mail or guess a Cc.
            if ("OFFERTE".equals(type) && !("Naar " + email).equalsIgnoreCase(String.valueOf(events.getFirst()).split(" · ", 2)[0])) continue;
            if (InboxMessageEntity.count("direction = 'OUT' and sentAt between ?1 and ?2"
                    + " and (erpDocumentId = ?3 or (subject like ?4 and lower(toJson) like ?5))",
                    at.minus(WINDOW), at.plus(WINDOW), document, "%" + number + "%", "%" + email + "%") != 0) continue;
            return new Receipt(((Number) row[0]).longValue(), ((Number) row[1]).longValue(), ((Number) row[2]).longValue(),
                    number, type, email, at, ((Number) row[7]).longValue(), (String) row[8], (String) row[9]);
        }
        return null;
    }

    private Original original(Receipt receipt) {
        Instant at = receipt.at();
        JsonNode list = get("?email=" + URLEncoder.encode(receipt.email(), StandardCharsets.UTF_8)
                + "&startDate=" + at.atZone(ZoneOffset.UTC).toLocalDate().minusDays(1)
                + "&endDate=" + at.atZone(InboxService.ZONE).toLocalDate() + "&limit=100");
        List<JsonNode> matches = new ArrayList<>();
        for (JsonNode row : list.path("transactionalEmails")) {
            if (matches(row, receipt)) matches.add(row);
        }
        if (list.path("count").asInt() > 100 || matches.size() != 1) throw new BusinessRuleException(UNAVAILABLE);
        JsonNode match = matches.getFirst();
        String uuid = match.path("uuid").asText("");
        String id = match.path("messageId").asText("");
        if (!uuid.matches("[A-Za-z0-9_-]{1,180}") || id.isBlank()) throw new BusinessRuleException(UNAVAILABLE);
        JsonNode detail = get("/" + uuid);
        String html = detail.path("body").asText("");
        if (!matches(detail, receipt) || !detail.path("subject").equals(match.path("subject")) || html.isBlank()
                || detail.path("attachmentCount").asInt(1) != 1) throw new BusinessRuleException(UNAVAILABLE);
        return new Original(detail.path("subject").asText(), id, instant(match), html);
    }

    private static boolean matches(JsonNode row, Receipt receipt) {
        Instant sentAt = instant(row);
        if (!receipt.email().equalsIgnoreCase(row.path("email").asText("")) || sentAt == null
                || Duration.between(sentAt, receipt.at()).abs().compareTo(WINDOW) > 0) return false;
        List<String> keys = switch (receipt.type()) {
            case "FACTUUR" -> List.of("mailSubjectInvoice", "mailSubjectAdvanceInvoice", "mailSubjectSettlementInvoice");
            case "CREDITNOTA" -> List.of("mailSubjectCreditNote");
            default -> List.of("mailSubject", "mailSubjectTermsAdded", "mailSubjectOrderApproval");
        };
        String subject = row.path("subject").asText("");
        for (Language language : Language.values()) {
            var words = DocumentText.of(language);
            for (String key : keys) if (words.get(key).formatted(receipt.number()).equals(subject)) return true;
        }
        return false;
    }

    private static Instant instant(JsonNode node) {
        try {
            return Instant.parse(node.path("date").asText(""));
        } catch (java.time.format.DateTimeParseException invalid) {
            return null;
        }
    }

    private JsonNode get(String path) {
        var request = HttpRequest.newBuilder(URI.create(BASE + path)).timeout(Duration.ofSeconds(10))
                .header("api-key", apiKey.orElseThrow()).header("accept", "application/json").GET().build();
        try {
            var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 200) return json.readTree(response.body());
            LOG.warnf("Inbox: Brevo archive read returned HTTP %d", response.statusCode());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (java.io.IOException unavailable) {
            LOG.warn("Inbox: Brevo archive read unavailable");
        }
        throw new BusinessRuleException("De maildienst kon de klantmail niet ophalen. Er is niets opnieuw verstuurd.");
    }
}
