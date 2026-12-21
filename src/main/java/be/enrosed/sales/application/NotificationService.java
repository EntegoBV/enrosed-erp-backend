package be.enrosed.sales.application;

import be.enrosed.sales.application.port.out.SalesRepositories;
import be.enrosed.sales.domain.DeliveryTermsState;
import be.enrosed.sales.domain.FreightState;
import be.enrosed.sales.domain.QuoteEvent;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * What is waiting on us.
 *
 * Two kinds of notifications, and the distinction matters more than it seems:
 *  - **our move**: a customer is waiting on something from us (a delivery
 *    term, a freight amount, a proposal to review, the new version of a
 *    quote after we adopted their change)
 *  - **the customer did something**: signed, rejected, or simply looked
 *
 * The first kind is work, the second is news. Mixing them means missing the
 * work between notifications that yet another person had a look.
 *
 * Deliberately computed from the orders rather than kept in a separate
 * table: there is nothing to keep that is not already in the order status,
 * and a second place holding the same truth drifts apart sooner or later.
 */
@ApplicationScoped
public class NotificationService {

    private final SalesRepositories.Orders orders;
    private final SalesRepositories.Revisions revisions;
    private final SalesRepositories.Events events;
    private final CustomerService customers;
    /** Website orders of logged-in customers; absent in pure unit tests, where every document reads as before. */
    @Inject Instance<WebOrders> webOrders;
    @Inject Instance<WebOrderDeliveries> deliveries;
    @Inject Instance<SalesOrderService> salesOrders;
    @Inject Instance<be.enrosed.sourcing.tracking.ContainerArrivalReminders> containerArrivals;
    /** Partner meldingen of the last 14 days and customers a partner added (be.enrosed.partnerportal); absent in pure unit tests. */
    @Inject Instance<PartnerSaleNotificationFeed> partnerSales;
    /** How long the news that a customer cancelled their own order stays in the feed. */
    private static final Duration CUSTOMER_CANCEL_NEWS = Duration.ofDays(14);

    public NotificationService(SalesRepositories.Orders orders,
                               SalesRepositories.Revisions revisions,
                               SalesRepositories.Events events,
                               CustomerService customers) {
        this.orders = orders;
        this.revisions = revisions;
        this.events = events;
        this.customers = customers;
    }

    /** What kind of notification it is; drives the icon and colour on screen. */
    public enum Kind {
        /** A complete public website request awaits its first staff review. */
        WEBSITE_AANVRAAG,
        /** A customer is waiting on a delivery term from us. */
        LEVERTERMIJN,
        /** A customer is waiting on a freight amount from us. */
        VRACHT,
        /** A change proposal awaits review. */
        VOORSTEL,
        /** We adopted the customer's change; the customer waits for the new version. */
        OPNIEUW_VERSTUREN,
        /** The customer signed. */
        GETEKEND,
        /** The customer rejected. */
        AFGEWEZEN,
        /** The customer viewed the quote. */
        BEKEKEN,
        /** A tracked purchase approaches its currently planned arrival, or tracking moved that arrival. */
        CONTAINER_AANKOMST,
        /**
         * A partner reported an auction or direct sale, or a buyback on the clock (Veilingverkopen). News, never
         * work; orderId is null (older screens must not open /sales/<id>), the melding is in url and notificationId.
         */
        PARTNER_VERKOOP,
        /**
         * A partner added a customer itself in the partner portal (the buyer of a direct sale); work until staff
         * mark it reviewed on the customer sheet. orderId is null; url "/customers?klant=<id>", notificationId
         * "partner-customer:<id>".
         */
        PARTNER_KLANT
    }

    public record Notification(
            Kind kind,
            Long orderId,
            String orderNumber,
            String customer,
            String title,
            String detail,
            /** Do we need to act, or is this just news? */
            boolean actionNeeded,
            Instant at,
            String url,
            /** Stable event identity when several reminders concern the same order. */
            String notificationId,
            /** PARTNER_VERKOOP only: the melding still has parts to invoice (the bell counts it). Absent otherwise. */
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            Boolean open
    ) {
        public Notification(Kind kind, Long orderId, String orderNumber, String customer, String title,
                            String detail, boolean actionNeeded, Instant at, String url, String notificationId) {
            this(kind, orderId, orderNumber, customer, title, detail, actionNeeded, at, url, notificationId, null);
        }

        /** Compatibility for existing sales-only notifications. */
        public Notification(Kind kind, Long orderId, String orderNumber, String customer, String title,
                            String detail, boolean actionNeeded, Instant at) {
            this(kind, orderId, orderNumber, customer, title, detail, actionNeeded, at, null, null);
        }

        public Notification(Kind kind, Long orderId, String orderNumber, String customer, String title,
                            String detail, boolean actionNeeded, Instant at, String url) {
            this(kind, orderId, orderNumber, customer, title, detail, actionNeeded, at, url, null);
        }
    }

    public record Feed(List<Notification> items, int actionCount) {}

    public Feed feed() {
        List<Notification> items = new ArrayList<>();
        List<SalesOrder> documents = orders.findAll();
        var closedQuoteIds = OpenQuoteWork.closedQuoteIds(documents);
        Map<Long, WebOrders.Row> webOrderRows = webOrders != null && webOrders.isResolvable()
                ? webOrders.get().indexStates() : Map.of();
        /* The same answer as the sales list's "opnieuw versturen", from one read of the adopted proposals. */
        Map<Long, Instant> resendSince = QuoteService.awaitsResendSince(documents, revisions.findApproved());

        var byId = new java.util.HashMap<Long, SalesOrder>();
        var customerIds = new java.util.HashSet<Long>();
        var requests = new ArrayList<Long>();
        for (SalesOrder order : documents) {
            if (order.isArchived() || closedQuoteIds.contains(order.id())) continue;
            if (order.id() != null) byId.put(order.id(), order);
            if (order.customerId() != null) customerIds.add(order.customerId());
            if (order.id() != null && isWebsiteRequestAwaitingReview(order)
                    && !webOrderRows.containsKey(order.id()) && !resendSince.containsKey(order.id())) {
                requests.add(order.id());
            }
        }
        var names = customers.companyNames(customerIds);
        var created = events.findByOrders(requests, java.util.Set.of(QuoteEvent.Type.OPGEMAAKT));

        for (SalesOrder order : documents) {
            if (order.isArchived() || closedQuoteIds.contains(order.id())) continue;
            String who = names.get(order.customerId());
            WebOrders.Row webOrder = order.id() == null || order.isClaimDocument() ? null : webOrderRows.get(order.id());
            /* One item per document: once we adopted the customer's change, the new version is
               what they wait for, whatever the website request or order read before. */
            Instant awaitingResendSince = order.id() == null || order.isClaimDocument()
                    ? null : resendSince.get(order.id());

            /* ---- our move ------------------------------------------------ */

            if (webOrder != null) {
                if (webOrder.customerCancelledAt() != null) {
                    /* News, not work: the customer withdrew the order before anyone took it. */
                    if (webOrder.customerCancelledAt().isAfter(Instant.now().minus(CUSTOMER_CANCEL_NEWS)))
                        items.add(new Notification(Kind.AFGEWEZEN, order.id(), order.number(), who,
                                "Bestelling geannuleerd door de klant",
                                "De klant annuleerde websitebestelling " + order.number() + " op de website.",
                                false, webOrder.customerCancelledAt()));
                } else if (awaitingResendSince != null) {
                    items.add(awaitingResend(order, who, awaitingResendSince));
                } else if (order.status() == QuoteStatus.CONCEPT && webOrder.processingStartedAt() == null) {
                    items.add(new Notification(Kind.WEBSITE_AANVRAAG, order.id(), order.number(), who,
                            "Nieuwe websitebestelling",
                            webOrder.revision() > 1
                                    ? "Door de klant gewijzigd (versie " + webOrder.revision() + "). Controleer opnieuw en neem in verwerking."
                                    : "De klant kan nog wijzigen. Controleer en neem in verwerking.",
                            true, webOrder.customerChangedAt() != null ? webOrder.customerChangedAt() : webOrder.placedAt()));
                } else if (order.status() == QuoteStatus.CONCEPT) {
                    items.add(new Notification(Kind.WEBSITE_AANVRAAG, order.id(), order.number(), who,
                            "Websitebestelling in verwerking",
                            "Klant akkoord of ongewijzigd: factuur versturen. Anders ter goedkeuring.",
                            true, webOrder.processingStartedAt()));
                } else if (resendRequired(order, webOrder)) {
                    /* The customer's link refuses these figures until they are mailed again; nobody else is told. */
                    items.add(new Notification(Kind.WEBSITE_AANVRAAG, order.id(), order.number(), who,
                            "Websitebestelling opnieuw versturen",
                            "De cijfers zijn gewijzigd sinds de verstuurde versie; de klant kan niet goedkeuren tot je opnieuw verstuurt.",
                            true, order.sentAt()));
                }
            } else if (awaitingResendSince != null) {
                items.add(awaitingResend(order, who, awaitingResendSince));
            } else if (isWebsiteRequestAwaitingReview(order)) {
                items.add(new Notification(Kind.WEBSITE_AANVRAAG,
                        order.id(), order.number(), who,
                        "Nieuwe websiteaanvraag",
                        "Controleer aantallen, prijzen, btw en levering en stuur daarna de offerte.",
                        true, createdAt(order, created)));
            }

            if (order.status().isOpenForCustomer()
                    && order.deliveryTerms() == DeliveryTermsState.TE_BEPALEN) {
                items.add(new Notification(Kind.LEVERTERMIJN, order.id(), order.number(), who,
                        "Levertermijn nog te bepalen",
                        "De klant wacht op een leverdatum. Vul de leverweek in en stuur opnieuw.",
                        true, order.sentAt()));
            }

            if (order.status().isOpenForCustomer() && order.freight() == FreightState.TE_BEPALEN) {
                items.add(new Notification(Kind.VRACHT, order.id(), order.number(), who,
                        "Vracht nog te bepalen",
                        "De offerte vertrok zonder vrachtbedrag. Vul het in en stuur opnieuw.",
                        true, order.sentAt()));
            }

            /* ---- news from the customer ---------------------------------- */

            if (order.status() == QuoteStatus.GEACCEPTEERD && order.decidedAt() != null) {
                items.add(new Notification(Kind.GETEKEND, order.id(), order.number(), who,
                        "Offerte getekend",
                        order.signedByName() == null
                                ? "De klant heeft aanvaard." : "Getekend door " + order.signedByName(),
                        false, order.decidedAt()));
            }

            if (order.status() == QuoteStatus.AFGEWEZEN && order.decidedAt() != null) {
                items.add(new Notification(Kind.AFGEWEZEN, order.id(), order.number(), who,
                        "Offerte afgewezen",
                        order.customerMessage() == null || order.customerMessage().isBlank()
                                ? "Zonder opgave van reden. Je kan ze heropenen en bijsturen."
                                : order.customerMessage(),
                        false, order.decidedAt()));
            }

            if (order.status() == QuoteStatus.BEKEKEN && order.viewedAt() != null) {
                items.add(new Notification(Kind.BEKEKEN, order.id(), order.number(), who,
                        "Offerte bekeken",
                        order.viewCount() + "× geopend, nog geen antwoord.",
                        false, order.viewedAt()));
            }
        }

        /* Proposals awaiting review: those live apart from the order status. */
        revisions.findPending().forEach(revision -> {
            SalesOrder order = byId.get(revision.salesOrderId());
            if (order == null || order.isClaimDocument()) return;
            items.add(new Notification(Kind.VOORSTEL, order.id(), order.number(),
                    names.get(order.customerId()),
                    "Wijziging voorgesteld",
                    revision.proposedBy() == null
                            ? "De klant stelt andere aantallen voor."
                            : revision.proposedBy() + " stelt een wijziging voor.",
                    true, revision.proposedAt()));
        });

        if (containerArrivals != null && containerArrivals.isResolvable())
            items.addAll(containerArrivals.get().feed(Instant.now()));

        if (partnerSales != null && partnerSales.isResolvable()) {
            try {
                items.addAll(partnerSales.get().feed(Instant.now()));
            } catch (RuntimeException unavailable) {
                /* The partner portal's news is never a reason to lose the rest of the feed. */
            }
        }

        /* Newest first; notifications without a timestamp go to the back
           instead of the top - a null should not read as "just now". */
        items.sort(Comparator.comparing(Notification::at,
                Comparator.nullsLast(Comparator.reverseOrder())));

        int actions = (int) items.stream().filter(Notification::actionNeeded).count();
        return new Feed(items, actions);
    }

    /**
     * An adopted proposal put the quote back on concept: the customer waits
     * for the new version until it goes out again. Waiting since the
     * adoption, the moment the work landed on our side.
     */
    private static Notification awaitingResend(SalesOrder order, String who, Instant since) {
        return new Notification(Kind.OPNIEUW_VERSTUREN, order.id(), order.number(), who,
                "Wijziging nog versturen",
                "Je nam de wijziging van de klant over; de klant wacht op de nieuwe versie.",
                true, since);
    }

    /**
     * A sent website order whose figures no longer equal the version that
     * was mailed: a staff freight or shipping edit, or a price, tier or
     * freight table that changed since. Only such a document is priced here.
     */
    private boolean resendRequired(SalesOrder order, WebOrders.Row row) {
        if (order.status() != QuoteStatus.VERZONDEN && order.status() != QuoteStatus.BEKEKEN) return false;
        if (row.sentTerms() == null || salesOrders == null || !salesOrders.isResolvable()) return false;
        try {
            /* One read of the delivery rows however many documents are priced; a second call finds them loaded. */
            if (deliveries != null && deliveries.isResolvable()) deliveries.get().preloadForRequest();
            return WebOrders.termsState(order, row, WebOrderTerms.of(salesOrders.get().price(order)))
                    == WebOrders.TermsState.RESEND_REQUIRED;
        } catch (RuntimeException unpriceable) {
            /* A document that cannot be priced right now is no reason to lose the whole feed. */
            return false;
        }
    }

    private static boolean isWebsiteRequestAwaitingReview(SalesOrder order) {
        return order != null && !order.isClaimDocument()
                && order.status() == QuoteStatus.CONCEPT
                && order.internalNotes() != null
                && order.internalNotes().stripLeading()
                        .startsWith(SalesOrderService.WEBSITE_REQUEST_MARKER);
    }

    private static Instant createdAt(SalesOrder order, Map<Long, List<QuoteEvent>> created) {
        if (order.id() == null) return null;
        return created.getOrDefault(order.id(), List.of()).stream()
                .filter(event -> event.type() == QuoteEvent.Type.OPGEMAAKT)
                .map(QuoteEvent::at)
                .filter(java.util.Objects::nonNull)
                .max(Comparator.naturalOrder())
                .orElse(null);
    }
}
