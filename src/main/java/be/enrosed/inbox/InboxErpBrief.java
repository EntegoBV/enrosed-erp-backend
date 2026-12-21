package be.enrosed.inbox;

import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.CustomerCrmStatus;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * UX round 2 (2026-12-10, "AI mag naar ERP gaan kijken"): a compact, read-only brief of what the ERP holds about the
 * relation a conversation is linked to, for Claude's draft and the tasks on the writer's text (InboxAi), and a few Dutch
 * words of what goes along for the Claude sheet (AiOptions.erpShared).
 *
 * What goes in, newest first and capped (MAX_CHARS, about 1,500 tokens at most): name, language, status and since when;
 * a customer's open quotes, open orders (accepted quotes without an invoice yet, issued invoices whose goods have not
 * left), unpaid invoices and the prices agreed with that customer for products the mail names; a prospect's name,
 * language, status and since when; a supplier's open purchase orders (status and arrival, no amounts). Every query is
 * bound to this one relation's id: nothing of another customer. Never a cost price, a margin, a purchase amount, an
 * internal note or a purchase order's nickname (it often names another customer). Reads only; writes nothing.
 * A conversation without a relation, or linked to a CONTACT (the accountant, a carrier), gets no brief.
 */
@ApplicationScoped
public class InboxErpBrief {
    private static final Logger LOG = Logger.getLogger(InboxErpBrief.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ISO_LOCAL_DATE;

    /** About 1,500 tokens at 3.5 characters a token: the brief never grows past this, whatever the relation holds. */
    static final int MAX_CHARS = 5_200;
    static final int MAX_QUOTES = 6;
    static final int MAX_ORDERS = 6;
    static final int MAX_UNPAID = 8;
    static final int MAX_PRICES = 12;
    static final int MAX_PURCHASES = 8;
    /** Documents read (and priced) per customer at most: the candidates the SQL below already narrowed. */
    private static final int MAX_DOCUMENTS = 30;
    /** An accepted quote or an unshipped invoice older than this is history, not an open order (old data has many). */
    private static final int ORDER_DAYS = 120;
    /** Agreed prices looked at per customer, newest first. */
    private static final int PRICE_ROWS = 400;

    private static final Set<String> OPEN_QUOTE = Set.of("VERZONDEN", "BEKEKEN", "WIJZIGING_GEVRAAGD");
    private static final Map<String, String> QUOTE_WORDS = Map.of("VERZONDEN", "sent, not opened yet", "BEKEKEN",
            "opened by the customer", "WIJZIGING_GEVRAAGD", "customer asked for a change");
    private static final Map<String, String> CUSTOMER_STATUS = Map.of(CustomerCrmStatus.NIEUW, "new",
            CustomerCrmStatus.IN_GESPREK, "in talks", CustomerCrmStatus.ACTIEF, "active customer", CustomerCrmStatus.SLAPEND,
            "dormant", CustomerCrmStatus.VERLOREN, "lost");
    private static final Map<String, String> PURCHASE_WORDS = Map.of("BESTELD", "ordered, not left yet", "ONDERWEG", "on the way");
    private static final Pattern NOT_ALNUM = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern MARKS = Pattern.compile("\\p{M}+");

    @Inject InboxDirectory directory;
    @Inject EntityManager em;
    @Inject Instance<SalesOrderService> sales;

    /** text: the brief for the question ("" for none); shared: what goes along, in a few Dutch words for the sheet. */
    public record Brief(String text, List<String> shared) {
        static final Brief NONE = new Brief("", List.of());

        public boolean isEmpty() {
            return text.isEmpty();
        }
    }

    /**
     * The brief of the conversation's relation. mentioned: the words that may name products (the subject, the mail
     * answered, the colleague's wish and text); only agreed prices of products named there go along. Never throws: a
     * part that cannot be read is left out (logged), so a draft never fails on the ERP.
     */
    public Brief of(InboxThreadEntity thread, String mentioned) {
        if (thread == null || thread.partyType == null || thread.partyId == null) return Brief.NONE;
        InboxDirectory.Party party = directory.party(thread.partyType, thread.partyId);
        if (party == null) return Brief.NONE;
        InboxDirectory.Extra extra = directory.extra(party.key());
        try {
            /* A transaction of its own: a failing read here (an aborted statement, a document that cannot be priced) can
               never mark the question's own transaction for rollback; it only costs the brief. */
            Brief brief = QuarkusTransaction.requiringNew().call(() -> switch (party.type()) {
                case InboxDirectory.CUSTOMER -> customer(party, extra, mentioned);
                case InboxDirectory.PROSPECT -> prospect(party, extra);
                case InboxDirectory.SUPPLIER -> supplier(party, null);
                default -> Brief.NONE;
            });
            /* Off unless the category is set to DEBUG by hand (a local check of what a question carries); never on in
               production, where it would put customer figures in the log. */
            if (LOG.isDebugEnabled()) {
                LOG.debugf("ERP brief of %s %d for conversation %d, %d characters:%n%s", party.type(), party.id(), thread.id,
                        brief.text().length(), brief.text());
            }
            return brief;
        } catch (RuntimeException unreadable) {
            LOG.warnf("Inbox AI: the ERP brief of %s %d could not be read (%s); the question goes without it", party.type(),
                    party.id(), unreadable.getClass().getSimpleName());
            return Brief.NONE;
        }
    }

    /* -------------------------------------------------------------- customer */

    private Brief customer(InboxDirectory.Party party, InboxDirectory.Extra extra, String mentioned) {
        LocalDate today = LocalDate.now(InboxService.ZONE);
        Lines text = new Lines();
        List<String> shared = new ArrayList<>();
        StringBuilder head = new StringBuilder("Customer: ").append(cut(party.name(), 160));
        String status = extra == null ? null : extra.status();
        appendCommon(head, extra, status == null ? null : CUSTOMER_STATUS.getOrDefault(status, status.toLowerCase(Locale.ROOT)),
                "customer since");
        text.add(sentence(head));
        String label = status == null ? null : CustomerCrmStatus.label(status);
        shared.add("Klantgegevens" + (label == null ? "" : " · " + label));

        Documents documents = documents(party.id(), today, null);
        if (!documents.orders().isEmpty()) {
            text.add("Open orders (newest first):");
            documents.orders().forEach(text::add);
            shared.add(count(documents.orders().size(), "lopende bestelling", "lopende bestellingen"));
        }
        if (!documents.quotes().isEmpty()) {
            text.add("Open quotes, waiting for the customer (newest first):");
            documents.quotes().forEach(text::add);
            shared.add(count(documents.quotes().size(), "open offerte", "open offertes"));
        }
        if (!documents.unpaid().isEmpty()) {
            text.add("Unpaid invoices (newest first; open amount incl. VAT):");
            documents.unpaid().forEach(text::add);
            shared.add(count(documents.unpaid().size(), "onbetaalde factuur", "onbetaalde facturen"));
        }
        List<String> prices = prices(party.id(), mentioned, today);
        if (!prices.isEmpty()) {
            text.add("Prices agreed with this customer for products named in the mail (EUR excl. VAT):");
            prices.forEach(text::add);
            shared.add(count(prices.size(), "klantprijs uit de mail", "klantprijzen uit de mail"));
        }
        return new Brief(text.toString(), List.copyOf(shared));
    }

    /** Read the same bounded, party-scoped documents for the local field picker. No AI or free-text parsing. */
    void fieldsFor(InboxDirectory.Party party, InboxWritingFields.Fields fields) {
        if (InboxDirectory.CUSTOMER.equals(party.type())) documents(party.id(), LocalDate.now(InboxService.ZONE), fields);
        else if (InboxDirectory.SUPPLIER.equals(party.type())) supplier(party, fields);
    }

    private record Documents(List<String> quotes, List<String> orders, List<String> unpaid) {}

    /**
     * The customer's open documents. The SQL narrows to the candidates (open quotes; accepted quotes of the last
     * ORDER_DAYS without a live invoice made from them; issued invoices not paid, or not shipped in the last
     * ORDER_DAYS), newest first; only those are read and priced as their documents are.
     */
    @SuppressWarnings("unchecked")
    private Documents documents(long customerId, LocalDate today, InboxWritingFields.Fields fields) {
        if (!sales.isResolvable()) return new Documents(List.of(), List.of(), List.of());
        LocalDate since = today.minusDays(ORDER_DAYS);
        List<Long> ids = ((List<Object>) em.createNativeQuery("""
                select o.id from sales_order o
                where o.customerid = :id and o.deleted_at is null and (
                  ((o.doctype is null or o.doctype = 'OFFERTE') and o.archived_at is null and (
                     o.status in ('VERZONDEN', 'BEKEKEN', 'WIJZIGING_GEVRAAGD')
                     or (o.status = 'GEACCEPTEERD' and o.orderdate >= :since
                         and not exists (select 1 from sales_order i where i.sourcequoteid = o.id and i.deleted_at is null
                                         and i.status not in ('GEANNULEERD', 'AFGEWEZEN', 'VERLOPEN')))))
                  or (o.doctype = 'FACTUUR' and o.status not in ('CONCEPT', 'GEANNULEERD', 'AFGEWEZEN', 'VERLOPEN') and (
                     o.status <> 'BETAALD'
                     or (o.goodsshippedat is null and o.archived_at is null and o.orderdate >= :since)))
                )
                order by o.orderdate desc nulls last, o.id desc""")
                .setParameter("id", customerId).setParameter("since", since).setMaxResults(MAX_DOCUMENTS).getResultList())
                .stream().map(value -> ((Number) value).longValue()).toList();
        if (ids.isEmpty()) return new Documents(List.of(), List.of(), List.of());
        SalesOrderService service = sales.get();
        List<SalesOrder> read = new ArrayList<>();
        /* In one read (2026-12-18); one removed between the two reads is left out. */
        for (SalesOrder document : service.getAll(ids)) {
            /* The same customer, checked once more on the document itself. */
            if (document.customerId() != null && document.customerId() == customerId) read.add(document);
        }
        Map<Long, PricedOrder> priced = priced(service, read);
        Map<Long, BigDecimal> paid = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select sales_order_id, sum(amount_eur) from sales_payment "
                + "where voided_at is null and sales_order_id in (:ids) group by sales_order_id").setParameter("ids", ids).getResultList()) {
            paid.put(((Number) row[0]).longValue(), row[1] == null ? BigDecimal.ZERO : new BigDecimal(row[1].toString()));
        }
        Map<Long, String> deliveries = deliveries(read, priced);
        List<String> quotes = new ArrayList<>();
        List<String> orders = new ArrayList<>();
        List<String> unpaid = new ArrayList<>();
        for (SalesOrder document : read) {
            PricedOrder.Totals sum = priced.containsKey(document.id()) ? priced.get(document.id()).totals() : null;
            String number = document.number() == null || document.number().isBlank() ? "(no number yet)" : cut(document.number(), 40);
            if (!document.isClaimDocument()) {
                String state = document.status() == null ? null : document.status().name();
                if (OPEN_QUOTE.contains(state) && quotes.size() < MAX_QUOTES) {
                    StringBuilder line = new StringBuilder("- quote ").append(number).append(" of ").append(day(document.orderDate()))
                            .append(", ").append(QUOTE_WORDS.get(state));
                    if (sum != null && sum.total() != null) line.append(", total ").append(eur(sum.total())).append(" excl. VAT");
                    if (sum != null && sum.totalInclVat() != null) line.append(" (").append(eur(sum.totalInclVat())).append(" incl. VAT)");
                    if (document.validUntil() != null) line.append(", valid until ").append(day(document.validUntil()));
                    quotes.add(line.toString());
                    if (fields != null) fields.document(document, priced.get(document.id()), null, true);
                } else if (document.status() == QuoteStatus.GEACCEPTEERD && orders.size() < MAX_ORDERS) {
                    StringBuilder line = new StringBuilder("- quote ").append(number).append(" of ").append(day(document.orderDate()))
                            .append(", accepted");
                    if (document.decidedAt() != null) line.append(" on ").append(day(document.decidedAt()));
                    line.append(", no invoice yet");
                    if (sum != null && sum.total() != null) line.append(", total ").append(eur(sum.total())).append(" excl. VAT");
                    line.append(", delivery: ").append(deliveries.getOrDefault(document.id(), "no date on the document"));
                    orders.add(line.toString());
                    if (fields != null) fields.document(document, priced.get(document.id()), null, true);
                }
                continue;
            }
            if (!document.isInvoice()) continue;
            boolean shipped = document.goodsShippedAt() != null;
            BigDecimal open = null;
            if (document.status() != QuoteStatus.BETAALD && sum != null && sum.totalInclVat() != null) {
                open = sum.totalInclVat().subtract(paid.getOrDefault(document.id(), BigDecimal.ZERO));
                if (open.compareTo(new BigDecimal("0.005")) <= 0) open = null;
            }
            boolean recent = document.orderDate() != null && !document.orderDate().isBefore(today.minusDays(ORDER_DAYS));
            boolean partner = document.isPartnerDeal() || document.partnerSettlement();
            if (!shipped && recent && document.archivedAt() == null && !partner && orders.size() < MAX_ORDERS) {
                StringBuilder line = new StringBuilder("- invoice ").append(number).append(" of ").append(day(document.orderDate()))
                        .append(", goods not shipped yet");
                if (sum != null && sum.totalInclVat() != null) line.append(", total ").append(eur(sum.totalInclVat())).append(" incl. VAT");
                line.append(", delivery: ").append(deliveries.getOrDefault(document.id(), "no date on the document"));
                orders.add(line.toString());
            }
            if (fields != null && (open != null || !shipped && recent && document.archivedAt() == null && !partner)) {
                fields.document(document, priced.get(document.id()), open, !shipped && recent && document.archivedAt() == null);
            }
            if (open != null && unpaid.size() < MAX_UNPAID) {
                StringBuilder line = new StringBuilder("- invoice ").append(number).append(" of ").append(day(document.orderDate()))
                        .append(", open ").append(eur(open));
                if (document.invoiceDueDate() != null) {
                    line.append(", due ").append(day(document.invoiceDueDate()));
                    if (document.invoiceDueDate().isBefore(today)) line.append(" (overdue)");
                }
                unpaid.add(line.toString());
            }
        }
        return new Documents(quotes, orders, unpaid);
    }

    /** Priced as the documents are; one document that cannot be priced does not take the others with it. */
    private static Map<Long, PricedOrder> priced(SalesOrderService service, List<SalesOrder> documents) {
        Map<Long, PricedOrder> found = new HashMap<>();
        if (documents.isEmpty()) return found;
        try {
            List<PricedOrder> priced = service.priceAll(documents);
            for (int index = 0; index < documents.size(); index++) found.put(documents.get(index).id(), priced.get(index));
        } catch (RuntimeException together) {
            for (SalesOrder document : documents) {
                try {
                    found.put(document.id(), service.priceAll(List.of(document)).get(0));
                } catch (RuntimeException alone) {
                    LOG.debugf("Inbox AI: document %d could not be priced for the ERP brief", document.id());
                }
            }
        }
        return found;
    }

    /**
     * The delivery an order's document shows: the lines' delivery weeks (hand-picked, else the estimate the document
     * printed) or dates, at most three, in the order they first appear. Only for the open orders.
     */
    private static Map<Long, String> deliveries(List<SalesOrder> documents, Map<Long, PricedOrder> pricedById) {
        Map<Long, String> found = new HashMap<>();
        for (SalesOrder document : documents) {
            boolean order = document.isInvoice() || document.status() == QuoteStatus.GEACCEPTEERD;
            PricedOrder priced = pricedById.get(document.id());
            if (!order || priced == null) continue;
            try {
                Set<String> when = new LinkedHashSet<>();
                for (PricedOrder.Line line : priced.lines() == null ? List.<PricedOrder.Line>of() : priced.lines()) {
                    if (line.deliveryWeek() != null && !line.deliveryWeek().isBlank()) when.add("week " + cut(line.deliveryWeek(), 12));
                    else if (line.deliveryDate() != null && !line.deliveryDate().isBlank()) when.add(cut(line.deliveryDate(), 12));
                }
                if (!when.isEmpty()) found.put(document.id(), String.join(", ", when.stream().limit(3).toList())
                        + (when.size() > 3 ? " and later" : "") + " (as on the document)");
            } catch (RuntimeException unpriced) {
                LOG.debugf("Inbox AI: no delivery read for document %d", document.id());
            }
        }
        return found;
    }

    /**
     * The prices agreed with this customer (still valid) for products whose code or name the mentioned words hold,
     * whole words, without case or accents. The note and the catalogue price of the moment stay home.
     */
    @SuppressWarnings("unchecked")
    private List<String> prices(long customerId, String mentioned, LocalDate today) {
        String words = " " + normal(mentioned) + " ";
        if (words.isBlank()) return List.of();
        /* One line per product name, price and unit: the colours of a series share it, their codes listed together. */
        Map<String, List<String>> codes = new java.util.LinkedHashMap<>();
        Map<String, String[]> lines = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("""
                select p.sku, p.name, p.public_name, c.price_excl_vat, c.sales_unit, c.pieces_per_unit, c.valid_until
                from customer_product_price c join product p on p.id = c.product_id
                where c.customer_id = :id and (c.valid_until is null or c.valid_until >= :today)
                order by c.updated_at desc, c.id desc""")
                .setParameter("id", customerId).setParameter("today", today).setMaxResults(PRICE_ROWS).getResultList()) {
            String sku = (String) row[0];
            String name = (String) row[1];
            String publicName = (String) row[2];
            if (row[3] == null || !(names(words, sku, 3) || names(words, name, 4) || names(words, publicName, 4))) continue;
            String price = ": " + eur(new BigDecimal(row[3].toString())) + unit((String) row[4], row[5])
                    + (row[6] == null ? "" : ", valid until " + row[6]);
            String label = cut(name != null && !name.isBlank() ? name : publicName, 120);
            String key = label + price;
            if (!codes.containsKey(key)) {
                if (codes.size() >= MAX_PRICES) continue;
                codes.put(key, new ArrayList<>());
                lines.put(key, new String[] {label, price});
            }
            if (sku != null && !sku.isBlank() && codes.get(key).size() < 8) codes.get(key).add(cut(sku, 40));
        }
        List<String> found = new ArrayList<>();
        codes.forEach((key, skus) -> found.add("- " + lines.get(key)[0] + (skus.isEmpty() ? "" : " (" + String.join(", ", skus) + ")")
                + lines.get(key)[1]));
        return found;
    }

    private static boolean names(String words, String value, int least) {
        String wanted = normal(value);
        return wanted.length() >= least && words.contains(" " + wanted + " ");
    }

    private static String unit(String salesUnit, Object piecesPerUnit) {
        if ("DISPLAY".equals(salesUnit)) {
            return piecesPerUnit == null ? " per display" : " per display of " + piecesPerUnit + " pieces";
        }
        return " per piece";
    }

    /* ------------------------------------------------------- prospect, supplier */

    private Brief prospect(InboxDirectory.Party party, InboxDirectory.Extra extra) {
        StringBuilder head = new StringBuilder("Prospect (not a customer yet): ").append(cut(party.name(), 160));
        String status = extra == null ? null : extra.status();
        appendCommon(head, extra, status == null ? null : status.toLowerCase(Locale.ROOT).replace('_', ' '), "known since");
        return new Brief(sentence(head), List.of("Prospectgegevens"));
    }

    /** Open purchase orders: number, status, dates. No amount, no nickname, no container cost. */
    @SuppressWarnings("unchecked")
    private Brief supplier(InboxDirectory.Party party, InboxWritingFields.Fields fields) {
        Lines text = new Lines();
        text.add(sentence(new StringBuilder("Supplier: ").append(cut(party.name(), 160))));
        List<String> shared = new ArrayList<>(List.of("Leveranciersgegevens"));
        List<String> orders = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("""
                select number, status, orderdate, shippedon, expectedarrival from purchase_order
                where supplierid = :id and deleted_at is null and archived_at is null and status in ('BESTELD', 'ONDERWEG')
                order by orderdate desc nulls last, id desc""")
                .setParameter("id", party.id()).setMaxResults(MAX_PURCHASES).getResultList()) {
            StringBuilder line = new StringBuilder("- purchase order ").append(row[0] == null ? "(no number)" : cut(row[0].toString(), 40));
            if (row[2] != null) line.append(" of ").append(row[2]);
            line.append(", ").append(PURCHASE_WORDS.getOrDefault(String.valueOf(row[1]), String.valueOf(row[1]).toLowerCase(Locale.ROOT)));
            if (row[3] != null) line.append(", left ").append(row[3]);
            line.append(row[4] == null ? ", expected arrival not known" : ", expected arrival " + row[4]);
            orders.add(line.toString());
            if (fields != null && row[0] != null) {
                String number = row[0].toString();
                fields.add("purchase", "Inkoopordernummer", number, "Inkooporder" + (row[2] == null ? "" : " van " + row[2]));
                if (row[4] != null) fields.add("arrival", "Verwachte aankomst", be.enrosed.shared.DocumentFormat.beDate(row[4].toString()), number);
            }
        }
        if (!orders.isEmpty()) {
            text.add("Open purchase orders with this supplier (newest first):");
            orders.forEach(text::add);
            shared.add(count(orders.size(), "open inkooporder", "open inkooporders"));
        }
        return new Brief(text.toString(), List.copyOf(shared));
    }

    /* ---------------------------------------------------------------- helpers */

    private static void appendCommon(StringBuilder head, InboxDirectory.Extra extra, String status, String sinceWords) {
        if (extra == null) return;
        if (extra.language() != null) head.append("; language on file: ").append(cut(extra.language(), 10).toLowerCase(Locale.ROOT));
        if (extra.countryCode() != null) head.append("; country: ").append(cut(extra.countryCode(), 10));
        if (status != null) head.append("; status: ").append(cut(status, 40));
        if (extra.since() != null) head.append("; ").append(sinceWords).append(' ').append(extra.since().format(DAY));
    }

    /** Lines up to MAX_CHARS; what does not fit is left out with one marker line. */
    private static final class Lines {
        private final StringBuilder text = new StringBuilder();
        private boolean full;

        void add(String line) {
            if (full) return;
            if (text.length() + line.length() + 1 > MAX_CHARS - 40) {
                text.append("[more left out]\n");
                full = true;
                return;
            }
            text.append(line).append('\n');
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }

    /** The line with a full stop, once ("Co., Ltd." keeps its own). */
    private static String sentence(StringBuilder line) {
        return line.charAt(line.length() - 1) == '.' ? line.toString() : line.append('.').toString();
    }

    private static String count(int number, String one, String more) {
        return number + " " + (number == 1 ? one : more);
    }

    private static String day(LocalDate value) {
        return value == null ? "unknown date" : value.format(DAY);
    }

    private static String day(Instant value) {
        return value == null ? "unknown date" : value.atZone(InboxService.ZONE).toLocalDate().format(DAY);
    }

    private static String eur(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString() + " EUR";
    }

    static String normal(String value) {
        if (value == null) return "";
        String plain = MARKS.matcher(Normalizer.normalize(value, Normalizer.Form.NFD)).replaceAll("");
        return NOT_ALNUM.matcher(plain.toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
    }

    private static String cut(String value, int max) {
        if (value == null) return "";
        String line = ThreadStore.oneLine(value);
        return line.length() <= max ? line : ThreadStore.safe(line.substring(0, max)) + "…";
    }
}
