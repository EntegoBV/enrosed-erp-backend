package be.enrosed.sales.adapter.out.persistence;

import be.enrosed.sales.domain.*;
import be.enrosed.shared.Language;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/** The JPA entities of the sales side. */
public final class SalesEntities {

    private SalesEntities() {}

    @Entity
    @Table(name = "customer")
    public static class CustomerEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        public String company;
        public String contact;
        public String email;
        public String phone;
        public String vatNumber;
        public String countryCode;
        /**
         * Language this customer receives their quote and mail in.
         *
         * columnDefinition is there on purpose: without it Hibernate puts a
         * CHECK constraint on the column with exactly the languages that
         * exist at that moment. A new language then gets refused by the
         * database, and "update" as schema strategy does not widen such a
         * constraint. The enum here already guards the allowed values.
         */
        @Enumerated(EnumType.STRING)
        @Column(columnDefinition = "varchar(4)")
        public Language language = Language.NL;
        public String address;
        public String postalCode;
        public String city;
        public String incoterm;
        public String paymentTerms;
        @Column(length = 2000)
        public String notes;
        public LocalDate createdAt;

        /** A partner who co-orders containers at our landed cost and sells the goods at auction. */
        @Column(name = "partner")
        public Boolean partner;
        /** Our default share of that partner's auction profit, in percent. */
        @Column(name = "partner_share_pct", precision = 5, scale = 2)
        public BigDecimal partnerSharePct;
        /** The part of the landed cost the partner pays up front, in percent; the rest is settled after the auction. */
        @Column(name = "partner_cost_pct", precision = 5, scale = 2)
        public BigDecimal partnerCostPct;
        /** Goods cleared in the Netherlands through our limited fiscal representative; VAT shifts to the customer. */
        @Column(name = "fiscal_representative")
        public Boolean fiscalRepresentative;
        /** A sentence of our own on every document for this customer. */
        @Column(name = "invoice_note", length = 500)
        public String invoiceNote;
        /** A CustomerCrmStatus code; plain varchar so a status can be added without a migration. */
        @Column(name = "crm_status", length = 24)
        public String crmStatus;
    }

    /**
     * One kind of contact with a customer (CustomerTouchpoint): at most one row per customer
     * and kind, kept as rows rather than a column so the moment and who ticked it survive. No
     * foreign key, like the customer prices: CustomerAdapter removes them with the customer.
     */
    @Entity
    @Table(name = "customer_touchpoint",
            uniqueConstraints = @UniqueConstraint(name = "uk_customer_touchpoint_kind",
                    columnNames = {"customer_id", "kind"}),
            indexes = @Index(name = "idx_customer_touchpoint_customer", columnList = "customer_id"))
    public static class CustomerTouchpointEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @Column(name = "customer_id", nullable = false)
        public Long customerId;
        @Column(name = "kind", nullable = false, length = 32)
        public String kind;
        @Column(name = "done_at", nullable = false)
        public Instant doneAt;
        @Column(name = "done_by", length = 80)
        public String doneBy;
    }

    @Entity
    @Table(name = "country")
    public static class CountryEntity {
        @Id
        public String code;
        public String name;
        @Column(precision = 19, scale = 2) public BigDecimal minOrderValue;
        @Column(precision = 19, scale = 2) public BigDecimal freightPerPallet;
        @Column(precision = 19, scale = 2) public BigDecimal minFreight;
        @Column(precision = 19, scale = 2) public BigDecimal handling;
        @Column(precision = 19, scale = 2) public BigDecimal vatRatePct;
        public int transitDays;
        /** EU member state? Determines the VAT regime on a delivery. */
        public boolean euMember = true;
    }

    /**
     * One-time rollouts of the sales side: a row says a rollout ran on this database. The country
     * policy (later dashboard edits must survive restarts) and the return of the pallet standard to
     * 260 cm (PalletHeightReturn) each keep their own version.
     */
    @Entity
    @Table(name = "country_policy_version")
    public static class CountryPolicyVersionEntity {
        @Id
        @Column(length = 80)
        public String version;
        @Column(nullable = false)
        public Instant appliedAt;
    }

    @Entity
    @Table(name = "discount_tier",
            indexes = @Index(name = "idx_discount_tier_scope_product", columnList = "scope,product_id"),
            uniqueConstraints = @UniqueConstraint(
                    name = "uk_discount_tier_scope_product_threshold",
                    columnNames = {"scope", "product_id", "minQuantity"}))
    public static class DiscountTierEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @Enumerated(EnumType.STRING)
        public TierScope scope;
        public int minQuantity;
        @Column(precision = 19, scale = 4)
        public BigDecimal percent;
        /** Null only for order tiers and inert legacy global line tiers. */
        @Column(name = "product_id")
        public Long productId;
    }

    @Entity
    @Table(name = "sales_order")
    @org.hibernate.annotations.SQLRestriction("deleted_at is null")
    public static class SalesOrderEntity {
        @Column(name = "deleted_at", updatable = false)
        public Instant deletedAt;
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @Column(unique = true)
        public String number;
        @Column(name = "structured_reference", length = 20, unique = true)
        public String structuredReference;
        public Long customerId;
        public String countryCode;
        public LocalDate orderDate;
        public LocalDate validUntil;
        /* The length repeats the definition on purpose: the schema updater
           compares lengths, and without it every start tried to re-alter
           the column (with a statement PostgreSQL rejects). */
        @Enumerated(EnumType.STRING)
        @Column(columnDefinition = "varchar(32)", length = 32)
        public QuoteStatus status = QuoteStatus.CONCEPT;
        public String incoterm;
        /** Order-specific payment terms; empty means the customer's default. */
        public String paymentTerms;
        @Column(length = 2000)
        public String notes;

        @Enumerated(EnumType.STRING)
        public MarkupMode markupMode = MarkupMode.PRODUCT;
        @Column(precision = 19, scale = 4)
        public BigDecimal orderMarkupPct;

        /** Extra discount on top of the tiers, e.g. a fair discount. Optional. */
        @Column(precision = 19, scale = 4)
        public BigDecimal extraDiscountPct;
        public String extraDiscountLabel;

        /** Key the customer opens the quote with, no account needed. */
        @Column(unique = true, length = 64)
        public String portalToken;
        public Instant sentAt;
        public Instant viewedAt;
        /** How many times the customer opened the quote. */
        public int viewCount;
        public Instant decidedAt;
        public String signedByName;
        @Column(length = 4000)
        public String customerMessage;

        /** Notes for ourselves; never appear on the customer document. */
        @Column(length = 4000)
        public String internalNotes;

        /** Whether a delivery term was still owed, and whether it has been filled in. */
        @Enumerated(EnumType.STRING)
        @Column(length = 20)
        public DeliveryTermsState deliveryTerms = DeliveryTermsState.VOLLEDIG;

        /** Whether the freight still had to be determined, and whether that happened. */
        @Enumerated(EnumType.STRING)
        @Column(length = 20)
        public FreightState freight = FreightState.BEREKEND;

        /**
         * Freight we fill in ourselves instead of using the country rate.
         * Empty means: charge the rate.
         */
        @Column(precision = 19, scale = 2)
        public java.math.BigDecimal manualFreightEur;

        /** Null on legacy rows means PALLETS. */
        @Enumerated(EnumType.STRING)
        @Column(length = 24)
        public LoadMode loadMode;

        /** Null on legacy rows means EURO_120X80. */
        @Enumerated(EnumType.STRING)
        @Column(length = 24)
        public PalletProfile palletProfile;

        /**
         * Total stack height, including the pallet base: the standard when the document was made,
         * unless someone picked another. Null only on rows made before 2026-11-07, which keep
         * counting the 260 cm of that time (SalesSettings.LEGACY_MAX_HEIGHT_CM).
         */
        @Column(precision = 8, scale = 2)
        public BigDecimal maxPalletHeightCm;

        /**
         * Spill in cm per edge (SalesOrder.palletSpillCm): the standard when the document was made,
         * unless someone picked another. Null on every row made before the spill existed (the round of
         * 2026-11-26), which keeps counting without spill; never read as today's standard. Hibernate's schema update adds the column;
         * docs/migrations/2026-11-26/sales-order-pallet-spill-postgresql.sql adds the same.
         */
        @Column(precision = 5, scale = 2)
        public BigDecimal palletSpillCm;

        /** Null on legacy rows resolves from manualFreightEur. */
        @Enumerated(EnumType.STRING)
        @Column(columnDefinition = "varchar(24)", length = 24)
        public FreightPricingStrategy freightPricingStrategy;

        /**
         * How the automatic pallets are counted (PalletCountRule: STRICT, MIXED or PACKED), written once
         * when the document is made and never by a save, hence not updatable. A plain varchar, so
         * no enum CHECK constraint; null (a row from before the rule, until PalletCountRuleBackfill decides it) and
         * an unknown value read as STRICT. Filled for older rows by
         * docs/migrations/2026-11-04/sales-order-pallet-count-rule-postgresql.sql and PalletCountRuleBackfill.
         */
        @Column(name = "palletcountrule", length = 16, updatable = false)
        public String palletCountRule;

        @Column(precision = 19, scale = 4)
        public BigDecimal freightRatePerCbmEur;

        public Long freightCarrierId;
        @Column(precision = 19, scale = 2)
        public BigDecimal freightCarrierExtraEur;
        @Convert(converter = be.enrosed.shipping.adapter.out.persistence.CarrierMarkupConverter.class)
        @Column(name = "freight_markup", columnDefinition = "text")
        public be.enrosed.shipping.domain.CarrierMarkup freightMarkup;
        @Enumerated(EnumType.STRING)
        @Column(length = 16)
        public be.enrosed.sales.domain.DocumentType docType;
        public java.time.LocalDate invoiceDueDate;
        public java.time.Instant paidAt;
        public Long sourceQuoteId;
        public Instant goodsShippedAt;

        /** Put away in the archive; null while on the working list. */
        @Column(name = "archived_at")
        public Instant archivedAt;

        /** Free lines next to the products, as a JSON array; null when none. */
        @Column(name = "extra_lines_json", length = 4000)
        public String extraLinesJson;

        /** The container a partner sponsors at cost; null when this is an ordinary document. */
        @Column(name = "partner_purchase_order_id")
        public Long partnerPurchaseOrderId;

        /** Our share of the partner's profit on that container, in percent. */
        @Column(name = "partner_share_pct", precision = 5, scale = 2)
        public java.math.BigDecimal partnerSharePct;

        /** The auction settlement invoice of a partner deal; null on rows from before the flag existed. */
        @Column(name = "partner_settlement")
        public Boolean partnerSettlement;

        /** Where the sale comes from; null reads as a direct sale. */
        @Column(name = "sales_channel", length = 40)
        public String salesChannel;

        @Enumerated(EnumType.STRING) @Column(length = 32)
        public be.enrosed.sales.domain.SalesPurpose purpose;
        @Column(name = "source_purchase_order_id") public Long sourcePurchaseOrderId;
        @Enumerated(EnumType.STRING) @Column(name = "payment_plan", length = 40)
        public be.enrosed.sales.domain.SalesPaymentPlan paymentPlan;

        /** Credit notes only: the invoice it corrects. */
        @Column(name = "credited_invoice_id") public Long creditedInvoiceId;
        /** Credit notes only: the reason, stored as plain text so an unknown value never breaks a read. */
        @Column(name = "credit_reason", length = 40) public String creditReason;
        /** Credit notes only: when the credited goods came back into the warehouse. */
        @Column(name = "goods_returned_at") public Instant goodsReturnedAt;

        /** Immutable public collection snapshot for website requests. */
        @Column(name = "pickup_location_id")
        public Long pickupLocationId;
        @Column(name = "pickup_location_label")
        public String pickupLocationLabel;
        @Column(name = "pickup_location_address", length = 500)
        public String pickupLocationAddress;
        @Column(name = "pickup_location_instructions", length = 2000)
        public String pickupLocationInstructions;

        @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
        @OrderBy("id ASC")
        public List<SalesOrderLineEntity> lines = new ArrayList<>();

        @OneToMany(mappedBy = "order", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
        @OrderBy("position ASC")
        public List<SalesPalletEntity> pallets = new ArrayList<>();
    }

    /** One hand-built pallet; position keeps the seller's ordering. */
    @Entity
    @Table(name = "sales_pallet")
    public static class SalesPalletEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "order_id")
        public SalesOrderEntity order;
        public int position;
        public String label;
        /** Pallet type; "Europallet" unless the seller picked another. */
        public String palletType;
        /** Stacked height in cm; the transporter asks for it on every booking. */
        public Integer heightCm;
        /** What Zelf indelen copied the pallet from (OrderPallet.source, 2026-11-25); null on a pallet built by hand. */
        @Column(name = "copy_source", length = 4000)
        public String copySource;

        @OneToMany(mappedBy = "pallet", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
        @OrderBy("id ASC")
        public List<SalesPalletItemEntity> items = new ArrayList<>();
    }

    @Entity(name = "SalesPalletItemEntity")
    @Table(name = "sales_pallet_item")
    public static class SalesPalletItemEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "pallet_id")
        public SalesPalletEntity pallet;
        public Long productId;
        public int cartons;
    }

    /**
     * One step in the life of a quote.
     *
     * A separate table, not a child of the order: events are only appended
     * and never rewritten along with the order. As a child, every save of the
     * order would rewrite the whole series, and then one mistake is enough to
     * lose the history.
     */
    @Entity
    @Table(name = "quote_event", indexes = @Index(columnList = "salesOrderId"))
    public static class QuoteEventEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;

        public Long salesOrderId;

        @Enumerated(EnumType.STRING)
        @Column(columnDefinition = "varchar(32)", nullable = false)
        public QuoteEvent.Type type;

        public Instant at;
        public String actor;
        public boolean byCustomer;

        @Column(length = 500)
        public String summary;

        /* EventAdapter.DETAIL_LENGTH cuts to this length. */
        @Column(length = 4000)
        public String detail;
    }

    @Entity(name = "SalesOrderLineEntity")
    @Table(name = "sales_order_line")
    public static class SalesOrderLineEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "order_id")
        public SalesOrderEntity order;
        public Long productId;
        public int quantity;
        @Column(precision = 19, scale = 4) public BigDecimal unitPriceEur;
        @Column(precision = 19, scale = 4) public BigDecimal manualDiscountPct;
        /** Hand-picked delivery week, e.g. "2026-W34". Optional. */
        public String deliveryWeek;
        /** The cost of one piece when the line was written; null on rows from before the snapshot. */
        @Column(name = "unit_cost_eur", precision = 19, scale = 4) public BigDecimal unitCostEur;
        @Column(name = "unavailable", nullable = false) public boolean unavailable;
        @Column(name = "requested_quantity") public Integer requestedQuantity;
        /** The order step this line was last rounded to; null on rows from before it was remembered. */
        @Column(name = "unitsperorderstep") public Integer unitsPerOrderStep;
        /** The batch stock cost of one piece when the goods left; null before shipment or without batches
            (docs/migrations/2026-10-25/stock-batches-postgresql.sql). */
        @Column(name = "stock_cost_eur", precision = 19, scale = 4) public BigDecimal stockCostEur;
        /** CUSTOMER, STANDARD or MANUAL; null on older rows and on a line that follows the catalogue
            (docs/migrations/2026-11-06/sales-line-price-source-postgresql.sql). A plain varchar. */
        @Column(name = "pricesource", length = 16) public String priceSource;
        /** TRUE when staff chose per piece for this line (never rounded to the product's order step); null on
            every other row (docs/migrations/2026-11-10/sales-line-per-piece-postgresql.sql). */
        @Column(name = "perpiece") public Boolean perPiece;
    }

    @Entity(name = "QuoteRevisionEntity")
    @Table(name = "quote_revision")
    public static class QuoteRevisionEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        public Long salesOrderId;
        @Enumerated(EnumType.STRING)
        public RevisionStatus status = RevisionStatus.IN_AFWACHTING;
        public Instant proposedAt;
        public String proposedBy;
        @Column(length = 4000)
        public String message;
        public Instant handledAt;
        public String handledBy;
        @Column(length = 4000)
        public String responseMessage;

        @OneToMany(mappedBy = "revision", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
        @OrderBy("id ASC")
        public List<QuoteRevisionLineEntity> lines = new ArrayList<>();
    }

    @Entity(name = "QuoteRevisionLineEntity")
    @Table(name = "quote_revision_line")
    public static class QuoteRevisionLineEntity {
        @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
        public Long id;
        @ManyToOne(fetch = FetchType.LAZY)
        @JoinColumn(name = "revision_id")
        public QuoteRevisionEntity revision;
        public Long productId;
        public int quantity;
        @Column(length = 1000)
        public String note;
    }
}
