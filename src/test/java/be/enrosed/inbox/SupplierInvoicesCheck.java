package be.enrosed.inbox;

import be.enrosed.shared.Currency;
import be.enrosed.sourcing.adapter.out.persistence.PanacheSourcingRepositories.InvoiceAdapter;
import be.enrosed.sourcing.adapter.out.persistence.PanacheSourcingRepositories.PaymentAdapter;
import be.enrosed.sourcing.adapter.out.persistence.PanacheSourcingRepositories.PurchaseInvoiceDao;
import be.enrosed.sourcing.adapter.out.persistence.PanacheSourcingRepositories.PurchasePaymentDao;
import be.enrosed.sourcing.adapter.out.persistence.PurchaseInvoiceEntity;
import be.enrosed.sourcing.adapter.out.persistence.SourcingEntities.PurchasePaymentEntity;
import be.enrosed.sourcing.application.PurchaseInvoiceService;
import be.enrosed.sourcing.domain.PurchasePayment.Payee;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.inject.Instance;
import org.hibernate.Session;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * Standalone regression check. All invoices, suppliers, transfers and containers are synthetic, in memory.
 * mvn test-compile dependency:build-classpath -Dmdep.outputFile=target/test.cp
 * java -cp "target/classes:target/test-classes:$(cat target/test.cp)" be.enrosed.inbox.SupplierInvoicesCheck
 */
public final class SupplierInvoicesCheck {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final LocalDate DATE = LocalDate.of(2026, 12, 1);

    public static void main(String[] args) {
        try (SessionFactory db = database()) {
            db.inTransaction(session -> {
                update(session, "create table supplier (id bigint primary key, name varchar(100))");
                update(session, "insert into supplier values (1,'Demo')");
                update(session, "create table purchase_order (id bigint primary key, number varchar(80), supplierid bigint,"
                        + " deleted_at timestamp, inspection_via_supplier boolean)");
            });
            verify(db, 0, 0, 1);
            db.inTransaction(SupplierInvoicesCheck::seed);
            var results = verify(db, 0, 7, 3);
            var rows = results.path("supplierInvoices");
            String[] expected = {"PART", "AMBIGUOUS", "INSPECTION", "LINKED", "SEPARATE", "FX-OPEN", "NO-DATE"};
            String[] amounts = {"60.00", "100.00", "40.00", "39.99", "17.00", "100.00", "8.00"};
            for (int i = 0; i < expected.length; ++i) {
                equal(expected[i], rows.get(i).path("number").asText());
                equal(amounts[i], rows.get(i).path("open").decimalValue().toPlainString());
                equal(i == 5 ? "USD" : "EUR", rows.get(i).path("currency").asText());
            }
            equal(false, rows.get(6).has("invoiceDate"));
            equal("Demo", rows.get(0).path("supplier").asText());
            // A broken member is skipped, keeping the rows before and after it.
            var partial = verify(db, 3L, 6, -1);
            equal("INSPECTION", partial.path("supplierInvoices").get(1).path("number").asText());
            db.inTransaction(session -> {
                for (long id = 100; id < 220; id++) extra(session, id);
            });
            var limited = verify(db, 0, 127, 3);
            equal(12, limited.path("supplierInvoices").size());
            equal("PART", limited.path("supplierInvoices").get(0).path("number").asText());
            db.inTransaction(session -> {
                for (long id = 220; id < 650; ++id) extra(session, id);
            });
            equal(limited.get("supplierInvoices"), verify(db, 0, 557, 5).get("supplierInvoices"));
            System.out.println("Supplier invoice allocation, currency, settlement, exclusions, dates, source links, "
                    + "page boundary and bounded query counts passed.");
        }
    }

    static SessionFactory database() {
        var config = new Configuration()
                .setProperty("hibernate.connection.url", "jdbc:h2:mem:invoice_batch")
                .setProperty("hibernate.hbm2ddl.auto", "create-drop")
                .setProperty("hibernate.generate_statistics", "true")
                .addAnnotatedClass(PurchaseInvoiceEntity.class).addAnnotatedClass(PurchasePaymentEntity.class);
        config.getStandardServiceRegistryBuilder().addService(org.hibernate.bytecode.spi.BytecodeProvider.class,
                new org.hibernate.bytecode.internal.none.BytecodeProviderImpl());
        return config.buildSessionFactory();
    }

    static void update(Session session, String sql) {
        session.createNativeMutationQuery(sql).executeUpdate();
    }

    private static void order(Session s, long id, boolean via) {
        update(s, "insert into purchase_order values (" + id + ",'PO-" + id + "',1,null," + via + ")");
    }

    static void extra(Session session, long id) {
        order(session, id, false);
        bill(session, id, "DEMO-" + id, "10.00", DATE.plusDays(id));
        pay(session, id, "1.00", null, Payee.SUPPLIER, false, null);
    }

    private static void seed(Session s) {
        for (long id = 1; id <= 11; id++) order(s, id, id == 5 || id == 7);
        bill(s, 1, "PART", "100.00", DATE);
        pay(s, 1, "40.00", null, Payee.SUPPLIER, false, null);
        bill(s, 2, "SETTLED", "100", DATE);
        pay(s, 2, "0.01", null, Payee.SUPPLIER, true, null);
        bill(s, 3, "AMBIGUOUS", "100", DATE.plusDays(1));
        bill(s, 3, "NO-AMOUNT", null, DATE);
        pay(s, 3, "20", null, Payee.SUPPLIER, false, null);
        bill(s, 4, "FX-PAID", "100", DATE);
        pay(s, 4, "90", null, Payee.SUPPLIER, false, null);
        bill(s, 5, "INSPECTION", "100", DATE.plusDays(2));
        pay(s, 5, "50", null, Payee.SUPPLIER, false, 50L);
        pay(s, 5, "10", null, Payee.SEPARATE, false, 50L);
        long explicit = bill(s, 6, "LINKED", "50", DATE.plusDays(3));
        bill(s, 6, "ZERO", "0", DATE);
        pay(s, 6, "10.01", explicit, Payee.SUPPLIER, false, null);
        bill(s, 7, "SEPARATE", "17", DATE.plusDays(4));
        pay(s, 7, "4", null, Payee.SEPARATE, false, 80L);
        bill(s, 8, "DELETED", "18", DATE);
        update(s, "update purchase_order set deleted_at=current_timestamp where id=8");
        bill(s, 9, "NO-DATE", "8", null);
        bill(s, 10, "FX-OPEN", "100", DATE.plusDays(7));
        pay(s, 10, "89.99", null, Payee.SUPPLIER, false, null);
        bill(s, 11, "PAID", "100", DATE);
        pay(s, 11, "100", null, Payee.SUPPLIER, false, null);
    }

    static long bill(Session s, long id, String name, String amount, LocalDate day) {
        var bill = new PurchaseInvoiceEntity();
        bill.orderId = id;
        bill.payee = "SUPPLIER";
        bill.number = name;
        bill.amount = amount == null ? null : new BigDecimal(amount);
        bill.currency = name.startsWith("FX-") ? "USD" : "EUR";
        bill.amountEur = name.startsWith("FX-") ? new BigDecimal("90.00") : bill.amount;
        bill.invoiceDate = day;
        bill.recordedAt = Instant.EPOCH;
        s.persist(bill);
        return bill.id;
    }

    static void pay(Session s, long id, String amount, Long invoice, Payee payee, boolean settles, Long line) {
        var payment = new PurchasePaymentEntity();
        payment.orderId = id;
        payment.paidOn = DATE;
        payment.payee = payee;
        payment.amount = new BigDecimal(amount);
        payment.amountEur = payment.amount;
        payment.currency = Currency.EUR;
        payment.settles = settles;
        payment.invoiceId = invoice;
        payment.bankStatementLineId = line;
        payment.recordedAt = Instant.EPOCH;
        s.persist(payment);
    }

    // Only Panache's generated list method is supplied by the test. Execute the adapters' actual HQL.
    static PurchaseInvoiceService service(Session session, long broken) {
        var bills = new InvoiceAdapter(new PurchaseInvoiceDao() {
            @Override public List<PurchaseInvoiceEntity> list(String query, Object... args) {
                if (broken > 0 && args[0] instanceof Collection<?> ids && ids.contains(broken)) {
                    throw new IllegalStateException("unreadable test row");
                }
                return session.createSelectionQuery("from PurchaseInvoiceEntity where " + query, PurchaseInvoiceEntity.class)
                        .setParameter(1, args[0]).getResultList();
            }
        });
        var payments = new PaymentAdapter(new PurchasePaymentDao() {
            @Override public List<PurchasePaymentEntity> list(String query, Object... args) {
                return session.createSelectionQuery("from PurchasePaymentEntity where " + query, PurchasePaymentEntity.class)
                        .setParameter(1, args[0]).getResultList();
            }
        });
        return new PurchaseInvoiceService(null, bills, payments, null);
    }

    @SuppressWarnings("unchecked")
    static Instance<PurchaseInvoiceService> instance(PurchaseInvoiceService service) {
        return (Instance<PurchaseInvoiceService>) Proxy.newProxyInstance(Instance.class.getClassLoader(),
                new Class<?>[] {Instance.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "get" -> service;
                    case "isResolvable" -> true;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    private static ObjectNode verify(SessionFactory db, long broken, int count, int queries) {
        var out = JSON.createObjectNode();
        var stats = db.getStatistics();
        stats.clear();
        db.inTransaction(session -> {
            var tools = new AskTools();
            tools.purchaseInvoices = instance(service(session, broken));
            tools.em = session;
            var ledger = new AskTools.Ledger();
            tools.supplierInvoices(out, ledger);
            if (count > 0) equal("purchases/1", ledger.source("S1").place());
        });
        equal(count, out.path("unpaidSupplierInvoices").intValue());
        long reads = stats.getPrepareStatementCount();
        if (queries >= 0) equal((long) queries, reads);
        System.out.printf("%d open, %d listed, %d SQL statements%n", count, out.path("supplierInvoices").size(), reads);
        return out;
    }

    private static void equal(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
