package be.enrosed.media.share;

import be.enrosed.shared.company.CompanyProfile;
import be.enrosed.shared.company.CompanyProfileService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What the server knows when it sorts a share (Gedeeld, 2026-12-18), read in one transaction of its own: purchase
 * orders with their container, B/L and invoice numbers; costs of the last 400 days with whether they have a file; the
 * catalogue with its codes; customers (VAT number, e-mail and phone, only for the server's own match, never sent);
 * suppliers; the library folders people file in; our own name, VAT number and document numbers. What goes to Claude
 * is cut from this by SharedReadingPrompt.context: no amounts, no customer, no contact data.
 */
@ApplicationScoped
public class SharedWorlds {
    static final ZoneId BRUSSELS = ZoneId.of("Europe/Brussels");
    /** Containers offered to Claude; the server matches against every live PO. */
    private static final int MAX_OFFERED = 40;
    private static final int MAX_FOLDERS = 60;
    private static final Set<String> AUTO_ROOTS = Set.of("productfoto's", "website & reeksen", "inkooporders", "kosten", "planner");

    @Inject EntityManager em;
    @Inject CompanyProfileService company;

    SharedPlaces.World load() {
        return QuarkusTransaction.requiringNew().call(this::read);
    }

    @SuppressWarnings("unchecked")
    private SharedPlaces.World read() {
        LocalDate today = LocalDate.now(BRUSSELS);
        Map<Long, Map<String, Boolean>> invoices = new HashMap<>();
        Map<Long, Map<String, String>> payees = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select order_id, number, document_id, payee from purchase_invoice where number is not null")
                .getResultList()) {
            invoices.computeIfAbsent(((Number) row[0]).longValue(), key -> new LinkedHashMap<>()).put((String) row[1], row[2] != null);
            payees.computeIfAbsent(((Number) row[0]).longValue(), key -> new HashMap<>()).put((String) row[1], (String) row[3]);
        }
        /* The dossier's files per kind, counted as PurchaseOrderService.addDocument counts them (payment proofs apart). */
        Map<Long, Map<String, Integer>> documents = new HashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select orderid, kind, count(*) from purchase_document where paymentid is null"
                + " group by orderid, kind").getResultList()) {
            documents.computeIfAbsent(((Number) row[0]).longValue(), key -> new HashMap<>()).put(String.valueOf(row[1]), ((Number) row[2]).intValue());
        }
        List<SharedPlaces.Po> orders = new ArrayList<>();
        int offered = 0;
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select o.id, o.number, o.alias, o.supplierid, s.name, o.status,"
                        + " o.trackingreference, o.shippedon, o.expectedarrival, o.receivedon, o.warehouse_arrival_on, o.archived_at"
                        + " from purchase_order o left join supplier s on s.id = o.supplierid where o.deleted_at is null"
                        + " order by o.orderdate desc nulls last, o.id desc")
                .setMaxResults(1000).getResultList()) {
            long id = ((Number) row[0]).longValue();
            String status = (String) row[5];
            LocalDate received = date(row[9]) != null ? date(row[9]) : date(row[10]);
            boolean open = row[11] == null && ("BESTELD".equals(status) || "ONDERWEG".equals(status)
                    || "ONTVANGEN".equals(status) && received != null && !received.isBefore(today.minusDays(90)));
            boolean offer = open && offered < MAX_OFFERED;
            if (offer) offered++;
            orders.add(new SharedPlaces.Po(id, (String) row[1], (String) row[2], row[3] == null ? null : ((Number) row[3]).longValue(),
                    (String) row[4], status, references((String) row[6], (String) row[1]), date(row[7]), date(row[8]), offer,
                    invoices.getOrDefault(id, Map.of()), payees.getOrDefault(id, Map.of()), documents.getOrDefault(id, Map.of())));
        }
        Set<Long> costsWithFile = new HashSet<>();
        for (Object id : em.createNativeQuery("select distinct target_id from media_link where target_type = 'COMPANY_COST'").getResultList()) {
            costsWithFile.add(((Number) id).longValue());
        }
        List<SharedPlaces.Cost> costs = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, cost_date, party, description, amount_incl_eur, reference"
                        + " from company_cost where cost_date >= :since order by cost_date desc, id desc")
                .setParameter("since", today.minusDays(400)).setMaxResults(3000).getResultList()) {
            long id = ((Number) row[0]).longValue();
            costs.add(new SharedPlaces.Cost(id, date(row[1]), (String) row[2], (String) row[3], (BigDecimal) row[4], (String) row[5],
                    costsWithFile.contains(id)));
        }
        List<SharedPlaces.Product> products = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select p.id, p.sku, p.name, p.colour, f.name,"
                        + " p.canonicalbarcode, p.barcodeinner, p.barcodeouter, p.packagingbarcode from product p"
                        + " left join product_family f on f.id = p.familyid where p.active = true order by f.name nulls last, p.variantposition nulls last, p.id")
                .setMaxResults(600).getResultList()) {
            Set<String> eans = new LinkedHashSet<>();
            for (int index = 5; index <= 8; index++) {
                String code = row[index] == null ? "" : row[index].toString().replaceAll("\\s", "");
                if (SharedText.validEan(code)) eans.add(code);
            }
            long id = ((Number) row[0]).longValue();
            products.add(new SharedPlaces.Product(id, "p-" + id, (String) row[1], (String) row[2], (String) row[3], (String) row[4], eans));
        }
        List<SharedPlaces.Customer> customers = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, company, vatnumber, email, phone from customer order by id")
                .setMaxResults(5000).getResultList()) {
            String vat = SharedPlaces.compact((String) row[2]);
            String email = row[3] == null ? null : row[3].toString().strip().toLowerCase(Locale.ROOT);
            String digits = row[4] == null ? "" : row[4].toString().replaceAll("\\D", "");
            customers.add(new SharedPlaces.Customer(((Number) row[0]).longValue(), (String) row[1], vat.length() >= 8 ? vat : null,
                    email == null || !email.contains("@") ? null : email, digits.length() >= 9 ? digits.substring(digits.length() - 9) : null));
        }
        List<SharedPlaces.Supplier> suppliers = new ArrayList<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, name, country from supplier where name is not null order by lower(name), id")
                .setMaxResults(100).getResultList()) {
            suppliers.add(new SharedPlaces.Supplier(((Number) row[0]).longValue(), ((String) row[1]).strip(), (String) row[2]));
        }
        Set<String> numbers = new LinkedHashSet<>();
        for (Object number : em.createNativeQuery("select number from sales_order where number is not null and deleted_at is null order by id desc")
                .setMaxResults(5000).getResultList()) {
            numbers.add(number.toString());
        }
        return new SharedPlaces.World(orders, costs, products, customers, suppliers, folders(), own(numbers), today);
    }

    @SuppressWarnings("unchecked")
    private List<SharedPlaces.Folder> folders() {
        Map<Long, Object[]> all = new LinkedHashMap<>();
        for (Object[] row : (List<Object[]>) em.createNativeQuery("select id, name, parent_id from media_folder order by lower(name), id").getResultList()) {
            all.put(((Number) row[0]).longValue(), row);
        }
        List<SharedPlaces.Folder> folders = new ArrayList<>();
        for (Map.Entry<Long, Object[]> entry : all.entrySet()) {
            List<String> names = new ArrayList<>();
            boolean auto = false;
            Object[] cursor = entry.getValue();
            for (int depth = 0; cursor != null && depth < 12; depth++) {
                names.add(0, ((String) cursor[1]).replace('/', '-').strip());
                if (cursor[2] == null) auto = AUTO_ROOTS.contains(((String) cursor[1]).strip().toLowerCase(Locale.ROOT));
                cursor = cursor[2] == null ? null : all.get(((Number) cursor[2]).longValue());
            }
            if (auto) continue;
            folders.add(new SharedPlaces.Folder(entry.getKey(), String.join("/", names)));
        }
        folders.sort(java.util.Comparator.comparing(SharedPlaces.Folder::path, String.CASE_INSENSITIVE_ORDER));
        return folders.size() > MAX_FOLDERS ? folders.subList(0, MAX_FOLDERS) : folders;
    }

    private SharedPlaces.Own own(Set<String> numbers) {
        CompanyProfile profile;
        try {
            profile = company.get();
        } catch (RuntimeException unavailable) {
            profile = null;
        }
        if (profile == null) return new SharedPlaces.Own("Enrosed", null, null, null, numbers);
        String address = String.join(", ", java.util.stream.Stream.of(profile.addressLine(),
                        String.join(" ", java.util.stream.Stream.of(profile.postalCode(), profile.city()).filter(part -> part != null && !part.isBlank()).toList()))
                .filter(part -> part != null && !part.isBlank()).toList());
        String vat = SharedPlaces.compact(profile.vatNumber());
        return new SharedPlaces.Own(profile.name() == null || profile.name().isBlank() ? "Enrosed" : profile.name().strip(),
                profile.legalName(), vat.isEmpty() ? null : vat, address.isBlank() ? null : address, numbers);
    }

    /** The container, B/L and other reference numbers a PO's tracking text holds, each of at least eight letters and digits. */
    static List<String> references(String raw, String poNumber) {
        Set<String> found = new LinkedHashSet<>(SharedText.containers(raw));
        if (raw != null) {
            for (String token : raw.toUpperCase(Locale.ROOT).split("[^A-Z0-9]+")) {
                if (token.length() >= 8 && token.matches(".*[0-9].*") && !SharedPlaces.sameNumber(token, poNumber)) found.add(token);
            }
        }
        return List.copyOf(found);
    }

    private static LocalDate date(Object value) {
        if (value == null) return null;
        if (value instanceof LocalDate date) return date;
        if (value instanceof Date date) return date.toLocalDate();
        if (value instanceof java.sql.Timestamp stamp) return stamp.toInstant().atZone(BRUSSELS).toLocalDate();
        if (value instanceof java.time.OffsetDateTime stamp) return stamp.atZoneSameInstant(BRUSSELS).toLocalDate();
        if (value instanceof java.time.Instant stamp) return stamp.atZone(BRUSSELS).toLocalDate();
        try {
            return LocalDate.parse(value.toString().substring(0, 10));
        } catch (RuntimeException unreadable) {
            return null;
        }
    }
}
