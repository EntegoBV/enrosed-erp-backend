package be.enrosed.sales.quoteai;

import be.enrosed.inbox.InboxQuoteHistory;
import be.enrosed.sales.application.CustomerService;
import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.DocumentType;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.sales.domain.SalesOrderLine;
import be.enrosed.shared.BusinessRuleException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Customer-specific background. The client can select an excerpt by its versioned key, never supply its text.
 * Existing clients without options still get the original facts-only writer. */
@ApplicationScoped
public class QuoteAiContext {
    private static final Logger LOG = Logger.getLogger(QuoteAiContext.class);
    private static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    static final String STALE = "Dit dossier is gewijzigd. Vernieuw de bronnen en controleer je keuze.";
    private static final Set<String> GOALS = Set.of("OFFER", "REPLY", "FOLLOW_UP", "DELIVERY");
    private static final Set<String> TONES = Set.of("BUSINESS", "WARM", "SHORT");

    public record Source(String key, String kind, String title, String day, String text, boolean recommended, Long threadId) {}
    public record View(long orderId, String stamp, String customer, String contact, String recipient, String validUntil,
                       int lines, List<Source> sources, boolean mailAvailable) {}
    public record Options(String stamp, List<String> sources, String goal, String tone) {}
    record Selected(String goal, String tone, List<Source> sources) {
        static final Selected DEFAULT = new Selected("OFFER", "BUSINESS", List.of());
    }

    @Inject SalesOrderService orders;
    @Inject CustomerService customers;
    @Inject InboxQuoteHistory inbox;
    @Inject EntityManager em;

    @Transactional
    public View read(long id) {
        return view(id, true);
    }

    @Transactional
    public Selected resolve(long orderId, Options options, String recipient) {
        if (options == null) return Selected.DEFAULT;
        if (options.goal() == null || !GOALS.contains(options.goal()) || options.tone() == null || !TONES.contains(options.tone())) {
            throw QuoteAiService.refusal(400, "Kies een doel en een schrijfstijl.");
        }
        List<String> keys = options.sources() == null ? List.of() : options.sources();
        if (keys.size() > 8 || keys.stream().anyMatch(key -> key == null || key.length() > 80) || new HashSet<>(keys).size() != keys.size()) {
            throw QuoteAiService.refusal(400, "Kies maximaal acht verschillende bronnen.");
        }
        View current = view(orderId, keys.stream().anyMatch(key -> key.startsWith("mail-")));
        if (!Objects.equals(options.stamp(), current.stamp()) || !Objects.equals(recipient, current.recipient())) {
            throw QuoteAiService.refusal(409, STALE);
        }
        List<Source> chosen = current.sources().stream().filter(source -> keys.contains(source.key())).toList();
        if (keys.size() != chosen.size()) throw QuoteAiService.refusal(409, STALE);
        return new Selected(options.goal(), options.tone(), chosen);
    }

    private View view(long id, boolean withMail) {
        SalesOrder quote = orders.get(id);
        if (quote.isClaimDocument() || quote.docType() != null && quote.docType() != DocumentType.OFFERTE) {
            throw new BusinessRuleException("Deze hulp is beschikbaar bij een offerte.");
        }
        Customer customer = quote.customerId() == null ? null : customers.get(quote.customerId());
        String recipient = customer == null || customer.email() == null ? null : customer.email().strip();
        String stamp = version(id, quote.customerId(), recipient, quote.number(), quote.validUntil(), quote.status(),
                quote.lines().stream().map(line -> line.productId() + "/" + line.quantity() + "/" + line.deliveryWeek()).toList());
        List<Source> sources = new ArrayList<>();
        boolean available = true;
        if (customer != null) {
            previous(quote, sources);
            if (withMail) {
                try {
                    int recent = 0;
                    for (InboxQuoteHistory.Excerpt row : inbox.forQuote(customer.id(), id, quote.number())) {
                        String day = row.at().atZone(BRUSSELS).toLocalDate().toString();
                        String key = "mail-" + row.id() + "-" + version(stamp, row.thread(), row.subject(), row.text());
                        boolean recommend = row.sameQuote() || (recent < 2 && !row.at().atZone(BRUSSELS).toLocalDate()
                                .isBefore(LocalDate.now(BRUSSELS).minusDays(45)));
                        sources.add(new Source(key, row.direction(), row.subject().isBlank() ? "Zonder onderwerp" : row.subject(),
                                day, row.text(), recommend, row.thread()));
                        recent++;
                    }
                } catch (RuntimeException unavailable) {
                    available = false;
                    LOG.warnf("Quote AI: mail sources unavailable for %d (%s)", id, unavailable.getClass().getSimpleName());
                }
            }
        }
        return new View(id, stamp, customer == null ? null : customer.company(), customer == null ? null : customer.contact(),
                recipient, quote.validUntil() == null ? null : quote.validUntil().toString(), quote.lines().size(), List.copyOf(sources), available);
    }

    /** Actual prior documents, not internal sales notes, finance balances, prices or inferred customer traits. */
    @SuppressWarnings("unchecked")
    private void previous(SalesOrder quote, List<Source> sources) {
        List<Long> ids = ((List<Number>) em.createNativeQuery("""
                select id from sales_order where customerid = :customer and deleted_at is null and id <> :current
                    and orderdate >= :since and (
                    (coalesce(doctype, 'OFFERTE') = 'OFFERTE' and status in ('VERZONDEN','BEKEKEN','GEACCEPTEERD','WIJZIGING_GEVRAAGD'))
                     or (doctype = 'FACTUUR' and status in ('UITGEREIKT','VERZONDEN','BETAALD')))
                order by orderdate desc, id desc
                """).setParameter("customer", quote.customerId()).setParameter("current", quote.id())
                .setParameter("since", LocalDate.now(BRUSSELS).minusYears(1)).setMaxResults(8).getResultList())
                .stream().map(Number::longValue).toList();
        if (ids.isEmpty()) return;
        Set<Long> products = productIds(quote);
        var read = orders.getAll(ids);
        for (Long oldId : ids) {
            var old = read.stream().filter(doc -> oldId.equals(doc.id())).findFirst().orElse(null);
            if (old == null || !quote.customerId().equals(old.customerId()) || old.isPartnerDeal() || old.partnerSettlement()
                    || old.number() == null || old.number().isBlank() || old.orderDate() == null || old.status() == null) continue;
            boolean invoice = old.isInvoice();
            String state = invoice ? old.goodsShippedAt() != null ? "Goederen verzonden" : "Factuur opgemaakt"
                    : switch (old.status()) {
                        case VERZONDEN -> "Offerte verzonden";
                        case BEKEKEN -> "Offerte bekeken";
                        case WIJZIGING_GEVRAAGD -> "Klant vroeg een aanpassing";
                        case GEACCEPTEERD -> "Offerte goedgekeurd";
                        default -> null;
                    };
            if (state == null) continue;
            long same = productIds(old).stream().filter(products::contains).count();
            String text = state + (same == 0 ? "" : same == 1 ? " · 1 artikel ook op deze offerte" : " · " + same + " artikelen ook op deze offerte");
            String title = (invoice ? "Factuur " : "Offerte ") + old.number();
            String key = "erp-" + old.id() + "-" + version(title, text, old.orderDate(), quote.customerId());
            sources.add(new Source(key, "ERP", title, old.orderDate().toString(), text,
                    same > 0 && (invoice || old.status() == QuoteStatus.GEACCEPTEERD), null));
            if (sources.size() == 5) break;
        }
    }

    private static Set<Long> productIds(SalesOrder order) {
        return order.lines().stream().map(SalesOrderLine::productId).filter(Objects::nonNull).collect(Collectors.toSet());
    }

    /** A content version for change detection only. Authorisation always comes from a new scoped server read. */
    private static String version(Object... fields) {
        try {
            byte[] fingerprint = MessageDigest.getInstance("SHA-256")
                    .digest(java.util.Arrays.deepToString(fields).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(fingerprint, 0, 10);
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
}
