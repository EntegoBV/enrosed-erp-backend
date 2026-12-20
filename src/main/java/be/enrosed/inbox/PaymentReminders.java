package be.enrosed.inbox;

import be.enrosed.sales.application.CustomerService;
import be.enrosed.sales.application.IncomingPaymentService;
import be.enrosed.sales.application.PartnerFinancingService;
import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.DocumentFormat;
import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.company.CompanyProfile;
import be.enrosed.shared.company.CompanyProfileService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

/**
 * Apps round (2026-12-18, "Herinnering mailen"): a payment reminder for one overdue sales invoice, ready for the Mail
 * writer. Fixed texts in the customer's language (the nine of DocumentText, as its quotes and invoice mails), no AI;
 * the tone by days late: friendly up to two weeks, a second, more direct one up to a month, then firm but polite.
 * Never a threat. The amounts, the account, the payment reference and the dates as the invoice prints them; when part
 * was paid, the open amount. Nothing is sent or stored: the writer opens with this, and he sends it himself.
 *
 * No reminder (409 with one Dutch sentence) for a quote, a concept, a credit note, a cancelled invoice, an invoice
 * without a due date, one that is not due yet, or one with nothing open.
 */
@ApplicationScoped
public class PaymentReminders {
    /** Up to this many days late the friendly tone, up to SECOND the more direct one, after that the firm one. */
    static final int FRIENDLY = 14;
    static final int SECOND = 30;
    private static final BigDecimal HALF_CENT = new BigDecimal("0.005");

    @Inject Instance<SalesOrderService> sales;
    @Inject Instance<IncomingPaymentService> payments;
    @Inject Instance<CustomerService> customers;
    @Inject CompanyProfileService company;

    /**
     * tone FRIENDLY, SECOND or FIRM; to: the customer's addresses (may be empty); pdf: the invoice as it was sent, in
     * the customer's language, to attach.
     */
    public record Reminder(long salesOrderId, String number, Long customerId, List<String> to, String language, String tone,
                           String subject, String body, BigDecimal openEur, LocalDate dueOn, int daysLate, String pdf,
                           String fileName) {}

    @Transactional
    public Reminder of(long salesOrderId) {
        if (!sales.isResolvable() || !payments.isResolvable()) throw new NotFoundException("Factuur", salesOrderId);
        SalesOrder order;
        try {
            order = sales.get().get(salesOrderId);
        } catch (NotFoundException gone) {
            throw new NotFoundException("Factuur", salesOrderId);
        }
        if (order == null) throw new NotFoundException("Factuur", salesOrderId);
        if (order.isCreditNote()) throw new BusinessRuleException("Voor een creditnota stuur je geen herinnering.");
        if (!order.isInvoice()) throw new BusinessRuleException("Een herinnering kan alleen voor een factuur.");
        if (order.status() == QuoteStatus.CONCEPT || order.awaitsNumber()) {
            throw new BusinessRuleException("Deze factuur is nog een concept.");
        }
        if (!PartnerFinancingService.issued(order)) throw new BusinessRuleException("Deze factuur is geannuleerd.");
        if (order.status() == QuoteStatus.BETAALD) throw new BusinessRuleException("Deze factuur is betaald.");
        LocalDate today = LocalDate.now(InboxService.ZONE);
        LocalDate due = order.invoiceDueDate();
        if (due == null) throw new BusinessRuleException("Deze factuur heeft geen vervaldag.");
        if (!due.isBefore(today)) {
            throw new BusinessRuleException("Deze factuur vervalt pas op " + DocumentFormat.be(due) + ".");
        }
        PricedOrder priced = sales.get().price(order);
        var summary = payments.get().summary(order, priced);
        BigDecimal open = summary.remainingEur() == null ? BigDecimal.ZERO : summary.remainingEur();
        /* A credit note takes back part or all of the invoice, also before it is set off against it: what it still holds
           comes off (what was set off or paid back is already in the invoice's or the note's payments). */
        BigDecimal credited = BigDecimal.ZERO;
        for (SalesOrder note : sales.get().liveCreditNotesOf(order.id())) {
            if (!PartnerFinancingService.issued(note)) continue;
            BigDecimal held = payments.get().summary(note, sales.get().price(note)).creditEur();
            if (held != null && held.signum() > 0) credited = credited.add(held);
        }
        open = open.subtract(credited).max(BigDecimal.ZERO);
        if (open.compareTo(HALF_CENT) < 0) {
            throw new BusinessRuleException(credited.signum() > 0 ? "Deze factuur is gecrediteerd; er staat niets meer open."
                    : "Op deze factuur staat niets meer open.");
        }
        BigDecimal claim = summary.invoiceTotalEur();
        /* 'We received part of it' only when the customer paid; a credit note is no payment: then the plain open amount. */
        boolean part = credited.signum() == 0 && summary.receivedEur() != null && summary.receivedEur().signum() > 0;

        Customer customer = order.customerId() == null || !customers.isResolvable() ? null : customers.get().get(order.customerId());
        Language language = customer == null || customer.language() == null ? Language.NL : customer.language();
        Map<String, String> text = DocumentText.of(language);
        int days = (int) ChronoUnit.DAYS.between(due, today);
        String tone = days <= FRIENDLY ? "FRIENDLY" : days <= SECOND ? "SECOND" : "FIRM";
        int step = days <= FRIENDLY ? 1 : days <= SECOND ? 2 : 3;
        String number = order.number();
        String reference = order.paymentReference();

        CompanyProfile profile = company.get();
        String iban = profile.iban() == null || profile.iban().isBlank() ? null : profile.iban().strip();
        String account = iban == null ? null : profile.bic() == null || profile.bic().isBlank() ? iban
                : iban + " (BIC " + profile.bic().strip() + ")";

        String contact = customer == null || customer.contact() == null || customer.contact().isBlank() ? null : customer.contact().strip();
        StringBuilder body = new StringBuilder()
                .append(text.get("mailGreeting")).append(contact == null ? "" : " " + contact).append(",\n\n")
                .append(text.get("reminderBody" + step).formatted(number, DocumentText.date(order.orderDate(), language),
                        DocumentText.date(due, language), days)).append("\n\n")
                .append(part ? text.get("reminderOpenPart").formatted(DocumentFormat.eur(claim), DocumentFormat.eur(open))
                        : text.get("reminderOpenFull").formatted(DocumentFormat.eur(open)));
        if (order.structuredReference() != null) {
            if (account != null) body.append(' ').append(text.get("reminderToAccount").formatted(account));
            body.append('\n').append(text.get("useStructuredReference").formatted(reference));
        } else if (account != null) {
            body.append(' ').append(text.get("reminderPayTo").formatted(account, reference));
        }
        body.append("\n\n").append(text.get("reminderAttached")).append(' ').append(text.get("reminderCrossed")).append("\n\n")
                .append(text.get("mailClosing")).append(',');

        List<String> to = customer == null ? List.of() : InboxDirectory.addresses(customer.email());
        return new Reminder(order.id(), number, order.customerId(), to, language.code(), tone,
                text.get("reminderSubject" + step).formatted(number), body.toString(), DocumentFormat.cents(open), due, days,
                "/api/sales-orders/" + order.id() + "/pdf?language=" + language.code(),
                number.replaceAll("[/\\\\:*?\"<>|]", "-") + ".pdf");
    }
}
