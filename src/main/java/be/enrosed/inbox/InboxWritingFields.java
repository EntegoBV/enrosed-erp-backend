package be.enrosed.inbox;

import be.enrosed.sales.application.CustomerService;
import be.enrosed.sales.application.SalesOrderService;
import be.enrosed.sales.domain.Customer;
import be.enrosed.sales.domain.DocumentType;
import be.enrosed.sales.domain.PricedOrder;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.DocumentFormat;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Suggestions for the person finishing a message. The client sends field labels and the addressing context,
 * never the message. Uses the caller's visible thread, a single unambiguous recipient or one checked quote.
 * These are UI choices, never instructions to the model. There is deliberately no "best value" or auto-fill.
 */
@ApplicationScoped
public class InboxWritingFields {
    public record Request(Long threadId, Long quoteId, List<String> to, List<String> gaps) {}
    public record Choice(String kind, String label, String value, String source) {}
    public record Result(String relation, List<Choice> choices, Map<String, List<String>> matches) {}
    private static final Result EMPTY = new Result(null, List.of(), Map.of());

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject InboxErpBrief brief;
    @Inject SalesOrderService orders;
    @Inject CustomerService customers;

    @Transactional
    public Result lookup(Request request) {
        if (request == null || request.gaps() == null || request.gaps().size() > 50
                || request.gaps().stream().anyMatch(gap -> gap == null || gap.length() > 220)
                || request.threadId() != null && request.quoteId() != null) {
            throw new BadRequestException("Controleer de invulvelden en de ontvanger.");
        }
        List<String> to = request.to() == null ? List.of() : request.to();
        if (to.size() > 1 || !to.isEmpty() && (to.getFirst() == null || to.getFirst().length() > 500)) return EMPTY;
        if (request.quoteId() != null) {
            SalesOrder order = orders.get(request.quoteId());
            if (order.customerId() == null || order.isClaimDocument()
                    || order.docType() != null && order.docType() != DocumentType.OFFERTE) return EMPTY;
            Customer customer = customers.get(order.customerId());
            if (to.isEmpty() || customer.email() == null || !customer.email().strip().equalsIgnoreCase(to.getFirst().strip())) return EMPTY;
            Fields fields = new Fields();
            fields.contact(customer.company(), customer.contact(), customer.email(), customer.phone());
            fields.customerDetails(customer);
            fields.document(order, orders.price(order), null, true);
            return fields.result(customer.company(), request.gaps());
        }

        InboxThreadEntity thread = request.threadId() == null ? null : inbox.visibleThread(request.threadId(), inbox.me());
        InboxDirectory.Party linked = thread == null ? null : directory.party(thread.partyType, thread.partyId);
        InboxDirectory.Party recipient = to.isEmpty() ? linked : directory.uniqueRecipient(to.getFirst());
        if (recipient == null || linked != null && !linked.key().equals(recipient.key())) return EMPTY;
        Fields fields = new Fields();
        InboxDirectory.Extra extra = directory.extra(recipient.key());
        fields.contact(recipient.name(), recipient.contact(), recipient.email(), extra == null ? null : extra.phone());
        if (InboxDirectory.CUSTOMER.equals(recipient.type())) {
            Customer customer = customers.get(recipient.id());
            fields.customerDetails(customer);
        }
        brief.fieldsFor(recipient, fields);
        return fields.result(recipient.name(), request.gaps());
    }

    /** The only fields that leave this endpoint. Never pass internal text, costs, stock levels or margins. */
    static final class Fields {
        private final Set<Choice> values = new LinkedHashSet<>();

        void add(String kind, String label, String value, String source) {
            if (value == null || value.isBlank() || value.length() > 220 || value.matches("(?s).*[\\p{Cntrl}].*")) return;
            values.add(new Choice(kind, label, value.strip(), source));
        }

        void contact(String company, String person, String email, String phone) {
            String origin = "Relatiekaart";
            add("contact", "Contactpersoon", person, origin);
            if (person != null && person.strip().contains(" ") && !person.contains(",") && !person.contains("@")) {
                String first = person.strip().split("\\s+", 2)[0];
                if (first.length() > 1 && !first.contains(".")) add("first", "Voornaam", first, origin);
            }
            add("company", "Bedrijf", company, origin);
            if (InboxDirectory.address(email) != null) add("email", "E-mailadres", email, origin);
            add("phone", "Telefoon", phone, origin);
        }

        void customerDetails(Customer customer) {
            add("city", "Plaats", customer.city(), "Klantkaart");
            add("postal", "Postcode", customer.postalCode(), "Klantkaart");
            add("address", "Straat en huisnummer", customer.address(), "Klantkaart");
            add("vat", "Btw-nummer", customer.vatNumber(), "Klantkaart");
        }

        void document(SalesOrder order, PricedOrder price, BigDecimal unpaid, boolean showDelivery) {
            String number = order.number();
            boolean invoice = order.isInvoice();
            String type = invoice ? "Factuur" : "Offerte";
            String origin = number == null || number.isBlank() ? "Deze offerte" : type + " " + number;
            if (invoice && (number == null || number.isBlank())) return;
            add(invoice ? "invoice" : "quote", type + "nummer", number, type + (order.orderDate() == null ? "" : " van " + DocumentFormat.be(order.orderDate())));
            if (order.isPartnerDeal() || order.partnerSettlement()) return;
            if (!invoice && order.validUntil() != null) add("valid", "Geldig tot", DocumentFormat.be(order.validUntil()), origin);
            if (invoice && unpaid != null) {
                add("balance", "Openstaand incl. btw", DocumentFormat.eur(unpaid), origin);
                if (order.invoiceDueDate() != null) add("due", "Vervaldatum", DocumentFormat.be(order.invoiceDueDate()), origin);
                add("reference", "Betaalmededeling", order.paymentReference(), origin);
            }
            if (price == null) return;
            if (price.totals() != null && price.totals().totalInclVat() != null && price.totals().totalInclVat().signum() > 0)
                add("total", "Totaal incl. btw", DocumentFormat.eur(price.totals().totalInclVat()), origin);
            if (!showDelivery || price.lines() == null) return;
            int lines = 0;
            for (PricedOrder.Line line : price.lines()) {
                if (line.unavailable() || line.productId() == null || line.quantity() <= 0) continue;
                if (++lines > 16) break;
                String product = line.sku() != null && !line.sku().isBlank() ? origin + " · " + line.sku() : origin;
                if (line.deliveryWeek() != null && !line.deliveryWeek().isBlank()) {
                    add("week", "Leverweek volgens document", line.deliveryWeek(), product);
                } else if (line.deliveryDate() != null && line.deliveryDate().matches("\\d{4}-\\d{2}-\\d{2}")
                        && line.deliveryDate().compareTo(LocalDate.now(InboxService.ZONE).toString()) >= 0) {
                    add("delivery", "Verwachte levering", DocumentFormat.beDate(line.deliveryDate()), product);
                }
                add("sku", "Artikelcode", line.sku(), origin);
                add("product", "Artikel", line.customerDescription(), product);
                add("quantity", "Aantal stuks", Integer.toString(line.quantity()), product);
                if (line.netUnitPrice() != null && line.netUnitPrice().signum() > 0) {
                    add("price", "Nettoprijs per stuk excl. btw", DocumentFormat.approxUnit(line.netUnitPrice()), product);
                }
            }
        }

        Result result(String relation, List<String> gaps) {
            Map<String, List<String>> matches = new LinkedHashMap<>();
            for (String gap : gaps) matches.put(gap, kinds(gap));
            // Preserve a few choices of every kind even on long orders.
            Map<String, Integer> counts = new LinkedHashMap<>();
            List<Choice> result = new ArrayList<>();
            for (Choice value : values) {
                if (counts.merge(value.kind(), 1, Integer::sum) <= 24) result.add(value);
            }
            return new Result(relation, List.copyOf(result), Map.copyOf(matches));
        }
    }

    // Labels generated today are Dutch. Earlier drafts, personal texts and translated templates can be multilingual.
    // Order matters: an "invoice due date" is a date, never the invoice number. Unknown fields have manual input
    // and a searchable directory; never use a loosely related number or date as a recommended value.
    private record Rule(Pattern words, List<String> kinds) {}
    private static Rule rule(String words, String... kinds) {
        return new Rule(Pattern.compile("(?:^| )(?:" + words + ")(?: |$)"), List.of(kinds));
    }
    private static final List<Rule> RULES = List.of(
            rule("voornaam|first name|prenom|vorname|nombre de pila|imie", "first", "contact"),
            rule("e mail|email|mailadres|emailadres|courriel|mail address|correo|eposta", "email"),
            rule("telefoon(?:nummer)?|tel|phone|mobile|telephone|telefon(?:nummer)?|telefono|telemovel|τηλεφωνο", "phone"),
            rule("btw(?:nummer)?|vat|tva|ust id|iva|nip", "vat"),
            rule("postcode|zip|postal code|code postal|postleitzahl|cp|cap", "postal"),
            rule("adres|straat|street|address|adresse|calle|via|indirizzo", "address"),
            rule("stad|plaats|gemeente|city|ville|ort|stadt|ciudad|citta|cidade|miasto|sehir|πολη", "city"),
            rule("bedrijf(?:snaam)?|firma(?:naam)?|company|societe|entreprise|unternehmen|empresa|azienda|societa|sirket|εταιρεια", "company"),
            rule("betaalmededeling|mededeling|ogm|payment reference|communication structuree|verwendungszweck", "reference"),
            rule("vervaldatum|betaaldatum|due date|echeance|falligkeit(?:sdatum)?|vencimiento|scadenza|termin platnosci", "due"),
            rule("geldig(?:heid|heidsdatum)?|valid(?:ity)?|validite|gultig|gultigkeit|validita|validez|validade", "valid"),
            rule("leverweek|week|semaine|lieferwoche|woche|semana|settimana|tydzien|hafta|εβδομαδα", "week"),
            rule("verwachte aankomst|aankomstdatum|eta|arrival|arrivee|ankunft", "arrival"),
            rule("lever(?:ings?)?(?:datum|dag|termijn)?|levering|bezorgdatum|delivery|livraison|liefer(?:datum|ung|termin)|entrega|consegna|dostawy|teslimat|παραδοσησ", "delivery", "week"),
            rule("openstaand(?:e)?(?: bedrag)?|saldo|balance|outstanding|solde|restbetrag|restant|restbedrag", "balance"),
            rule("totaal(?:bedrag)?|total|gesamtbetrag|totale|brutobedrag", "total"),
            rule("prijs|stukprijs|eenheidsprijs|price|prix|preis|precio|prezzo|preco|cena|fiyat|τιμη", "price"),
            rule("bedrag|amount|montant|betrag|importe|importo|valor|kwota|tutar|ποσο", "balance", "total"),
            rule("aantal|hoeveelheid|quantity|qty|quantite|anzahl|menge|cantidad|quantita|quantidade|ilosc|adet|ποσοτητα", "quantity"),
            rule("artikelcode|productcode|sku|artikelnummer|item code|product code|reference article", "sku"),
            rule("artikel(?:naam)?|product(?:naam)?|produit|produkt|producto|prodotto|produto|urun|προιον", "product", "sku"),
            rule("datum|date|fecha|data|tarih|ημερομηνια", "delivery", "valid", "due", "arrival"),
            rule("factuur(?:nummer|nr)?|invoice|facture|rechnung(?:snummer)?|factura|fattura|fatura|faktury|τιμολογιου", "invoice"),
            rule("offerte(?:nummer|nr)?|quote|quotation|devis|angebot(?:snummer)?|presupuesto|preventivo|orcamento|oferty|teklif|προσφορασ", "quote"),
            rule("inkooporder(?:nummer)?|po|purchase order", "purchase"),
            rule("referentie|reference|nummer|nummer van het document|number|ordernummer|bestelnummer|bestelling|order|commande|auftragsnummer|pedido|ordine|zamowienia|siparis|παραγγελιασ", "quote", "invoice", "purchase"),
            rule("naam|klantnaam|contact(?:persoon)?|name|nom|ansprechpartner|nombre|nome|nazwisko|isim|ad|ονομα", "contact", "company")
    );

    static List<String> kinds(String gap) {
        String label = InboxErpBrief.normal(gap).replace('ς', 'σ');
        for (Rule rule : RULES) if (rule.words().matcher(label).find()) return rule.kinds();
        return List.of();
    }
}
