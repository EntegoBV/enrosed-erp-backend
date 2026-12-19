package be.enrosed.sales.application;

import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.port.out.PalletScanStore;
import be.enrosed.sales.application.port.out.PalletScanStore.Event;
import be.enrosed.sales.application.port.out.SalesLoadRecordStore;
import be.enrosed.sales.application.port.out.QuoteDocumentRenderer;
import be.enrosed.sales.application.port.out.SalesPdfOptions;
import be.enrosed.sales.domain.SalesOrderLine;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.CurrentActor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
                        long productId, String code, long base, Integer confirmedPieces, boolean free) {}
    public record Line(long productId, String sku, String name, String photoUrl, String outer, String inner, String article,
                       int perCarton, int expected, List<Integer> partials, int scanned, long lastId) {
        Line withCount(int value, long last) {
            return new Line(productId, sku, name, photoUrl, outer, inner, article, perCarton, expected, partials, value, last);
        }
        int piecesAt(int index) {
            int part = index - (expected - partials.size());
            return part < 0 ? perCarton : partials.get(part);
        }
        Line quantity(int cartons, List<Integer> partial, int placed, long last) {
            return new Line(productId, sku, name, photoUrl, outer, inner, article, perCarton, cartons,
                    List.copyOf(partial), placed, last);
        }
    }
    public record Unit(int position, String label, String type, List<Line> lines) {}
    public record Last(String action, int position, long productId, int pieces, String by, Instant at) {}
    public record View(long orderId, String number, boolean trolley, String planId, long round, long revision,
                       boolean changed, String blocked, List<Unit> units, int total, int scanned, int previousScanned, Last last,
                       boolean free, boolean planAvailable, boolean fitsPlan, List<Line> orderLines,
                       @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                       PickSessions.Info session) {}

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

    private View snapshot(PalletScanPlan plan, Event last) {
        Event setup = last == null || last.delta() == 0 ? last
                : scans.setup(plan.orderId(), last.round(), last.id()).orElse(null);
        return plan.view(last, last == null ? List.of() : scans.counts(plan.orderId(), last.round(), last.id()), setup);
    }

    @Transactional
    public View get(long id) {
        var plan = plan(id);
        return snapshot(plan, scans.latest(id).orElse(null));
    }

    /** A separate, price-free packing slip of the completed count. Keep the original 3D plan intact. */
    @Transactional
    public QuoteDocumentRenderer.Document slip(long id, long revision) {
        // A correction must fall entirely before or after producing this revision of the document.
        if (!locks.lockOrder(id)) throw new NotFoundException("Verkooporder", id);
        var state = get(id);
        if (state.revision() != revision || state.changed()) throw conflict();
        if (state.total() <= 0 || state.total() != state.scanned()) {
            throw new BusinessRuleException("Controleer eerst alle omdozen van de order.");
        }
        return quotes.packingSlip(id, SalesPdfOptions.forPackingSlip(false, false, true, true), null, state);
    }

    @Transactional
    public View apply(long id, Input input) {
        if (input == null || input.action() == null || !Set.of("SCAN", "MANUAL", "UNDO", "RESTART", "FREE", "PLAN", "NEW").contains(input.action())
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
        View current = snapshot(plan, last);
        var who = actor.current();
        var duplicate = scans.request(id, request).orElse(null);
        if (duplicate != null) {
            if (!duplicate.username().equals(who.username()) || !duplicate.plan().equals(input.planId())
                    || !duplicate.action().equals(input.action()) || (duplicate.delta() != 0 && duplicate.position() != input.position())
                    || duplicate.productId() != input.productId() || duplicate.round() != current.round()
                    || !current.planId().equals(input.planId())) throw conflict();
            return current;
        }
        if (current.blocked() != null) throw new BusinessRuleException(current.blocked());
        if (input.round() != current.round() || !current.planId().equals(input.planId()) || input.free() != current.free()) throw conflict();
        long round = current.round();
        int position = input.position();
        int pieces = 0;
        int delta = 0;
        if (current.changed() && !"RESTART".equals(input.action())) throw conflict();
        if ("RESTART".equals(input.action())) {
            if (!current.changed() || input.base() != current.revision() || input.position() != 0 || input.productId() != 0) {
                throw conflict();
            }
            round++;
        } else if (Set.of("FREE", "PLAN", "NEW").contains(input.action())) {
            if (input.productId() != 0 || input.position() != 0 || input.base() != current.revision()) throw conflict();
            if ("FREE".equals(input.action())) {
                if (current.free()) throw conflict();
                position = current.units().stream().filter(u -> u.lines().stream().anyMatch(l -> l.scanned() > 0))
                        .mapToInt(Unit::position).max().orElse(1);
            } else if ("PLAN".equals(input.action())) {
                if (!current.free() || !current.fitsPlan()) throw new BusinessRuleException("De geladen dozen passen niet op de geplande pallets.");
            } else {
                if (!current.free() || current.scanned() >= current.total()) throw conflict();
                if (current.units().getLast().lines().stream().noneMatch(line -> line.scanned() > 0)) {
                    throw new BusinessRuleException("De laatste laadplaats is nog leeg. Gebruik die eerst.");
                }
                position = current.units().size() + 1;
                if (position > SalesLoadRecords.MAX_UNITS) throw new BusinessRuleException("Het maximum aantal laadplaatsen is bereikt.");
            }
        } else {
            var line = plan.resolve(current, input);
            // Independent products/pallets never block one another. A second device counting the same line
            // must see the latest number first, especially when it is about to confirm a partial carton.
            if (input.base() != line.lastId()) throw conflict();
            delta = "UNDO".equals(input.action()) ? -1 : 1;
            pieces = line.piecesAt(delta == 1 ? line.scanned() : line.scanned() - 1);
            Last recent = current.last();
            if (delta < 0 && recent != null && !"UNDO".equals(recent.action())
                    && recent.position() == position && recent.productId() == input.productId()) pieces = recent.pieces();
            if (delta < 0 && input.confirmedPieces() != null && input.confirmedPieces() != pieces) throw conflict();
            if (delta > 0 && pieces < line.perCarton() && !Objects.equals(input.confirmedPieces(), pieces)) {
                throw new BusinessRuleException("Controleer de gedeeltelijke omdoos met " + pieces + " stuks.");
            }
        }
        Event saved = scans.append(new Event(0, id, request, current.planId(), round, input.action(), position,
                input.productId(), pieces, delta, who.username(), who.displayName(), Instant.now().truncatedTo(ChronoUnit.MILLIS)));
        return snapshot(plan, saved);
    }

    private static BusinessRuleException conflict() {
        return new BusinessRuleException("De scanstand of laadindeling is gewijzigd. Controleer de nieuwste aantallen.");
    }

    /** Record the initial physical contents in the same transaction as the new sales draft.
     * The session retains each individual scan. One entry per product and pallet avoids re-pricing each box. */
    @Transactional(Transactional.TxType.MANDATORY)
    void adopt(long id, List<Unit> loaded) {
        if (scans.latest(id).isPresent()) throw conflict();
        var plan = plan(id);
        if (plan.blocked() != null || plan.units().size() != loaded.size()) throw conflict();
        var who = actor.current();
        var at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        for (int i = 0; i < loaded.size(); i++) {
            var actual = loaded.get(i).lines();
            var planned = plan.units().get(i);
            if (actual.size() != planned.lines().size()) throw conflict();
            for (Line row : actual) {
                var target = planned.lines().stream().filter(p -> p.productId() == row.productId()).findFirst().orElseThrow(PalletScans::conflict);
                if (target.expected() != row.scanned() || target.perCarton() != row.perCarton() || !target.partials().isEmpty()) {
                    throw new BusinessRuleException("De order zou andere aantallen krijgen. De scansessie blijft ongewijzigd.");
                }
                scans.append(new Event(0, id, UUID.randomUUID().toString(), plan.key(), 1, "PICK", planned.position(),
                        row.productId(), row.perCarton(), row.scanned(), who.username(), who.displayName(), at));
            }
        }
    }
}
