package be.enrosed.sourcing.application;

import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.audit.ActivityChangeDto;
import be.enrosed.shared.audit.ActivityChangeSet;
import be.enrosed.shared.audit.ActivityLogService;
import be.enrosed.sourcing.application.port.out.SourcingRepositories;
import be.enrosed.sourcing.domain.Supplier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.util.List;
import java.util.Locale;
import java.util.Set;

@ApplicationScoped
public class SupplierService {

    private static final Set<String> ISO_COUNTRY_CODES = Set.of(Locale.getISOCountries());
    private static final String ACTIVITY_ENTITY = "SUPPLIER";

    private final SourcingRepositories.Suppliers suppliers;
    private final ProductRepository products;

    @Inject
    Instance<ActivityLogService> activity;
    @Inject
    Instance<SourcingRepositories.PurchaseOrders> purchaseOrders;
    /* Who makes what since several suppliers per product; pure unit tests run without, counting product cards. */
    @Inject
    Instance<be.enrosed.catalog.application.ProductSupplierService> productSuppliers;
    /* Costs may name a supplier: they stay when it goes, without the link. Absent in the unit tests. */
    @Inject
    Instance<be.enrosed.finance.application.CompanyCostService> costs;

    public SupplierService(SourcingRepositories.Suppliers suppliers, ProductRepository products) {
        this.suppliers = suppliers;
        this.products = products;
    }

    public List<Supplier> list() {
        return suppliers.findAll();
    }

    public Supplier get(long id) {
        return suppliers.findById(id).orElseThrow(() -> new NotFoundException("Leverancier", id));
    }

    /** Nullable lookup for historical purchase orders whose supplier vanished. */
    public Supplier find(long id) {
        return suppliers.findById(id).orElse(null);
    }

    @Transactional
    public Supplier save(Supplier supplier) {
        if (supplier == null) {
            throw new BusinessRuleException("Geen leveranciersgegevens meegestuurd");
        }
        if (supplier.name() == null || supplier.name().isBlank()) {
            throw new BusinessRuleException("Naam is verplicht");
        }
        if (supplier.leadTimeDays() < 0) {
            throw new BusinessRuleException("Levertijd kan niet negatief zijn");
        }
        String country = optional(supplier.country());
        if (country != null && !ISO_COUNTRY_CODES.contains(country.toUpperCase(Locale.ROOT))) {
            throw new BusinessRuleException("Onbekende ISO-landcode: " + country);
        }
        Supplier current = supplier.id() == null ? null : suppliers.findById(supplier.id()).orElse(null);
        boolean created = current == null;
        Supplier saved = suppliers.save(normalize(supplier, country));
        if (created) {
            recordActivity(ActivityLogService.ACTION_CREATED, saved, "Leverancier aangemaakt");
        } else {
            List<ActivityChangeDto> changesMade = supplierChanges(current, saved);
            if (!changesMade.isEmpty()) {
                recordActivity(ActivityLogService.ACTION_UPDATED, saved, "Leverancier bijgewerkt", changesMade);
            }
        }
        return saved;
    }

    @Transactional
    public void delete(long id) {
        Supplier supplier = get(id);
        be.enrosed.catalog.application.ProductSupplierService.SupplierUsage usage = usage(id);
        if (usage.products() > 0) {
            throw new BusinessRuleException("Er hangen nog " + usage.products() + " product(en) aan " + supplier.name()
                    + (usage.inactive() == 0 ? "" : ", waarvan " + usage.inactive() + " op inactief"));
        }
        if (purchaseOrders != null && purchaseOrders.isResolvable()
                && purchaseOrders.get().referencesSupplierIncludingDeleted(id))
            throw new BusinessRuleException("Deze leverancier heeft inkooporders, mogelijk in de prullenbak, en kan niet worden verwijderd");
        /* PostgreSQL's foreign key sets the link to null by itself; the dev database has none, so the code does it on both. */
        if (costs != null && costs.isResolvable()) costs.get().unlinkSupplier(id);
        suppliers.deleteById(id);
        recordActivity(ActivityLogService.ACTION_DELETED, supplier, "Leverancier verwijderd");
    }

    /** Company costs linked to this supplier (invoices without a container). */
    public long costCount(long supplierId) {
        return costs != null && costs.isResolvable() ? costs.get().countBySupplier(supplierId) : 0;
    }

    /** Products this supplier makes: its rows (active and inactive) of existing products plus legacy products. */
    public long productCount(long supplierId) {
        return usage(supplierId).products();
    }

    private be.enrosed.catalog.application.ProductSupplierService.SupplierUsage usage(long supplierId) {
        if (productSuppliers != null && productSuppliers.isResolvable()) {
            return productSuppliers.get().usage(supplierId);
        }
        return new be.enrosed.catalog.application.ProductSupplierService.SupplierUsage(
                products.countBySupplier(supplierId), 0);
    }

    private static Supplier normalize(Supplier supplier, String country) {
        return new Supplier(supplier.id(), supplier.name().strip(),
                country == null ? null : country.toUpperCase(Locale.ROOT), optional(supplier.city()),
                supplier.contact(), supplier.email(), supplier.phone(), supplier.currency(),
                supplier.incoterm(), supplier.portOfLoading(), supplier.leadTimeDays(), supplier.notes(),
                optional(supplier.addressLine1()), optional(supplier.addressLine2()),
                optional(supplier.postalCode()), optional(supplier.region()));
    }

    private static String optional(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** The authenticated actor is resolved inside ActivityLogService, never from the request. */
    private void recordActivity(String action, Supplier supplier, String summary) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, ACTIVITY_ENTITY,
                supplier.id() == null ? null : supplier.id().toString(), supplier.name(), summary);
    }

    private void recordActivity(String action, Supplier supplier, String summary,
                                List<ActivityChangeDto> changes) {
        if (activity == null || !activity.isResolvable()) return;
        activity.get().record(action, ACTIVITY_ENTITY,
                supplier.id() == null ? null : supplier.id().toString(), supplier.name(), summary, changes);
    }

    private static List<ActivityChangeDto> supplierChanges(Supplier before, Supplier after) {
        return ActivityChangeSet.create()
                .add("name", "Naam", before.name(), after.name())
                .add("country", "Land", before.country(), after.country())
                .add("city", "Plaats", before.city(), after.city())
                .privateValue("contact", "Contactpersoon", before.contact(), after.contact())
                .privateValue("email", "E-mail", before.email(), after.email())
                .privateValue("phone", "Telefoon", before.phone(), after.phone())
                .add("currency", "Valuta", before.currency(), after.currency())
                .add("incoterm", "Incoterm", before.incoterm(), after.incoterm())
                .add("portOfLoading", "Laadhaven", before.portOfLoading(), after.portOfLoading())
                .add("leadTimeDays", "Levertijd (dagen)", before.leadTimeDays(), after.leadTimeDays())
                .privateValue("address", "Adres", before.documentAddressLines(), after.documentAddressLines())
                .privateValue("postalCode", "Postcode", before.postalCode(), after.postalCode())
                .privateValue("region", "Regio", before.region(), after.region())
                .privateValue("notes", "Notities", before.notes(), after.notes())
                .build();
    }
}
