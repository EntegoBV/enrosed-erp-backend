package be.enrosed.sales.application;

import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.port.out.PalletScanStore;
import be.enrosed.sales.application.port.out.PalletScanStore.Event;
import be.enrosed.sales.application.port.out.SalesLoadRecordStore;
import be.enrosed.sales.domain.SalesOrderLine;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.CurrentActor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** One confirmed carton per request. Neither picking nor completion ships, reserves or edits the order. */
@ApplicationScoped
public class PalletScans {
    public record Input(String requestId, String planId, long round, String action, int position,
                        long productId, String code, long base, Integer confirmedPieces) {}
    public record Line(long productId, String sku, String name, String photoUrl, String outer, String inner, String article,
                       int perCarton, int expected, List<Integer> partials, int scanned, long lastId) {
        Line withCount(int value, long last) {
            return new Line(productId, sku, name, photoUrl, outer, inner, article, perCarton, expected, partials, value, last);
        }
        int piecesAt(int index) {
            int part = index - (expected - partials.size());
            return part < 0 ? perCarton : partials.get(part);
        }
    }
    public record Unit(int position, String label, String type, List<Line> lines) {}
    public record Last(String action, int position, long productId, int pieces, String by, Instant at) {}
    public record View(long orderId, String number, boolean trolley, String planId, long round, long revision,
                       boolean changed, String blocked, List<Unit> units, int total, int scanned, int previousScanned, Last last) {}

    @Inject PalletScanStore scans;
    @Inject SalesLoadRecordStore locks;
    @Inject SalesOrderService orders;
    @Inject QuoteService quotes;
    @Inject ProductRepository products;
    @Inject CurrentActor actor;

    private PalletScanPlan plan(long id) {
        var order = orders.get(id);
        PalletScanPlan.eligible(order);
        var ids = order.lines().stream().map(SalesOrderLine::productId).filter(Objects::nonNull).distinct().toList();
        var byId = products.findAllById(ids).stream().collect(Collectors.toMap(Product::id, Function.identity()));
        return PalletScanPlan.build(order, quotes.slipUnits(order, byId), byId, orders.keepsExactQuantities(order));
    }

    private List<PalletScanStore.Count> counts(long id, Event last) {
        return last == null ? List.of() : scans.counts(id, last.round(), last.id());
    }

    @Transactional
    public View get(long id) {
        var plan = plan(id);
        var last = scans.latest(id).orElse(null);
        return plan.view(last, counts(id, last));
    }

    @Transactional
    public View apply(long id, Input input) {
        if (input == null || input.action() == null || !Set.of("SCAN", "MANUAL", "UNDO", "RESTART").contains(input.action())
                || input.requestId() == null || input.planId() == null || input.requestId().length() != 36) {
            throw SalesLoadRecords.badRequest("Onvolledige scan. Open de pallet opnieuw.");
        }
        String request;
        try {
            request = UUID.fromString(input.requestId()).toString();
        } catch (IllegalArgumentException ex) {
            throw SalesLoadRecords.badRequest("Ongeldige scanreferentie.");
        }
        // The same lock as the 3D load editor, without taking a website order into processing.
        if (!locks.lockOrder(id)) throw new NotFoundException("Verkooporder", id);
        var plan = plan(id);
        var last = scans.latest(id).orElse(null);
        var counts = counts(id, last);
        View current = plan.view(last, counts);
        var who = actor.current();
        var duplicate = scans.request(id, request).orElse(null);
        if (duplicate != null) {
            if (!duplicate.username().equals(who.username()) || !duplicate.plan().equals(input.planId())
                    || !duplicate.action().equals(input.action()) || duplicate.position() != input.position()
                    || duplicate.productId() != input.productId() || duplicate.round() != current.round()
                    || !current.planId().equals(input.planId())) throw conflict();
            return current;
        }
        if (current.blocked() != null) throw new BusinessRuleException(current.blocked());
        if (input.round() != current.round() || !current.planId().equals(input.planId())) throw conflict();
        long round = current.round();
        int pieces = 0;
        int delta = 0;
        if ("RESTART".equals(input.action())) {
            if (!current.changed() || input.base() != current.revision() || input.position() != 0 || input.productId() != 0) {
                throw conflict();
            }
            round++;
        } else {
            if (current.changed()) throw conflict();
            var line = plan.resolve(current, input);
            // Independent products/pallets never block one another. A second device counting the same line
            // must see the latest number first, especially when it is about to confirm a partial carton.
            if (input.base() != line.lastId()) throw conflict();
            delta = "UNDO".equals(input.action()) ? -1 : 1;
            pieces = line.piecesAt(delta == 1 ? line.scanned() : line.scanned() - 1);
            if (delta > 0 && pieces < line.perCarton() && !Objects.equals(input.confirmedPieces(), pieces)) {
                throw new BusinessRuleException("Controleer de gedeeltelijke omdoos met " + pieces + " stuks.");
            }
        }
        Event saved = scans.append(new Event(0, id, request, current.planId(), round, input.action(), input.position(),
                input.productId(), pieces, delta, who.username(), who.displayName(), Instant.now().truncatedTo(ChronoUnit.MILLIS)));
        if (delta == 0) return plan.view(saved, List.of());
        var fresh = new ArrayList<>(counts);
        fresh.removeIf(row -> row.position() == input.position() && row.productId() == input.productId());
        var line = current.units().get(input.position() - 1).lines().stream()
                .filter(row -> row.productId() == input.productId()).findFirst().orElseThrow();
        fresh.add(new PalletScanStore.Count(input.position(), input.productId(), line.scanned() + delta, saved.id()));
        return plan.view(saved, fresh);
    }

    private static BusinessRuleException conflict() {
        return new BusinessRuleException("De scanstand of laadindeling is gewijzigd. Controleer de nieuwste aantallen.");
    }
}
