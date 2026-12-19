package be.enrosed.sales.application;

import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.catalog.domain.Barcodes;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.port.out.PickSessionStore;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.security.CurrentActor;
import java.lang.reflect.Proxy;
import java.util.*;

/** Offline test for the orderless counter. No sales service is available until an explicit link. */
public final class PickSessionCheck {
    private static final String EAN = "2000000000015";
    private static final String ID = UUID.randomUUID().toString();

    private static final class Memory implements PickSessionStore {
        private final Map<String,Change> log = new HashMap<>();
        private Session stored;
        public List<PickSessions.Info> list() { return List.of(stored.info()); }
        public Optional<Session> read(String id, boolean lock) { return Optional.ofNullable(stored); }
        public Optional<Change> request(String key) { return Optional.ofNullable(log.get(key)); }
        public void save(Session session, Change change) {
            if (log.putIfAbsent(change.requestId(), change) != null) throw new AssertionError("Duplicate write");
            stored = session;
        }
    }

    private static PickSessions.Input command(String action, long base, int position) {
        return new PickSessions.Input(UUID.randomUUID().toString(), action, base, position,
                "UNDO".equals(action) ? 1 : 0, "SCAN".equals(action) ? EAN : null, null, null, null, null);
    }

    public static void main(String[] args) {
        var product = new Product(1L, "BOX", "Box", Dimensions.empty(), null, null, null, null, true,
                null,null,null,null,new Barcodes(null,EAN),null,new Carton(null,12,null),
                null,null,null,null,null,null,null,16,List.of(),List.of());
        var service = new PickSessions();
        service.sessions = new Memory();
        service.actor = new CurrentActor();
        service.products = (ProductRepository) Proxy.newProxyInstance(ProductRepository.class.getClassLoader(),
                new Class<?>[] { ProductRepository.class }, (p, method, values) -> {
                    if ("byCartonCode".equals(method.getName()) && EAN.equals(values[0])) return List.of(product);
                    throw new AssertionError("Unexpected product or stock operation " + method.getName());
                });
        var start = command("START", 0, 0);
        var open = service.apply(ID, start);
        require(open.equals(service.apply(ID, start)) && open.session().orderId() == null && open.scanned() == 0);
        var scan = command("SCAN", 0, 1);
        var one = service.apply(ID, scan);
        require(one.equals(service.apply(ID, scan)) && one.scanned() == 1 && one.session().pieces() == 12);
        reject(service, command("SCAN",0,1));
        service.apply(ID, command("NEW", 1, 0));
        reject(service, command("NEW",2,0));
        var two = service.apply(ID, command("SCAN",2,2));
        require(two.scanned() == 2 && two.units().size() == 2 && two.session().pieces() == 24);
        var left = service.apply(ID, command("UNDO",3,1));
        require(left.scanned() == 1 && left.units().getFirst().lines().isEmpty() && left.units().getLast().lines().size() == 1);
        reject(service, command("UNDO",4,1));
        require(service.apply(ID, command("ARCHIVE",4,0)).session().archived());
        reject(service, command("SCAN",5,1));
        require(service.apply(ID, command("RESTORE",5,0)).blocked() == null && service.get(ID).session().pieces() == 12);
        require(service.list().getFirst().revision() == 6);
        System.out.println("Standalone pick session checks passed");
    }
    private static void reject(PickSessions service, PickSessions.Input input) {
        try {
            service.apply(ID, input);
            throw new AssertionError("Unexpectedly accepted");
        } catch (BusinessRuleException expected) { }
    }
    private static void require(boolean value) {
        if (!value) throw new AssertionError();
    }
}
