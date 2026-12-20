package be.enrosed.sales.adapter.out.document;

import be.enrosed.sales.application.port.out.QuoteDocumentRenderer;
import be.enrosed.sales.application.port.out.SalesPdfOptions;
import be.enrosed.sales.application.PartnerAdvanceContents.ProductDetails;
import be.enrosed.sales.application.SalesUnitText;
import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.FreightState;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.Brand;
import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import be.enrosed.shared.PdfFonts;
import be.enrosed.shared.UnitNames;
import be.enrosed.shared.company.CompanyProfileService;
import be.enrosed.catalog.adapter.out.document.CatalogPdfFonts;
import be.enrosed.catalog.adapter.out.document.PdfImageEncoder;
import be.enrosed.catalog.application.ProductService;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.shared.DocumentFormat;
import be.enrosed.catalog.domain.PackagingKind;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.catalog.domain.Product;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Builds the quote document: Qute renders the HTML, openhtmltopdf turns it
 * into a PDF.
 *
 * Deliberately through HTML rather than a PDF library with draw calls: the
 * layout stays a plain template you can adjust without writing Java.
 *
 * The document leaves in the customer's language. The texts come from
 * {@link DocumentText}, the product names from the translations on the
 * product itself. Whatever is untranslated falls back to our own text -
 * better the base name on a French quote than an empty box.
 *
 * What is absent matters as much as what is present: cost price and margin
 * stay out. This document goes to the customer.
 */
@ApplicationScoped
public class PdfQuoteRenderer implements QuoteDocumentRenderer {

    private final Template quoteTemplate;
    private final Template packingSlipTemplate;
    /** The pakbon's second design, in the new purchase order's family (Jost, Cormorant Garamond). */
    private final Template packingSlipV2Template;
    private final CatalogPdfFonts brandFonts;
    private final Brand brand;
    private final CompanyProfileService company;
    private final PdfFonts fonts;

    @Inject
    Instance<ProductService> products;
    /** Only to name the partner container on its advance and final documents. */
    @Inject
    Instance<be.enrosed.sourcing.application.PurchaseOrderService> purchaseOrders;
    @Inject
    Instance<PdfImageEncoder> imageEncoder;
    /** The drawn product photos across documents, by storage key (2026-12-18). */
    @Inject
    Instance<be.enrosed.catalog.adapter.out.document.PdfPhotoCache> photoCache;
    @Inject
    Instance<be.enrosed.sales.application.IncomingPaymentService> incomingPayments;
    @Inject
    Instance<be.enrosed.sales.application.PartnerSettlements> partnerSettlements;
    @Inject
    Instance<be.enrosed.sales.application.PartnerAdvanceQuotes> advanceQuotes;
    @Inject
    Instance<be.enrosed.sales.application.PartnerAdvanceSchedules> advanceSchedules;
    @Inject
    Instance<be.enrosed.sales.application.PartnerAdvanceContents> advanceContents;
    @Inject
    Instance<be.enrosed.sales.application.PartnerInvoiceDeclarations> invoiceDeclarations;
    /** Advance invoices and the slotfactuur of regular quotes. */
    @Inject
    Instance<be.enrosed.sales.application.SalesAdvanceBillingService> advanceBilling;
    /** Family names for the load plan, where a product's own name is only its colour; the ranges' places. */
    @Inject
    Instance<be.enrosed.catalog.application.port.out.CatalogFamilyReader> families;
    /** The categories' places: product lines print grouped as the ERP's screens show them. */
    @Inject
    Instance<be.enrosed.catalog.application.CategoryService> categories;
    /** When a document left concept: one that left before LEGACY_UNTIL keeps its three-decimal prices. */
    @Inject
    Instance<be.enrosed.sales.application.port.out.SalesRepositories.Events> events;
    /** The documents, to name and date the invoice a credit note corrects. */
    @Inject
    Instance<be.enrosed.sales.application.port.out.SalesRepositories.Orders> orders;

    /** Base URL of the portal; the public terms page lives under it. */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "enrosed.portal.base-url")
    String portalBaseUrl;

    public PdfQuoteRenderer(@Location("quote.html") Template quoteTemplate,
                            @Location("packing-slip.html") Template packingSlipTemplate,
                            @Location("packing-slip-v2.html") Template packingSlipV2Template,
                            Brand brand,
                            CompanyProfileService company, PdfFonts fonts, CatalogPdfFonts brandFonts) {
        this.quoteTemplate = quoteTemplate;
        this.packingSlipTemplate = packingSlipTemplate;
        this.packingSlipV2Template = packingSlipV2Template;
        this.brandFonts = brandFonts;
        this.brand = brand;
        this.company = company;
        this.fonts = fonts;
    }

    @Override
    public Document render(SalesOrder order, PricedOrder priced, Customer customer, String portalUrl) {
        return render(order, priced, customer, portalUrl, null, SalesPdfOptions.defaults());
    }

    /**
     * @param override language the document should leave in, or null for the
     *                 customer's. Handy for handing an English copy to
     *                 someone who needs to pass the quote around internally.
     */
    public Document render(SalesOrder order, PricedOrder priced, Customer customer,
                           String portalUrl, Language override) {
        return render(order, priced, customer, portalUrl, override, SalesPdfOptions.defaults());
    }

    @Override
    public Document render(SalesOrder order, PricedOrder priced, Customer customer,
                           String portalUrl, Language override, SalesPdfOptions requestedOptions) {
        return render(order, priced, customer, portalUrl, override, requestedOptions, null);
    }

    /** With the load plan in 3D (a staff download that asked for it): a page of pictures after the document. */
    @Override
    public Document render(SalesOrder order, PricedOrder priced, Customer customer,
                           String portalUrl, Language override, SalesPdfOptions requestedOptions,
                           LoadPlan loadPlan) {
        Language language = override != null ? override
                : customer == null ? Language.NL : customer.language();
        Map<String, String> text = DocumentText.of(language);
        SalesPdfOptions options = requestedOptions == null
                ? SalesPdfOptions.defaults() : requestedOptions;
        boolean invoice = order.isClaimDocument();
        boolean creditNote = order.isCreditNote();
        var advanceAgreement = !invoice && order.isPartnerAdvance() && order.id() != null
                && advanceQuotes != null && advanceQuotes.isResolvable()
                ? advanceQuotes.get().find(order.id()) : null;
        boolean agreementQuote = advanceAgreement != null;
        /* A credit note on an advance prints as a credit note, never as the advance itself. */
        boolean advanceInvoice = invoice && !creditNote && order.isPartnerAdvance();
        var cargo = advanceInvoice && advanceContents != null && advanceContents.isResolvable()
                ? advanceContents.get().find(order).orElse(null) : null;
        /* A regular quote's advance invoice and its slotfactuur, in the document language. */
        var billing = invoice && !creditNote && !order.isPartnerDeal() && advanceBilling != null && advanceBilling.isResolvable()
                ? advanceBilling.get().presentation(order) : null;
        boolean regularAdvance = billing != null && billing.billing() != null
                && billing.billing().stage() == be.enrosed.sales.application.SalesAdvanceBilling.Stage.ADVANCE;
        boolean finalInvoice = billing != null && billing.billing() != null
                && billing.billing().stage() == be.enrosed.sales.application.SalesAdvanceBilling.Stage.FINAL;
        boolean advanceDocument = advanceInvoice || regularAdvance;
        boolean priceFreeProducts = agreementQuote || advanceDocument;
        var settlement = order.partnerSettlement() && order.id() != null
                && partnerSettlements != null && partnerSettlements.isResolvable()
                ? partnerSettlements.get().find(order.id()) : null;
        boolean partialSettlement = settlement != null && !settlement.finalSettlement();
        /* A partner document says what it is: an advance on the container, or the final invoice after the auction. */
        String docLabel = creditNote ? text.get("creditNote")
                : regularAdvance ? text.get("advanceInvoice") : finalInvoice ? text.get("settlementInvoice")
                : order.partnerSettlement() ? text.get(partialSettlement ? "partialSettlementInvoice" : "settlementInvoice")
                : order.isPartnerAdvance() ? text.get(invoice ? "advanceInvoice" : "quote")
                : text.get(invoice ? "invoice" : "quote");
        String partnerNote = creditNote ? (order.isPartnerDeal() ? partnerNote(text.get("partnerCreditNote"),
                        containerPhrase(text.get("partnerContainer"), partnerContainerName(order))) : null)
                : order.isPartnerDeal()
                ? partnerNote(text.get(order.partnerSettlement()
                        ? partialSettlement ? "partnerPartialSettlementNote" : "partnerSettlementNote" : "partnerAdvanceNote"),
                        containerPhrase(text.get("partnerContainer"), partnerContainerName(order)))
                : null;
        /* The credit note names the invoice it corrects and why; the settlement panel says how it stands. */
        SalesOrder credited = creditNote && order.creditedInvoiceId() != null && orders != null && orders.isResolvable()
                ? orders.get().findById(order.creditedInvoiceId()).orElse(null) : null;
        String creditedNumber = credited == null ? "-" : credited.number();
        String creditNoteFor = creditNote ? text.get("creditNoteFor").formatted(creditedNumber,
                credited == null ? "-" : DocumentText.date(credited.orderDate(), language)) : null;
        String creditReasonText = creditNote && order.creditReason() != null
                ? text.get("creditNoteReason").formatted(text.get(order.creditReason().documentTextKey())) : null;
        String creditAmountText = null;
        List<String> creditSentences = new ArrayList<>();
        if (creditNote) {
            /* The account copy shows the credit note as issued: its own total, whatever was offset or refunded since. */
            var receipts = options.includeReceipts() && incomingPayments != null && incomingPayments.isResolvable()
                    ? incomingPayments.get().summary(order, priced) : null;
            java.math.BigDecimal refunded = java.math.BigDecimal.ZERO;
            if (receipts != null) for (var row : receipts.payments()) {
                if (row.amountEur().signum() >= 0) continue;
                if (row.isOffset()) {
                    String number = orders != null && orders.isResolvable() && row.offsetOrderId() != null
                            ? orders.get().findById(row.offsetOrderId()).map(SalesOrder::number).orElse("-") : "-";
                    creditSentences.add(text.get("creditNoteOffset").formatted(number, DocumentFormat.eur(row.amountEur().negate())));
                } else refunded = refunded.add(row.amountEur().negate());
            }
            if (refunded.signum() > 0) creditSentences.add(text.get("creditNoteRefunded").formatted(DocumentFormat.eur(refunded)));
            java.math.BigDecimal open = receipts == null ? priced.totals().totalInclVat() : receipts.creditEur();
            creditSentences.add(open.signum() > 0 ? text.get("creditNoteOpen").formatted(DocumentFormat.eur(open))
                    : text.get("creditNoteSettled"));
            creditAmountText = DocumentFormat.eur(open.max(java.math.BigDecimal.ZERO));
        }
        /* Re-rendered from the data each time: a quote or invoice that left before LEGACY_UNTIL keeps
           the three-decimal piece prices it was sent with. */
        boolean legacyDecimals = leftBeforeTwoDecimals(order);
        List<LineView> lines = cargo == null ? lineViews(order, priced, language, text, options, legacyDecimals)
                : advanceLineViews(cargo, language, text, options);
        Integer displayCartons = null;
        Integer displayPallets = null;
        if (cargo != null) {
            displayCartons = cargo.totals().cartons();
            displayPallets = cargo.totals().pallets();
        } else {
            if (!advanceDocument || priced.totals().cartons() > 0) displayCartons = priced.totals().cartons();
            if (priced.totals().palletsManual() > 0) displayPallets = priced.totals().palletsManual();
            else if (!advanceDocument) displayPallets = priced.totals().palletsAutomatic();
        }
        /* The free lines as this document prints them: an advance names its quote in the document
           language, a slotfactuur shows its deductions once, in their own block. */
        List<PricedOrder.ExtraLine> documentExtras = priced.extraLines();
        List<AdvanceDeductionView> advanceDeductions = List.of();
        String finalGrossText = null;
        String finalDeductedText = null;
        if (regularAdvance) {
            var own = billing.billing();
            String label = text.get("advanceOnQuote").formatted(own.quoteNumber() == null ? "-" : own.quoteNumber())
                    + (own.percentage() == null ? "" : " · " + own.percentage().stripTrailingZeros().toPlainString() + " %");
            documentExtras = priced.extraLines().stream().map(extra -> new PricedOrder.ExtraLine(label, extra.quantity(),
                    extra.unitPrice(), extra.total())).toList();
        } else if (finalInvoice) {
            var deducted = billing.deductions() == null ? List.<be.enrosed.sales.application.SalesAdvanceBillingService.AdvanceDeduction>of()
                    : billing.deductions();
            java.util.Set<String> owned = new java.util.HashSet<>();
            java.math.BigDecimal deductedTotal = java.math.BigDecimal.ZERO;
            List<AdvanceDeductionView> rows = new ArrayList<>();
            for (var advance : deducted) {
                owned.add("Voorschotfactuur " + advance.number() + " van ");
                deductedTotal = deductedTotal.add(advance.exclEur());
                rows.add(new AdvanceDeductionView(advance.number(), DocumentText.date(advance.invoiceDate(), language),
                        deducted(advance.exclEur()), deducted(advance.vatEur()), deducted(advance.inclEur()),
                        options.includeReceipts() ? advancePaymentText(advance, language, text) : ""));
            }
            documentExtras = priced.extraLines().stream().filter(extra -> extra.description() == null
                    || owned.stream().noneMatch(prefix -> extra.description().startsWith(prefix))).toList();
            advanceDeductions = List.copyOf(rows);
            finalGrossText = DocumentFormat.eur(priced.totals().total().add(deductedTotal));
            finalDeductedText = DocumentFormat.eur(deductedTotal);
        }
        String totalVolume = DocumentFormat.cbm(cargo == null ? priced.totals().cbm() : cargo.totals().cbm());
        String totalWeight = DocumentFormat.kg(cargo == null ? priced.totals().weightKg() : cargo.totals().weightKg());
        /* Goods cleared through our fiscal representative say so on the quote and the advance
           invoice, where the goods are supplied; the final settlement only keeps the shifted VAT. */
        /* The regime the document is priced with says it, not the customer's tick of today: a document
           put on the Belgian route, a service, or an issued invoice holding another regime has no clearance. */
        boolean cleared = priced.totals().vatTreatment() == be.enrosed.sales.domain.VatTreatment.VERLEGD_FISCAAL_VERTEGENWOORDIGER;
        String customsLine = customer != null && cleared && !order.partnerSettlement()
                ? text.get("customsClearedBy").formatted(company.get().representativeName(), company.get().representativeVat())
                : null;
        /* A document without product lines that is no advance, slotfactuur or partner document: a
           service, or a plain invoice of free lines. Nothing was packed, so it shows no cartons, pallets,
           volume or weight, no empty goods rows and freight only where an amount stands. A service
           (SalesVatChoice.SERVICE) names no incoterm either. */
        boolean service = priced.totals().vatTreatment() != null && priced.totals().vatTreatment().isService();
        boolean plainDocument = lines.isEmpty() && cargo == null && !advanceDocument && !finalInvoice && !agreementQuote
                && !order.isPartnerDeal() && !order.partnerSettlement();
        boolean plainFreight = plainDocument && !creditNote && !service && (order.freight() == FreightState.TE_BEPALEN
                || priced.totals().freight() != null && priced.totals().freight().signum() != 0);
        boolean plainHandling = plainDocument && !creditNote && !service
                && priced.totals().handling() != null && priced.totals().handling().signum() != 0;
        var declaration = invoiceDeclarations != null && invoiceDeclarations.isResolvable()
                ? invoiceDeclarations.get().presentation(order, priced, customer, language) : null;
        if (declaration != null && declaration.replaceCustomsLine()) customsLine = null;
        String customerNote = customer == null ? null : nonBlank(customer.invoiceNote(), null);
        String dueDateText = DocumentText.date(order.invoiceDueDate(), language);
        /* A concept invoice or credit note has no number until it leaves: no reference to pay on yet. */
        boolean draftNumber = order.awaitsNumber();
        boolean structured = order.isInvoice() && !draftNumber && order.structuredReference() != null;
        // A credit note must not direct a customer to replace the original OGM with the invoice number.
        boolean legacyPaymentFooter = !draftNumber && !structured
                && (credited == null || credited.structuredReference() == null);
        String paymentReference = draftNumber ? "-" : order.paymentReference();
        String paymentInstruction = null;
        String iban = null;
        String claimAmount = null;
        String receivedAmount = null;
        String refundedAmount = null;
        boolean productionPlan = order.paymentPlan() == be.enrosed.sales.domain.SalesPaymentPlan.THIRD_TWO_THIRDS_PRODUCTION;
        List<String> paymentSchedule = new ArrayList<>();
        if (productionPlan && priced.totals().totalInclVat().signum() > 0) {
            var first = priced.totals().totalInclVat().divide(java.math.BigDecimal.valueOf(3), 2, java.math.RoundingMode.HALF_UP);
            paymentSchedule.add(text.get("productionStartPayment").formatted(DocumentFormat.eur(first)));
            paymentSchedule.add(text.get("productionCompletePayment").formatted(DocumentFormat.eur(priced.totals().totalInclVat().subtract(first))));
        }
        if (invoice && !creditNote) {
            iban = company.get().iban() == null || company.get().iban().isBlank()
                    ? "-" : company.get().iban();
            /* The claim is what must actually arrive: including VAT when charged. */
            java.math.BigDecimal claim = priced.totals().vatTreatment().isExempt()
                    ? priced.totals().total() : priced.totals().totalInclVat();
            /* The account copy claims the invoice's own amount: the claim before any receipt. */
            var receipts = options.includeReceipts() && incomingPayments != null && incomingPayments.isResolvable()
                    ? incomingPayments.get().summary(order, priced) : null;
            java.math.BigDecimal credit = claim.negate().max(java.math.BigDecimal.ZERO);
            java.math.BigDecimal overpaid = java.math.BigDecimal.ZERO;
            if (receipts != null) {
                claim = receipts.remainingEur(); credit = receipts.creditEur(); overpaid = receipts.overpaidEur();
                if (receipts.grossReceivedEur().signum() > 0) receivedAmount = DocumentFormat.eur(receipts.grossReceivedEur());
                if (receipts.refundedEur().signum() > 0) refundedAmount = DocumentFormat.eur(receipts.refundedEur());
            } else if (options.includeReceipts() && order.paidAt() != null) claim = java.math.BigDecimal.ZERO;
            claimAmount = DocumentFormat.eur(claim.max(java.math.BigDecimal.ZERO));
            /* A structured reference has its own unbroken line. Do not repeat it in flowing text. */
            paymentInstruction = credit.signum() > 0 ? text.get("paymentCredit").formatted(DocumentFormat.eur(credit))
                    : overpaid.signum() > 0 ? text.get("paymentOverpaid").formatted(DocumentFormat.eur(overpaid))
                    : claim.signum() <= 0 ? text.get("paymentSettled")
                    : draftNumber || (structured && "-".equals(iban)) ? null
                    : structured && productionPlan ? text.get("paymentToAccountByPlan").formatted(claimAmount, iban)
                    : structured ? text.get("paymentToAccount").formatted(claimAmount, dueDateText, iban)
                    : productionPlan ? text.get("paymentInstructionByPlan").formatted(claimAmount, iban, paymentReference)
                    : text.get("paymentInstruction").formatted(claimAmount, dueDateText, iban, paymentReference);
        }

        String html = quoteTemplate
                /* The preview of a concept reads "Concept" (in the document's language) where the number goes. */
                .data("order", draftNumber ? order.withNumber(text.get("draft")) : order)
                .data("priced", priced)
                .data("customer", customer)
                .data("portalUrl", portalUrl)
                .data("logo", brand.logoDataUri())
                .data("company", company.get())
                .data("footerText", company.get().footerFor(language))
                /* The order's own terms win; the customer's are the default. */
                .data("paymentText", productionPlan ? text.get("paymentPlanProduction") : be.enrosed.shared.PaymentTermsNames.translate(
                        order.paymentTermsOr(customer == null ? null : customer.paymentTerms()),
                        language))
                .data("t", text)
                /* What the load goes on, by every count: "Karren" on a Deense kar, else "Pallets" as always. */
                .data("loadUnits", loadUnits(order, text))
                .data("languageCode", language.code())
                .data("documentFooterSentence", text.get(!invoice ? "footer"
                        : legacyPaymentFooter ? "invoiceFooter" : "invoiceAmountFooter"))
                .data("termsSentence", text.get(invoice ? "invoiceTermsSentence" : "termsSentence"))
                .data("orderDateText", DocumentText.date(order.orderDate(), language))
                .data("validUntilText", DocumentText.date(order.validUntil(), language))
                /* An invoice never claims to "expire": it falls due. */
                .data("validUntilSentence", invoice ? "" : text.get("validUntilSentence")
                        .formatted(DocumentText.date(order.validUntil(), language)))
                .data("isInvoice", invoice)
                .data("creditNote", creditNote)
                .data("creditNoteFor", creditNoteFor)
                .data("creditReasonText", creditReasonText)
                .data("creditedNumber", creditedNumber)
                .data("creditAmountText", creditAmountText)
                .data("creditSentences", creditSentences)
                .data("grandTotalLabel", text.get(creditNote ? "creditNoteTotal" : advanceDocument ? "advanceAmount"
                        : finalInvoice ? "advanceBalance" : "total"))
                .data("documentExtras", documentExtras)
                .data("legacyDecimals", legacyDecimals)
                .data("finalInvoice", finalInvoice)
                .data("advanceDeductions", advanceDeductions)
                .data("finalGrossText", finalGrossText)
                .data("finalDeductedText", finalDeductedText)
                /* Belgian law asks a credit note to say the VAT goes back to the State, when VAT was charged at all. */
                .data("creditNoteVatMention", creditNote && priced.totals().vatRatePct() != null
                        && priced.totals().vatRatePct().signum() > 0 ? text.get("creditNoteVatMention") : null)
                .data("peppolNoticeText", text.get(creditNote ? "peppolNoticeCreditNote" : "peppolNotice"))
                .data("docLabel", docLabel)
                .data("partnerNote", partnerNote)
                .data("partnerDeal", order.isPartnerDeal())
                .data("agreementQuote", agreementQuote)
                .data("advanceInvoice", advanceDocument)
                .data("priceFreeProducts", priceFreeProducts)
                .data("displayDestination", cargo == null || cargo.delivery() == null
                        ? order.countryCode() : cargo.delivery().destinationCountry())
                .data("displayCartons", displayCartons)
                .data("displayPallets", displayPallets)
                .data("displayPieces", cargo == null ? null : cargo.totals().pieces())
                .data("totalWeightText", totalWeight)
                .data("cargoDeliveryWeekText", cargo == null || cargo.delivery() == null ? null
                        : DocumentText.week(cargo.delivery().deliveryWeek(), language))
                .data("cargoExpectedArrivalText", cargo == null || cargo.delivery() == null ? null
                        : DocumentText.date(cargo.delivery().expectedArrival(), language))
                .data("agreementAmount", agreementQuote
                        ? DocumentFormat.eur(advanceAgreement.agreedAmountEur()) : null)
                .data("advanceSchedule", agreementQuote ? advanceAgreement.rows().stream().map(row ->
                        new AdvanceRowView(row.label(), row.percentage() == null ? "-"
                                : row.percentage().stripTrailingZeros().toPlainString() + "%",
                                DocumentFormat.eur(row.amountEur()), DocumentText.date(row.dueDate(), language))).toList() : List.of())
                .data("advanceSettlementNotice", agreementQuote ? advanceAgreement.sharePct() == null
                        ? text.get("advanceAgreementSettlementUnspecified")
                        : text.get("advanceAgreementSettlement").formatted(advanceAgreement.sharePct().stripTrailingZeros().toPlainString()) : null)
                .data("customsLine", customsLine)
                .data("invoiceDeclarationText", declaration == null ? null : declaration.additionalText())
                .data("invoiceDeclarationReference", declaration == null ? null : declaration.referenceText())
                .data("explicitInvoiceDeclaration", declaration != null && declaration.legalMentionOverride() != null)
                .data("customerNote", customerNote)
                .data("orderNote", orderNote(order, options))
                .data("dueDateText", dueDateText)
                .data("paymentInstruction", paymentInstruction)
                .data("structuredReference", structured)
                .data("paymentReference", paymentReference)
                .data("iban", iban)
                .data("claimAmount", claimAmount)
                .data("receivedAmount", receivedAmount)
                .data("refundedAmount", refundedAmount)
                .data("paymentSchedule", paymentSchedule)
                /* Belgian B2B invoicing runs through Peppol; this paper copy
                   must say loudly that it is not the legal document. */
                .data("belgianInvoice", invoice && "BE".equalsIgnoreCase(order.countryCode()))
                /* The full terms ride along as the closing page: the linked
                   web page can change, the document in the mailbox cannot. */
                .data("termsText", options.includeTerms() ? company.get().termsFor(language) : null)
                .data("lines", lines)
                .data("totalCbmText", totalVolume)
                .data("includePhotos", options.includePhotos())
                .data("includeProductDetails", options.includeProductDetails())
                .data("includeLogistics", options.includeLogistics() && !plainDocument)
                .data("plainDocument", plainDocument)
                .data("plainFreight", plainFreight)
                .data("plainHandling", plainHandling)
                .data("serviceDocument", service)
                .data("includeTerms", options.includeTerms())
                .data("includePaymentDetails", options.includePaymentDetails())
                .data("showOuterCarton", options.showOuterCarton())
                .data("showBarcode", options.showBarcode())
                .data("hasDiscounts", hasLineDiscounts(priced))
                .data("freightPending", order.freight() == FreightState.TE_BEPALEN)
                .data("showProductVolume", advanceDocument || order.loadMode() == be.enrosed.sales.domain.LoadMode.LOOSE_CARTONS)
                .data("looseCartons", order.loadMode() == be.enrosed.sales.domain.LoadMode.LOOSE_CARTONS)
                .data("freightPerCbm", order.freightPricingStrategy()
                        == be.enrosed.sales.domain.FreightPricingStrategy.PER_CBM)
                .data("freightFixed", order.freightPricingStrategy()
                        == be.enrosed.sales.domain.FreightPricingStrategy.FIXED)
                .data("freightPickup", order.freightPricingStrategy()
                        == be.enrosed.sales.domain.FreightPricingStrategy.PICKUP)
                .data("effectivePallets", priced.totals().palletsManual() > 0
                        ? priced.totals().palletsManual() : priced.totals().palletsAutomatic())
                .data("vatLabel", priced.totals().vatTreatment().labelIn(language))
                .data("vatMention", declaration != null && declaration.legalMentionOverride() != null
                        ? declaration.legalMentionOverride() : priced.totals().vatTreatment().legalMentionIn(language))
                /* Dutch documents link to the Dutch terms; every other
                   language gets English - the only other version we maintain. */
                .data("termsUrl", portalBaseUrl + "/voorwaarden"
                        + (language == Language.NL ? "" : "?lang=en"))
                .data("loadPlan", loadPlanView(order, priced, loadPlan, language, text))
                .render();

        return new Document((draftNumber ? fileSafe(text.get("draft")) + (order.id() == null ? "" : "-" + order.id())
                : fileSafe(order.number())) + ".pdf", fonts.render(html), "application/pdf");
    }

    /** Older milestone invoices stored generated payment instructions beside the buyer's notes. */
    private String orderNote(SalesOrder order, SalesPdfOptions options) {
        String note = nonBlank(order.notes(), null);
        if (note == null || options.includePaymentDetails() || !order.isInvoice() || !order.isPartnerAdvance()
                || order.id() == null || advanceSchedules == null || !advanceSchedules.isResolvable()) return note;
        var row = advanceSchedules.get().forInvoice(order.id());
        if (row == null) return note;
        String percentage = row.percentage() == null ? "Vast bedrag"
                : row.percentage().stripTrailingZeros().toPlainString() + "%";
        String generated = "Voorschot · " + row.label() + ". " + percentage + " van het afgesproken voorschot. "
                + "Deze factuur betreft uitsluitend deze termijn; de eindafrekening volgt afzonderlijk.";
        if (note.equals(generated)) return null;
        if (note.startsWith(generated) && note.length() > generated.length()
                && Character.isWhitespace(note.charAt(generated.length())))
            return nonBlank(note.substring(generated.length()).strip(), null);
        return note;
    }

    /** One compact fact underneath a product title; labels are customer-language text. */
    /** One labelled product fact: parts that stay whole on the page, and a code on its own line. */
    public record ProductSpec(String label, List<String> parts, String code) {
        public ProductSpec(String label, String value) {
            this(label, value == null || value.isBlank() ? List.of() : List.of(value.strip()), null);
        }

        /** The row as one line of text, for callers and tests that read it that way. */
        public String value() {
            String joined = String.join(" · ", parts);
            if (code == null) return joined;
            return joined.isEmpty() ? code : joined + " · " + code;
        }
    }

    /** One advance invoice a slotfactuur deducted, as printed: amounts and how it was paid. */
    public record AdvanceDeductionView(String number, String date, String excl, String vat, String incl, String status) {}

    /** A deducted amount reads negative; a zero (no VAT on an intra-EU advance) stays a plain zero. */
    static String deducted(java.math.BigDecimal amount) {
        return amount == null || amount.signum() == 0 ? DocumentFormat.eur(java.math.BigDecimal.ZERO) : "- " + DocumentFormat.eur(amount);
    }

    /** "betaald op 03/04/2026", the receipts so far with "nog open", or just "nog open". */
    static String advancePaymentText(be.enrosed.sales.application.SalesAdvanceBillingService.AdvanceDeduction advance,
                                     Language language, Map<String, String> text) {
        if (advance.paidOn() != null) return text.get("advancePaidOn").formatted(DocumentText.date(advance.paidOn(), language));
        List<String> received = advance.receipts() == null ? List.of() : advance.receipts().stream()
                .filter(receipt -> receipt.amountEur() != null && receipt.amountEur().signum() > 0)
                .map(receipt -> DocumentText.date(receipt.receivedOn(), language) + " (" + DocumentFormat.eur(receipt.amountEur()) + ")")
                .toList();
        if (received.isEmpty()) return text.get("advanceOpen");
        return text.get("advancePaidOn").formatted(String.join(", ", received)) + " · " + text.get("advanceOpen");
    }

    /** Frozen quotation milestones; never projected from a later container schedule. */
    public record AdvanceRowView(String label, String percentage, String amount, String dueDate) {}

    /** Print projection: commercial values stay frozen, catalogue presentation stays tidy. */
    public record LineView(PricedOrder.Line commercial, String title, String variantText,
                           String description, List<ProductSpec> productSpecs,
                           String photoDataUri, int palletPositions, String skuText,
                           String deliveryText, int quantity, Integer cartons, String volumeText,
                           boolean unavailable, String requestedQuantityText, UnitView units) {
        public LineView(PricedOrder.Line commercial, String title, String variantText,
                        String description, List<ProductSpec> productSpecs, String photoDataUri,
                        int palletPositions, String skuText, String deliveryText, int quantity,
                        Integer cartons, String volumeText, boolean unavailable, String requestedQuantityText) {
            this(commercial, title, variantText, description, productSpecs, photoDataUri,
                    palletPositions, skuText, deliveryText, quantity, cartons, volumeText,
                    unavailable, requestedQuantityText, null);
        }
    }

    /** Explanatory units only; never a replacement for the priced line or its financial values. */
    public record UnitView(String quantityLabel, List<String> quantityDetails, String priceLabel,
                           String primaryPrice, String secondaryPrice, String secondaryPriceLabel) {}

    /**
     * The quantity and price wording of one line. A product packed in a display
     * leads with what one full display costs, as every other channel does:
     * "€ 60,00 per display" when it is priced per display, "€ 31,60 per display
     * van 8 bowls" when it is priced per bowl. The piece price follows as
     * explanation ("€ 3,95 per bowl", "≈ € 5,00 per bowl"), and the quantity
     * details (displays, bowls outside a display) keep Aantal × Prijs readable.
     * Plain pieces print the line's own price "per bowl".
     */
    static UnitView unitView(Packaging packaging, int quantity, java.math.BigDecimal unitPrice,
                             Language language, Map<String, String> text) {
        return unitView(packaging, quantity, unitPrice, language, text, false);
    }

    /**
     * @param legacyDecimals the document left before LEGACY_UNTIL: it renders again with the three-decimal
     *                       prices it was sent with. Otherwise every price reads two decimals, rounded up,
     *                       with "≈ " where quantity x price is not exactly what it reads.
     */
    static UnitView unitView(Packaging packaging, int quantity, java.math.BigDecimal unitPrice,
                             Language language, Map<String, String> text, boolean legacyDecimals) {
        if (SalesUnitText.unknownBasis(packaging)) {
            return unknownUnits(text);
        }
        String unit = SalesUnitText.unitKey(packaging);
        boolean displayBasis = SalesUnitText.displayBasis(packaging);
        Integer pieces = packaging != null && packaging.kind() == PackagingKind.DISPLAY
                ? packaging.piecesPerUnit() : null;
        boolean set = pieces != null && pieces > 1;
        String quantityLabel = displayBasis
                ? text.get("salesDisplayUnits") : UnitNames.noun(unit, quantity, language);
        String priceLabel = displayBasis
                ? text.get("salesPricePerDisplay") : UnitNames.per(unit, language);
        List<String> details = new ArrayList<>();
        String primaryPrice = null;
        String secondaryPrice = null;
        String secondaryPriceLabel = null;
        if (set && quantity >= 0) {
            var numbers = java.text.NumberFormat.getIntegerInstance(language.locale());
            if (displayBasis) {
                details.add(text.get("salesTotalUnits").formatted(
                        UnitNames.count(unit, (long) quantity * pieces, language)));
            } else {
                int displays = quantity / pieces;
                int remainder = quantity % pieces;
                if (displays > 0 || remainder == 0) {
                    details.add(text.get("salesDisplayCount").formatted(numbers.format(displays)));
                }
                if (remainder > 0) {
                    details.add(text.get("salesLooseUnits").formatted(
                            UnitNames.count(unit, remainder, language)));
                }
            }
            details.add(text.get("salesUnitsPerDisplay").formatted(UnitNames.count(unit, pieces, language)));
            if (unitPrice != null) {
                var factor = java.math.BigDecimal.valueOf(pieces);
                if (legacyDecimals && displayBasis) {
                    primaryPrice = DocumentFormat.legacyUnit(unitPrice);
                    var pieceAmount = unitPrice.divide(factor, 12, java.math.RoundingMode.HALF_UP);
                    var shown = pieceAmount.setScale(3, java.math.RoundingMode.HALF_UP);
                    boolean approximate = shown.multiply(factor).compareTo(unitPrice) != 0;
                    secondaryPrice = (approximate ? "≈ " : "") + DocumentFormat.legacyUnit(shown);
                    secondaryPriceLabel = UnitNames.per(unit, language);
                } else if (legacyDecimals) {
                    primaryPrice = DocumentFormat.legacyUnit(unitPrice.multiply(factor));
                    priceLabel = text.get("salesPricePerDisplayOf")
                            .formatted(UnitNames.count(unit, pieces, language));
                    var shown = unitPrice.setScale(3, java.math.RoundingMode.HALF_UP);
                    boolean approximate = shown.compareTo(unitPrice) != 0;
                    secondaryPrice = (approximate ? "≈ " : "") + DocumentFormat.legacyUnit(shown);
                    secondaryPriceLabel = UnitNames.per(unit, language);
                } else if (displayBasis) {
                    primaryPrice = DocumentFormat.approxUnit(unitPrice);
                    /* The piece price of a display price, rounded up to the cent; "≈" when the
                       display is not exactly that many times that piece price. */
                    var shown = DocumentFormat.cents(unitPrice.divide(factor, 12, java.math.RoundingMode.HALF_UP));
                    boolean approximate = shown.multiply(factor).compareTo(unitPrice) != 0;
                    secondaryPrice = (approximate ? "≈ " : "") + DocumentFormat.unit(shown);
                    secondaryPriceLabel = UnitNames.per(unit, language);
                } else {
                    primaryPrice = DocumentFormat.approxUnit(unitPrice.multiply(factor));
                    priceLabel = text.get("salesPricePerDisplayOf")
                            .formatted(UnitNames.count(unit, pieces, language));
                    secondaryPrice = DocumentFormat.approxUnit(unitPrice);
                    secondaryPriceLabel = UnitNames.per(unit, language);
                }
            }
        }
        return new UnitView(quantityLabel, List.copyOf(details), priceLabel, primaryPrice,
                secondaryPrice, secondaryPriceLabel);
    }

    /**
     * Whether this quote or invoice reads as documents did before LEGACY_UNTIL, with three-decimal piece
     * prices. The PDF is rendered again on every download, so a document that left concept before then
     * keeps the figures it was sent with. The moment is LeftConcept's, the same that decides the price
     * of its catalogue lines; a concept reads by the rule of now.
     */
    private boolean leftBeforeTwoDecimals(SalesOrder order) {
        if (order.status() == null || order.status() == be.enrosed.sales.domain.QuoteStatus.CONCEPT)
            return be.enrosed.sales.domain.LeftConcept.beforeTwoDecimals(null);
        List<be.enrosed.sales.domain.QuoteEvent> history = order.id() != null && events != null && events.isResolvable()
                ? events.get().findByOrder(order.id()) : List.of();
        return be.enrosed.sales.domain.LeftConcept.beforeTwoDecimals(be.enrosed.sales.domain.LeftConcept.moment(order, history));
    }

    private static UnitView unknownUnits(Map<String, String> text) {
        return new UnitView(text.get("salesQuantityUnits"), List.of(), text.get("salesUnitPrice"), null, null, null);
    }

    private List<LineView> lineViews(SalesOrder order, PricedOrder priced, Language language,
                                     Map<String, String> text, SalesPdfOptions options, boolean legacyDecimals) {
        List<LineView> result = new ArrayList<>();
        Map<String, String> imageCache = new LinkedHashMap<>();
        /* A partner reads the container's own names and codes, like the purchase order, not the shop's. */
        boolean internalNames = order.isPartnerDeal();
        for (PricedOrder.Line line : priced.lines()) {
            Product product = product(line.productId());
            String title = product == null
                    ? cleanFallbackTitle(line.customerDescription())
                    : internalNames
                            ? nonBlank(product.name(), nonBlank(product.nameIn(language), cleanFallbackTitle(line.customerDescription())))
                            : nonBlank(product.nameIn(language), cleanFallbackTitle(line.customerDescription()));
            String variant = product == null || !options.includeProductDetails() ? null : internalNames
                    ? joinDetails(product.colourIn(Language.NL), product.variantSize())
                    : joinDetails(product.colourIn(language), product.variantSize());
            String description = product == null || !options.includeProductDetails() || internalNames
                    ? null : distinctDescription(product.descriptionIn(language), title);
            List<ProductSpec> details = product == null
                    ? List.of() : productSpecs(product, language, text, options);
            String photo = options.includePhotos() ? productImage(product, imageCache) : null;
            String sku = options.includeProductDetails() || internalNames ? nonBlank(line.sku(), null) : null;
            String delivery = !line.unavailable() && options.includeLogistics() ? deliveryTextOf(line, language, text) : null;
            UnitView units = unitView(product == null ? null : product.packaging(), line.quantity(),
                    line.unitPrice(), language, text, legacyDecimals);
            String requested = line.unavailable() && line.requestedQuantity() != null && line.requestedQuantity() > 0
                    ? text.get("salesRequestedUnits").formatted(SalesUnitText.quantity(
                            product == null ? null : product.packaging(), line.requestedQuantity(), language))
                    : null;
            /* The pallets of the automatic layout that carry the product, as the total counts them;
               under the strict rule exactly its own pallets. */
            result.add(new LineView(line, title, variant, description, details, photo,
                    order.palletPositionsForProduct(line.productId(), priced.totals().autoPalletsCarrying(line.productId())),
                    sku, delivery,
                    line.quantity(), line.cartons(), DocumentFormat.cbm(line.cbm()), line.unavailable(), requested,
                    units));
        }
        /* Grouped as the ERP's screens show them (Emre, 2026-12-11: "gegroepeerd op category op product en op
           kleur"), not in the order the lines were typed in. A stable sort: what has no place keeps its order last. */
        Map<Long, Integer> ranks = catalogueRanks(priced.lines().stream().map(PricedOrder.Line::productId).toList());
        result.sort(java.util.Comparator.comparingInt(view -> view.commercial() == null || view.commercial().productId() == null
                ? Integer.MAX_VALUE : ranks.getOrDefault(view.commercial().productId(), Integer.MAX_VALUE)));
        return List.copyOf(result);
    }

    /** Container contents describe the goods, without adding a second financial or stock claim. */
    private List<LineView> advanceLineViews(be.enrosed.sales.application.PartnerAdvanceContents.Snapshot cargo,
                                          Language language, Map<String, String> text, SalesPdfOptions options) {
        Map<String, String> imageCache = new LinkedHashMap<>();
        return cargo.lines().stream().map(item -> {
            Product product = product(item.productId());
            // New snapshots freeze printable specifications with the cargo. Older snapshots only have
            // names/quantities: their optional specifications come from the available product fiche.
            var specs = item.productDetails() != null ? productSpecs(item.productDetails(), language, text, options)
                    : product == null ? List.<ProductSpec>of() : productSpecs(product, language, text, options);
            return new LineView(null, nonBlank(item.productName(), nonBlank(item.sku(), "-")), null, null,
                    specs,
                    options.includePhotos() ? productImage(product, imageCache) : null,
                    0, nonBlank(item.sku(), null), null, item.quantity(), item.cartons(), DocumentFormat.cbm(item.cbm()), false, null,
                    item.productDetails() == null ? unknownUnits(text)
                            : unitView(item.productDetails().packaging(), item.quantity(), null, language, text));
        }).toList();
    }

    /** A document number as a file name: partner/2026/003 becomes partner-2026-003. */
    static String fileSafe(String number) {
        return number == null ? "document" : number.replaceAll("[/\\\\:*?\"<>|]", "-");
    }

    /** The sentence with the container's number in it; without a number the sentence simply drops it. */
    static String partnerNote(String pattern, String number) {
        if (pattern == null) return null;
        if (number == null || number.isBlank()) return pattern.replace("%s ", "").replace(" %s", "").replace("%s", "");
        return pattern.formatted(number);
    }

    /**
     * "container PO-2026-011" in the document language, or just the name when
     * our own name already says container ("container/2026/002"), so the
     * sentence never reads "container container/2026/002". Without a name the
     * translated word stands alone.
     */
    static String containerPhrase(String pattern, String name) {
        String clean = name == null ? "" : name.strip();
        if (clean.regionMatches(true, 0, "container", 0, "container".length())) return clean;
        if (pattern == null || pattern.isBlank()) return clean;
        return pattern.formatted(clean).strip();
    }

    /** The container's name for the partner note (alias, else number); empty when purchasing cannot be asked. */
    private String partnerContainerName(SalesOrder order) {
        if (order.partnerPurchaseOrderId() != null && purchaseOrders != null && purchaseOrders.isResolvable()) {
            try {
                return purchaseOrders.get().get(order.partnerPurchaseOrderId()).displayName();
            } catch (Exception ignored) {
                /* A container that is gone still leaves a readable sentence. */
            }
        }
        return "";
    }

    private Product product(Long productId) {
        if (productId == null || products == null || !products.isResolvable()) return null;
        try {
            return products.get().get(productId);
        } catch (Exception ignored) {
            return null;
        }
    }

    private String productImage(Product product, Map<String, String> cache) {
        if (product == null || product.photoForSalesDocument() == null || imageEncoder == null
                || !imageEncoder.isResolvable() || products == null || !products.isResolvable()) {
            return null;
        }
        String storageKey = product.photoForSalesDocument().storageKey();
        if (storageKey == null || storageKey.isBlank()) return null;
        String encoded = cache.computeIfAbsent(storageKey, key -> {
            Supplier<String> drawn = () -> {
                try (var input = products.get().photoData(key)) {
                    String data = imageEncoder.get().encodeContained(
                            input.readAllBytes(), 240, 240, java.awt.Color.WHITE);
                    return data == null ? "" : data;
                } catch (Exception ignored) {
                    return "";
                }
            };
            return photoCache != null && photoCache.isResolvable() ? photoCache.get().get("sales-240:" + key, drawn) : drawn.get();
        });
        return encoded.isBlank() ? null : encoded;
    }

    private static List<ProductSpec> productSpecs(Product product, Language language,
                                                  Map<String, String> text, SalesPdfOptions options) {
        return productSpecs(new ProductDetails(product.dimensions(), product.packaging(), product.carton(),
                product.barcodes(), product.canonicalBarcode()), language, text, options);
    }

    private static List<ProductSpec> productSpecs(ProductDetails product, Language language,
                                                  Map<String, String> text, SalesPdfOptions options) {
        List<ProductSpec> details = new ArrayList<>();
        /* One row per thing you can hold - product, packaging, master carton -
           each reading sizes, count, volume, weight and, on its own line, the
           barcode, as on the purchase order. */
        boolean facts = options.includeProductDetails();
        String pieceBarcode = options.showBarcode() ? firstNonBlank(product.canonicalBarcode(),
                product.barcodes() == null ? null : product.barcodes().inner()) : null;
        addSpec(details, text.get("product"),
                parts(facts ? dimensions(product.dimensions()) : null,
                        facts ? weightText(product.dimensions()) : null),
                eanText(pieceBarcode));

        if (facts && product.packaging() != null && product.packaging().isPresent()) {
            String packagingLabel = product.packaging().kind() == PackagingKind.GIFT_BOX
                    ? text.get("giftPackaging") : text.get("displayPackaging");
            addSpec(details, packagingLabel,
                    parts(dimensions(product.packaging().dimensions()),
                            product.packaging().unitPieces() > 1
                                    ? UnitNames.count(product.packaging().unitKey(),
                                            product.packaging().unitPieces(), language) : null,
                            weightText(product.packaging().dimensions())),
                    options.showBarcode() ? eanText(product.packaging().barcode()) : null);
        }

        if (options.showOuterCarton() && product.carton() != null) {
            int cartonUnits = product.carton().piecesPerCarton();
            String cartonContents = SalesUnitText.cartonContents(product.packaging(), cartonUnits, language);
            addSpec(details, text.get("catalogCarton"),
                    parts(dimensions(product.carton().dimensions()),
                            cartonContents,
                            DocumentFormat.cbm(product.carton().cbm()),
                            DocumentFormat.kg(product.carton().weightKg())),
                    options.showBarcode()
                            ? eanText(product.barcodes() == null ? null : product.barcodes().outer()) : null);
        }
        return List.copyOf(details);
    }

    private static void addSpec(List<ProductSpec> target, String label, List<String> parts, String code) {
        if (parts.isEmpty() && code == null) return;
        target.add(new ProductSpec(nonBlank(label, "Detail"), parts, code));
    }

    /** The non-blank values, each kept whole on the page. */
    private static List<String> parts(String... values) {
        List<String> result = new ArrayList<>();
        for (String value : values) if (value != null && !value.isBlank()) result.add(value.strip());
        return List.copyOf(result);
    }

    /** "0,8 kg" for the thing these sizes describe, or null without a weight. */
    private static String weightText(Dimensions dimensions) {
        return dimensions == null ? null : DocumentFormat.kg(dimensions.weightKg());
    }

    /** "EAN 8712345678906", or null without a barcode. */
    private static String eanText(String barcode) {
        return barcode == null || barcode.isBlank() ? null : "EAN " + barcode.strip();
    }

    private static String dimensions(Dimensions dimensions) {
        if (dimensions == null) return null;
        String label = dimensions.label();
        if (label == null || label.isBlank()) return null;
        int separator = label.indexOf(':');
        return separator < 0 ? label : label.substring(separator + 1).strip();
    }

    private static String distinctDescription(String description, String title) {
        if (description == null || description.isBlank()
                || description.strip().equalsIgnoreCase(nonBlank(title, "").strip())) return null;
        return description.strip();
    }

    static String cleanFallbackTitle(String value) {
        if (value == null || value.isBlank()) return "-";
        String cleaned = value.replaceAll(
                "(?i)\\s*-\\s*B\\s*[×x]\\s*D\\s*[×x]\\s*H\\s*:\\s*.*?\\s*cm(?=\\s*-|$)", "");
        return cleaned.replaceAll("\\s+-\\s+-\\s+", " - ").strip();
    }

    static boolean hasLineDiscounts(PricedOrder priced) {
        return priced != null && priced.lines() != null && priced.lines().stream().anyMatch(line ->
                line.discountPct() != null && line.discountPct().signum() > 0);
    }

    private static String joinDetails(String... values) {
        List<String> present = new ArrayList<>();
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.isBlank()) present.add(value.strip());
            }
        }
        return present.isEmpty() ? null : String.join(" · ", present);
    }

    private static String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first.strip()
                : second == null || second.isBlank() ? null : second.strip();
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    /** "vanaf 19/08/2026", "week 42 (12/10 - 18/10/2026)" of "in overleg". */
    private static String deliveryTextOf(PricedOrder.Line line, Language language,
                                         Map<String, String> text) {
        if (line.inStock() && line.deliveryDate() != null) {
            return text.get("from") + " "
                    + DocumentText.date(java.time.LocalDate.parse(line.deliveryDate()), language);
        }
        if (line.deliveryWeek() != null && !line.deliveryWeek().isBlank()) {
            return DocumentText.week(line.deliveryWeek(), language);
        }
        return text.get("toBeAgreed");
    }
    @Override
    public Document packingSlip(PackingSlip slip) {
        return packingSlip(slip, SalesPdfOptions.forPackingSlip(false, false));
    }

    @Override
    public Document packingSlip(PackingSlip slip, SalesPdfOptions requestedOptions) {
        SalesPdfOptions options = requestedOptions == null
                ? SalesPdfOptions.forPackingSlip(false, false) : requestedOptions;
        byte[] pdf = options.packingSlipPlain() ? onFewestPages(slip, options) : packingSlipPdf(slip, options, 0);
        return new Document(fileSafe(slip.order().number()) + "-pakbon.pdf", pdf,
                "application/pdf");
    }

    /** How tightly the pakbon without pallets may be set: 0 as always, 1 and 2 with smaller photos, 3 without any. */
    private static final int TIGHTEST_SLIP = 3;

    /**
     * The pakbon without pallets belongs on one page (2026-12-15): it is set as always while that fits, else
     * tighter. A list too long for one page even then takes the roomiest setting with the fewest pages.
     */
    private byte[] onFewestPages(PackingSlip slip, SalesPdfOptions options) {
        byte[] best = null;
        int fewest = Integer.MAX_VALUE;
        for (int density = 0; density <= TIGHTEST_SLIP && fewest > 1; density++) {
            byte[] pdf = packingSlipPdf(slip, options, density);
            int pages = pageCount(pdf);
            if (pages < fewest) {
                best = pdf;
                fewest = pages;
            }
        }
        return best;
    }

    private byte[] packingSlipPdf(PackingSlip slip, SalesPdfOptions options, int density) {
        String html = packingSlipHtml(slip, options, density);
        return options.packingSlipV2() ? brandFonts.render(html) : fonts.render(html);
    }

    private static int pageCount(byte[] pdf) {
        try (org.apache.pdfbox.pdmodel.PDDocument document = org.apache.pdfbox.Loader.loadPDF(pdf)) {
            return document.getNumberOfPages();
        } catch (java.io.IOException unreadable) {
            throw new java.io.UncheckedIOException(unreadable);
        }
    }

    /** Package-visible so the locale contract can be tested before PDF conversion. */
    String packingSlipHtml(PackingSlip slip) {
        return packingSlipHtml(slip, SalesPdfOptions.forPackingSlip(false, false));
    }

    /** Package-visible so optional product-data output remains independently testable. */
    String packingSlipHtml(PackingSlip slip, SalesPdfOptions requestedOptions) {
        return packingSlipHtml(slip, requestedOptions, 0);
    }

    private String packingSlipHtml(PackingSlip slip, SalesPdfOptions requestedOptions, int density) {
        SalesPdfOptions options = requestedOptions == null
                ? SalesPdfOptions.forPackingSlip(false, false) : requestedOptions;
        Language slipLanguage = slip.slipLanguage();
        Map<String, String> text = DocumentText.of(slipLanguage);
        boolean kar = slip.order() != null && slip.order().onKar();
        return (options.packingSlipV2() ? packingSlipV2Template : packingSlipTemplate)
                .data("slip", slip)
                .data("logo", brand.logoDataUri())
                .data("company", company.get())
                .data("lang", slipLanguage.code())
                .data("date", DocumentText.date(java.time.LocalDate.now(), slipLanguage))
                .data("t", text)
                /* A Deense kar's slip counts karren and names what is on none of them; a pallet's as always. */
                .data("loadUnits", text.get(kar ? "karren" : "pallets"))
                .data("notOnLoad", text.get(kar ? "notOnKar" : "notOnPallet"))
                /* "Per pallet een blad": an overview, then a page per pallet; without any pallet the usual slip. */
                .data("perPallet", options.packingSlipPerPallet() && slip.pallets() != null && !slip.pallets().isEmpty())
                .data("onlyThisUnit", text.get(kar ? "onlyThisKar" : "onlyThisPallet"))
                /* The body classes of the one-page list: none as always, else "tight" and its step. */
                .data("fit", density == 0 ? "" : "tight fit-" + density)
                .data("showOuterCarton", options.showOuterCarton())
                .data("showBarcode", options.showBarcode())
                /* v2 prints a small photo per line: the product's sales photo, the one the quote shows. */
                .data("photos", options.packingSlipV2() && density < TIGHTEST_SLIP ? packingPhotos(slip) : Map.of())
                .render();
    }

    /** The photo per product on the slip, as a data URI; a product without one is left out. */
    private Map<Long, String> packingPhotos(PackingSlip slip) {
        Map<Long, String> photos = new java.util.HashMap<>();
        Map<String, String> imageCache = new LinkedHashMap<>();
        List<PackingItem> items = new ArrayList<>();
        if (slip.pallets() != null) slip.pallets().forEach(pallet -> items.addAll(pallet.items()));
        if (slip.loose() != null) items.addAll(slip.loose());
        for (PackingItem item : items) {
            Long id = item.productId();
            if (id == null || photos.containsKey(id)) continue;
            String photo = productImage(product(id), imageCache);
            if (photo != null) photos.put(id, photo);
        }
        return photos;
    }

    /** The word next to every load count: "Karren" on a Deense kar, else the "Pallets" every document always printed. */
    private static String loadUnits(SalesOrder order, Map<String, String> text) {
        return text.get(order.onKar() ? "karren" : "pallets");
    }

    /* ---- load plan in 3D (2026-12-11) ------------------------------------------------------------ */

    /** The load plan page: one line of figures and the pictures, two to a row (one large when there is one). */
    public record LoadPlanView(String summary, boolean single, List<List<LoadCardView>> rows) {}

    /**
     * One picture: its head ("Pallet 2 van 4", "Pallet 3 – 17 van 33" for a run loaded alike, an own name with
     * "2 van 4"), {@code countText} "15 ×" for a run, the facts (height, omdozen) and what stands on it.
     */
    public record LoadCardView(String image, String heading, String countText, String fillText, String facts,
                               List<String> contents) {}

    /** Null without a plan: the template prints no page then. */
    private LoadPlanView loadPlanView(SalesOrder order, PricedOrder priced, LoadPlan plan, Language language,
                                      Map<String, String> text) {
        if (plan == null || plan.units().isEmpty()) return null;
        boolean internalNames = order.isPartnerDeal();
        Map<Long, String> names = new LinkedHashMap<>();
        Map<Long, Integer> lineOrder = new LinkedHashMap<>();
        Map<Long, String> familyNames = colourNamedFamilies(priced, language, internalNames);
        /* Each pallet's list in the order the document's lines print: category, range, colour. */
        Map<Long, Integer> ranks = catalogueRanks(priced.lines().stream().map(PricedOrder.Line::productId).toList());
        for (PricedOrder.Line line : priced.lines()) {
            if (line.productId() == null || names.containsKey(line.productId())) continue;
            lineOrder.put(line.productId(), ranks.getOrDefault(line.productId(), Integer.MAX_VALUE - 1));
            Product product = product(line.productId());
            String fallback = cleanFallbackTitle(line.customerDescription());
            String title = product == null ? fallback : internalNames
                    ? nonBlank(product.name(), nonBlank(product.nameIn(language), fallback))
                    : nonBlank(product.nameIn(language), fallback);
            String variant = product == null ? null : internalNames
                    ? joinDetails(product.colourIn(Language.NL), product.variantSize())
                    : joinDetails(product.colourIn(language), product.variantSize());
            /* A product named by its colour alone ("Rood", in French many are "Rouge") reads by its family's name
               with the colour after it, as the v2 pakbon does; without a family it does not print the colour twice. */
            String name = nonBlank(title, "-");
            if (product != null && colourNamed(product, name, language, internalNames)) {
                String family = product.familyId() == null ? null : familyNames.get(product.familyId());
                if (family != null) name = family;
                else variant = joinDetails(product.variantSize());
            }
            names.put(line.productId(), variant == null || variant.isBlank() ? name : name + " · " + variant);
        }
        String total = Integer.toString(plan.total());
        String boxesWord = text.get("portalBoxes");
        int cartonsAll = 0;
        List<LoadCardView> cards = new ArrayList<>();
        for (LoadPlanUnit unit : plan.units()) {
            List<Integer> positions = unit.positions();
            String heading;
            if (positions.size() == 1) {
                String n = Integer.toString(positions.get(0));
                String label = unit.labels().isEmpty() ? "" : unit.labels().get(0);
                var automatic = be.enrosed.sales.domain.OrderPallet.AUTOMATIC_LABEL.matcher(label);
                heading = label.isBlank() ? text.get(plan.kar() ? "karOf" : "palletOf").formatted(n, total)
                        : automatic.matches() ? text.get("Kar".equals(automatic.group(1)) ? "karOf" : "palletOf").formatted(n, total)
                        : label + " · " + text.get("unitPosition").formatted(n, total);
            } else {
                heading = text.get(plan.kar() ? "karOf" : "palletOf").formatted(ranges(positions), total);
            }
            int cartons = unit.items().stream().mapToInt(LoadPlanItem::cartons).sum();
            cartonsAll += cartons * positions.size();
            List<String> facts = new ArrayList<>();
            if (unit.heightCm() != null) facts.add(text.get("loadHeight") + " " + unit.heightCm() + " cm");
            if (cartons > 0) facts.add(cartons + " " + (cartons == 1 ? text.get("loadPlanCarton") : boxesWord));
            List<String> contents = unit.items().stream()
                    .sorted(java.util.Comparator.comparingInt(item -> lineOrder.getOrDefault(item.productId(), Integer.MAX_VALUE)))
                    .map(item -> item.cartons() + " × " + names.getOrDefault(item.productId(), "-"))
                    .toList();
            String fill = unit.fillPct() == null ? null : text.get("loadPlanFill").formatted(unit.fillPct());
            cards.add(new LoadCardView(unit.image(), heading, positions.size() > 1 ? positions.size() + " ×" : null,
                    fill, String.join(" · ", facts), contents));
        }
        List<String> summary = new ArrayList<>();
        summary.add(loadUnits(order, text) + ": " + total);
        if (cartonsAll > 0) summary.add(text.get("cartons") + ": " + cartonsAll);
        if (plan.lengthCm() != null && plan.widthCm() != null)
            summary.add(decimal(plan.lengthCm(), language) + " × " + decimal(plan.widthCm(), language) + " cm");
        List<List<LoadCardView>> rows = new ArrayList<>();
        for (int i = 0; i < cards.size(); i += 2) rows.add(cards.subList(i, Math.min(cards.size(), i + 2)));
        return new LoadPlanView(String.join("  ·  ", summary), cards.size() == 1, List.copyOf(rows));
    }

    /** The product's name is its colour, nothing else. */
    private static boolean colourNamed(Product product, String name, Language language, boolean internalNames) {
        String colour = internalNames ? product.colourIn(Language.NL) : product.colourIn(language);
        return colour != null && !colour.isBlank() && name != null && colour.strip().equalsIgnoreCase(name.strip());
    }

    /** Family names (in the document's language) of the products whose own name is only their colour. */
    private Map<Long, String> colourNamedFamilies(PricedOrder priced, Language language, boolean internalNames) {
        if (families == null || !families.isResolvable()) return Map.of();
        java.util.Set<Long> familyIds = new java.util.HashSet<>();
        for (PricedOrder.Line line : priced.lines()) {
            Product product = product(line.productId());
            if (product == null || product.familyId() == null) continue;
            String own = internalNames ? nonBlank(product.name(), product.nameIn(language)) : product.nameIn(language);
            if (colourNamed(product, own, language, internalNames)) familyIds.add(product.familyId());
        }
        if (familyIds.isEmpty()) return Map.of();
        Map<Long, String> found = new java.util.HashMap<>();
        try {
            for (var family : families.get().findByIds(familyIds)) {
                String name = family.nameIn(internalNames ? Language.NL : language);
                if (family.id() != null && name != null && !name.isBlank()) found.put(family.id(), name.strip());
            }
        } catch (RuntimeException unreadable) {
            /* the load plan then prints the products' own names */
        }
        return found;
    }

    /**
     * Each product's place as the ERP's screens group a document's lines (sales-product-line-groups.ts through
     * product-picker-family-groups.ts): the category in its place (position, then name; none last), the product
     * range (the family's place, then its name; a product without a family after the ranges, by its name), then the
     * colour or size within the range (variant position, colour key, size, SKU). Products not found get no place.
     */
    private Map<Long, Integer> catalogueRanks(List<Long> productIds) {
        List<Product> found = new ArrayList<>();
        for (Long id : new java.util.LinkedHashSet<>(productIds)) {
            Product product = id == null ? null : product(id);
            if (product != null && product.id() != null) found.add(product);
        }
        if (found.isEmpty()) return Map.of();
        Map<Long, Integer> categoryRank = new java.util.HashMap<>();
        if (categories != null && categories.isResolvable()) {
            try {
                int index = 0;
                for (var category : categories.get().list()) if (category.id() != null) categoryRank.put(category.id(), index++);
            } catch (RuntimeException unreadable) {
                /* without the categories' places the ranges still group */
            }
        }
        Map<Long, be.enrosed.catalog.application.port.out.CatalogFamilyReader.Family> familyById = new java.util.HashMap<>();
        java.util.Set<Long> familyIds = new java.util.HashSet<>();
        for (Product product : found) if (product.familyId() != null) familyIds.add(product.familyId());
        if (!familyIds.isEmpty() && families != null && families.isResolvable()) {
            try {
                for (var family : families.get().findByIds(familyIds)) if (family.id() != null) familyById.put(family.id(), family);
            } catch (RuntimeException unreadable) {
                /* the products then group by their own names */
            }
        }
        java.text.Collator collator = java.text.Collator.getInstance(java.util.Locale.forLanguageTag("nl"));
        collator.setStrength(java.text.Collator.SECONDARY);
        java.util.Comparator<String> text = (left, right) -> collator.compare(left == null ? "" : left.strip(), right == null ? "" : right.strip());
        java.util.Comparator<String> emptyLast = (left, right) -> {
            boolean leftEmpty = left == null || left.isBlank();
            boolean rightEmpty = right == null || right.isBlank();
            if (leftEmpty != rightEmpty) return leftEmpty ? 1 : -1;
            return text.compare(left, right);
        };
        java.util.function.Function<Product, be.enrosed.catalog.application.port.out.CatalogFamilyReader.Family> family =
                product -> product.familyId() == null ? null : familyById.get(product.familyId());
        java.util.Comparator<Product> order = java.util.Comparator
                .comparingInt((Product product) -> {
                    var range = family.apply(product);
                    Long category = range != null && range.categoryId() != null ? range.categoryId() : product.categoryId();
                    return category == null ? Integer.MAX_VALUE : categoryRank.getOrDefault(category, Integer.MAX_VALUE);
                })
                .thenComparingInt(product -> family.apply(product) == null ? Integer.MAX_VALUE : family.apply(product).productPosition())
                .thenComparing(product -> family.apply(product) == null ? product.name() : family.apply(product).name(), text)
                /* Two ranges of the same name stay apart. */
                .thenComparingLong(product -> family.apply(product) == null ? -product.id() : family.apply(product).id())
                .thenComparingInt(Product::variantPosition)
                .thenComparing(PdfQuoteRenderer::variantKey, emptyLast)
                .thenComparing(Product::variantSize, emptyLast)
                .thenComparing(Product::sku, emptyLast);
        found.sort(order);
        Map<Long, Integer> ranks = new java.util.HashMap<>();
        for (Product product : found) ranks.putIfAbsent(product.id(), ranks.size());
        return ranks;
    }

    /** The colour within a range as the screens sort it: the canonical variant key without the family's, else the colour. */
    private static String variantKey(Product product) {
        String canonical = product.canonicalVariantKey() == null ? "" : product.canonicalVariantKey().strip();
        if (!canonical.isEmpty()) {
            String familyKey = product.familyKey() == null ? "" : product.familyKey().strip();
            return !familyKey.isEmpty() && canonical.startsWith(familyKey + "-") ? canonical.substring(familyKey.length() + 1) : canonical;
        }
        return product.colour() == null ? null : product.colour().strip();
    }

    /** 3, 4, 5, 9 → "3 – 5, 9". */
    static String ranges(List<Integer> positions) {
        List<Integer> sorted = positions.stream().sorted().toList();
        List<String> parts = new ArrayList<>();
        int i = 0;
        while (i < sorted.size()) {
            int from = sorted.get(i);
            int to = from;
            while (i + 1 < sorted.size() && sorted.get(i + 1) == to + 1) to = sorted.get(++i);
            parts.add(to > from + 1 ? from + " – " + to : to == from + 1 ? from + ", " + to : Integer.toString(from));
            i++;
        }
        return String.join(", ", parts);
    }

    /** 58.5 → "58,5" in languages with a decimal comma, "58.5" in English. */
    private static String decimal(java.math.BigDecimal value, Language language) {
        String plain = value.stripTrailingZeros().toPlainString();
        return language == Language.EN ? plain : plain.replace('.', ',');
    }

}
