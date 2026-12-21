package be.enrosed.inbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Only the visible conversation excerpts offered to this staff member for this customer. No remote fetch,
 * attachment, internal note, automatic notification, signature or quoted thread. The same check runs on use. */
@ApplicationScoped
public class InboxQuoteHistory {
    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject EntityManager em;
    @Inject ObjectMapper json;

    public record Excerpt(long id, long thread, Instant at, String direction, String subject, String text, boolean sameQuote) {}
    private static final Pattern PRIVATE = Pattern.compile(
            "(?iu)\\b(password|wachtwoord|reset link|mot de passe|passwort|verification code|beveiligingscode|eenmalige code|inlogcode|login code|one.time code)\\b");
    private static final Pattern DETAILS = Pattern.compile("(?iu)https?://\\S+|www\\.\\S+|\\S+@\\S+|\\b[A-Za-z0-9_-]{32,}\\b");

    @Transactional(Transactional.TxType.REQUIRES_NEW)
    public List<Excerpt> forQuote(long customerId, long orderId, String number) {
        String me = inbox.me();
        List<Long> boxes = inbox.visibleMailboxes(me).stream().map(mailbox -> mailbox.id).toList();
        if (boxes.isEmpty()) return List.of();
        InboxDirectory.PartyKey customer = new InboxDirectory.PartyKey(InboxDirectory.CUSTOMER, customerId);
        Set<String> addresses = new HashSet<>();
        for (String email : directory.addressesOf(customer)) {
            InboxDirectory.Party owner = directory.uniqueRecipient(email);
            if (owner != null && customer.equals(owner.key())) addresses.add(email);
        }
        if (addresses.isEmpty()) return List.of();
        // Scalar projections deliberately leave out body HTML, signatures and previous text.
        List<Object[]> rows = em.createQuery("""
                select m.id, m.threadId, m.sentAt, m.direction, m.subject, m.ownText, m.snippet,
                       m.fromEmail, m.toJson, m.chainState, m.erpDocumentId, m.peerEmail
                  from InboxThreadEntity t join InboxMessageEntity m on m.threadId = t.id and m.mailboxId = t.mailboxId
                 where t.partyType = 'CUSTOMER' and t.partyId = :customer and t.mailboxId in :boxes
                   and t.kind = 'CONVERSATION' and m.automated = false and m.sentAt >= :since
                 order by m.sentAt desc, m.id desc
                """, Object[].class).setParameter("customer", customerId).setParameter("boxes", boxes)
                .setParameter("since", Instant.now().minus(Duration.ofDays(180))).setMaxResults(36).getResultList();
        List<Excerpt> result = new ArrayList<>();
        Set<String> duplicates = new HashSet<>();
        for (Object[] row : rows) {
            String direction = (String) row[3];
            if ("IN".equals(direction)) {
                if (!addresses.contains(((String) row[7]).toLowerCase(Locale.ROOT))) continue;
            } else if ("OUT".equals(direction)) {
                // Outgoing group mail addressed to another party is not evidence for this customer's quote.
                var recipients = MailAddresses.fromJson(json, (String) row[8]);
                if (recipients.isEmpty() || recipients.stream().anyMatch(to -> !addresses.contains(to.email().toLowerCase(Locale.ROOT)))) continue;
                if (row[11] != null && !row[11].toString().isBlank() && !addresses.contains(row[11].toString().toLowerCase(Locale.ROOT))) continue;
            } else continue;
            String subject = clean((String) row[4], 125);
            String state = (String) row[9];
            boolean split = "SPLIT".equals(state) || "NONE".equals(state);
            String body = split && row[5] != null ? (String) row[5] : (String) row[6];
            String text = clean(MailChain.preview(body, !split, true), 760);
            if (text.isBlank() || PRIVATE.matcher(subject + " " + text).find() || !duplicates.add(direction + text)) continue;
            boolean same = row[10] instanceof Number doc && doc.longValue() == orderId
                    || number != null && !number.isBlank() && (subject + " " + text).toLowerCase(Locale.ROOT).contains(number.toLowerCase(Locale.ROOT));
            result.add(new Excerpt((Long) row[0], (Long) row[1], (Instant) row[2], direction, subject, text, same));
            if (result.size() >= 10) break;
        }
        return List.copyOf(result);
    }

    private static String clean(String value, int limit) {
        if (value == null || value.isBlank()) return "";
        String safe = DETAILS.matcher(ThreadStore.oneLine(value)).replaceAll("…");
        return safe.length() > limit ? ThreadStore.safe(safe.substring(0, limit)).strip() + "…" : safe;
    }
}
