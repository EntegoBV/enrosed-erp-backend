package be.enrosed.sales.application;

import be.enrosed.catalog.application.port.out.ProductRepository;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.PalletScans.Last;
import be.enrosed.sales.application.PalletScans.Line;
import be.enrosed.sales.application.PalletScans.Unit;
import be.enrosed.sales.application.port.out.PickSessionStore;
import be.enrosed.sales.application.port.out.PickSessionStore.Change;
import be.enrosed.sales.application.port.out.PickSessionStore.Contents;
import be.enrosed.sales.application.port.out.PickSessionStore.Session;
import be.enrosed.sales.application.port.out.SalesLoadRecordStore;
import be.enrosed.sales.domain.*;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.CurrentActor;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Pick full outer cartons without choosing a customer. A draft only exists after an explicit ORDER. */
@ApplicationScoped
public class PickSessions {
    public record Info(String id, String title, String by, Instant at, long revision, int scanned, int pieces,
                       int positions, boolean archived, Long orderId, String orderNumber, Long customerId, String customer) {}
    public record Input(String requestId, String action, long base, int position, long productId, String code,
                        Integer confirmedPieces, String title, Long customerId, Long targetOrderId) {}

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("dd/MM · HH:mm").withZone(ZoneId.of("Europe/Brussels"));
    private static final Set<String> ACTIONS = Set.of("START", "SCAN", "MANUAL", "UNDO", "NEW", "NAME", "ORDER", "ARCHIVE", "RESTORE");
    @Inject PickSessionStore sessions;
    @Inject ProductRepository products;
    @Inject CurrentActor actor;
    @Inject CustomerService customers;
    @Inject SalesOrderService orders;
    @Inject PalletScans scans;
    @Inject SalesLoadRecordStore locks;

    @Transactional public List<Info> list() { return sessions.list(); }

    @Transactional public PalletScans.View get(String id) {
        return view(sessions.read(uuid(id), false).orElseThrow(() -> new BusinessRuleException("Deze scansessie bestaat niet meer.")));
    }

    @Transactional public Line article(String sku) {
        if (sku == null || sku.isBlank() || sku.length() > 120) throw new BusinessRuleException("Geef de artikelcode in.");
        return PalletScanPlan.fullCarton(products.findBySku(sku.strip())
                .orElseThrow(() -> new BusinessRuleException("Geen artikel met deze artikelcode.")));
    }

    private static String uuid(String value) {
        try {
            if (value != null && value.length() == 36) return UUID.fromString(value).toString();
        } catch (IllegalArgumentException ignored) { }
        throw SalesLoadRecords.badRequest("Ongeldige sessie of scanreferentie.");
    }

    private static BusinessRuleException changed() {
        return new BusinessRuleException("De sessie is gewijzigd. Controleer de laatste aantallen en probeer opnieuw.");
    }

    private static Unit empty(int position) { return new Unit(position, "Pallet " + position, null, List.of()); }

    private static PalletScans.View view(Session s) {
        Info i = s.info();
        String blocked = i.orderId() != null ? "Gekoppeld aan " + i.orderNumber() + "."
                : i.archived() ? "Deze scansessie is gearchiveerd." : null;
        // Zero means no target quantity. The contents are the actual boxes, grouped per physical pallet.
        return new PalletScans.View(0, i.title(), false, i.id(), 1, i.revision(), false, blocked,
                s.contents().units(), 0, i.scanned(), 0, s.contents().last(), true, false, false, List.of(), i);
    }

    private Line byCode(String code) {
        if (code == null) throw new BusinessRuleException("Ongeldige omdooscode. Scan opnieuw.");
        var matches = products.byCartonCode(code, code.length() == 13 ? "0" + code : code);
        var outer = matches.stream().filter(p -> code.equals(PalletScanPlan.gtin(p.barcodes().outer()))).toList();
        if (outer.isEmpty()) throw new BusinessRuleException(matches.isEmpty()
                ? "Onbekende omdoos. Controleer het etiket of gebruik de artikelcode." : "Artikelcode. Scan de omdoos.");
        if (outer.size() != 1) throw new BusinessRuleException("Meerdere artikelen hebben deze omdooscode. Gebruik de artikelcode.");
        return PalletScanPlan.fullCarton(outer.getFirst());
    }

    @Transactional
    public PalletScans.View apply(String rawId, Input in) {
        if (in == null || in.action() == null || !ACTIONS.contains(in.action())) {
            throw SalesLoadRecords.badRequest("Kies een geldige scanactie.");
        }
        String id = uuid(rawId);
        String request = uuid(in.requestId());
        var who = actor.current();
        Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Session session = sessions.read(id, true).orElse(null);
        if ("START".equals(in.action())) {
            if (session != null) return view(session);
            var info = new Info(id, "Telling " + CLOCK.format(at), who.displayName(), at, 0, 0, 0, 1, false, null, null, null, null);
            var fresh = new Session(info, new Contents(List.of(empty(1)), null));
            sessions.save(fresh, new Change(request, id, "START", 0, 0, 0, 0, null, who.username(), at));
            return view(fresh);
        }
        if (session == null) throw new BusinessRuleException("Open de scansessie opnieuw.");
        Info info = session.info();
        Change prior = sessions.request(request).orElse(null);
        if (prior != null) {
            if (!id.equals(prior.sessionId()) || !who.username().equals(prior.actor()) || !in.action().equals(prior.action())
                    || prior.revision() != in.base() + 1 || prior.position() != in.position()
                    || ("SCAN".equals(in.action()) && !Objects.equals(prior.code(), PalletScanPlan.gtin(in.code())))
                    || (in.productId() > 0 && prior.productId() != in.productId())
                    || ("ORDER".equals(in.action()) && (!Objects.equals(info.customerId(), in.customerId())
                        || in.targetOrderId() != null && !Objects.equals(info.orderId(), in.targetOrderId())))) throw changed();
            return view(session);
        }
        if (in.base() != info.revision()) throw changed();
        if (info.orderId() != null) throw new BusinessRuleException("Deze sessie hoort al bij " + info.orderNumber() + ".");
        if (info.archived() != "RESTORE".equals(in.action())) throw changed();

        var units = new ArrayList<>(session.contents().units());
        long revision = info.revision() + 1;
        String title = info.title(), code = null, number = null, customerName = null;
        Long linked = null, customerId = null;
        boolean archived = false;
        int cartons = info.scanned(), pieces = info.pieces(), deltaPieces = 0;
        long productId = 0;
        Last last = session.contents().last();
        switch (in.action()) {
            case "NAME" -> {
                title = in.title() == null ? "" : in.title().strip().replaceAll("\\s+", " ");
                if (title.isBlank() || title.length() > 96) throw new BusinessRuleException("Geef de sessie een naam van maximaal 96 tekens.");
            }
            case "ARCHIVE" -> archived = true;
            case "RESTORE" -> { /* The contents never change on archive or restore. */ }
            case "NEW" -> {
                if (units.getLast().lines().isEmpty()) throw new BusinessRuleException("Gebruik eerst de lege pallet.");
                if (units.size() >= SalesLoadRecords.MAX_UNITS) throw new BusinessRuleException("Het maximum aantal pallets is bereikt.");
                units.add(empty(units.size() + 1));
                last = null;
            }
            case "ORDER" -> {
                if (cartons == 0) throw new BusinessRuleException("Scan eerst een omdoos.");
                if (in.customerId() == null || in.customerId() <= 0) throw new BusinessRuleException("Kies een klant.");
                var customer = customers.get(in.customerId());
                var order = link(units, customer, in.targetOrderId());
                linked = order.id();
                number = order.numberOrConceptLabel();
                customerId = customer.id();
                customerName = customer.company() == null || customer.company().isBlank() ? customer.contact() : customer.company();
            }
            default -> {
                if (in.position() < 1 || in.position() > units.size()) throw changed();
                var unit = units.get(in.position() - 1);
                var rows = new ArrayList<>(unit.lines());
                boolean undo = "UNDO".equals(in.action());
                Line box;
                if ("SCAN".equals(in.action())) {
                    code = PalletScanPlan.gtin(in.code());
                    box = byCode(code);
                } else if (undo) {
                    box = rows.stream().filter(l -> l.productId() == in.productId()).findFirst()
                            .orElseThrow(() -> new BusinessRuleException("Deze doos staat niet op deze pallet."));
                } else {
                    box = PalletScanPlan.fullCarton(products.findById(in.productId())
                            .orElseThrow(() -> new NotFoundException("Artikel", in.productId())));
                    if (!Objects.equals(in.confirmedPieces(), box.perCarton())) throw changed();
                }
                productId = box.productId();
                if (!undo && units.stream().flatMap(u -> u.lines().stream()).anyMatch(l ->
                        l.productId() == box.productId() && l.perCarton() != box.perCarton())) {
                    throw new BusinessRuleException("De doosinhoud is veranderd. Controleer de al getelde dozen.");
                }
                int count = 0;
                for (int j = 0; j < rows.size(); j++) if (rows.get(j).productId() == productId) {
                    count = rows.remove(j).scanned();
                    break;
                }
                count += undo ? -1 : 1;
                if (count > 0) rows.addFirst(box.quantity(count, List.of(), count, revision));
                units.set(unit.position() - 1, new Unit(unit.position(), unit.label(), null, List.copyOf(rows)));
                deltaPieces = undo ? -box.perCarton() : box.perCarton();
                cartons = Math.addExact(cartons, undo ? -1 : 1);
                pieces = Math.addExact(pieces, deltaPieces);
                last = new Last(in.action(), unit.position(), productId, box.perCarton(), who.displayName(), at);
            }
        }
        var next = new Info(id, title, who.displayName(), at, revision, cartons, pieces, units.size(), archived,
                linked, number, customerId, customerName);
        var saved = new Session(next, new Contents(List.copyOf(units), last));
        sessions.save(saved, new Change(request, id, in.action(), revision, in.position(), productId,
                deltaPieces, code, who.username(), at));
        return view(saved);
    }

    /** A single transaction creates or fills just one empty concept, then carries the count across. */
    private SalesOrder link(List<Unit> units, Customer customer, Long target) {
        var loaded = units.stream().filter(u -> !u.lines().isEmpty()).toList();
        var totals = new LinkedHashMap<Long, Integer>();
        for (Unit unit : loaded) for (Line row : unit.lines()) {
            totals.merge(row.productId(), Math.multiplyExact(row.scanned(), row.perCarton()), Math::addExact);
        }
        var catalog = products.findAllById(totals.keySet()).stream().collect(Collectors.toMap(Product::id, Function.identity()));
        for (Unit unit : loaded) for (Line row : unit.lines()) {
            var product = catalog.get(row.productId());
            if (product == null || !product.active() || product.carton() == null
                    || product.carton().piecesPerCarton() != row.perCarton()) {
                throw new BusinessRuleException("Controleer " + row.sku() + ". Het artikel of de doosinhoud is gewijzigd.");
            }
        }
        var lines = totals.entrySet().stream().map(entry -> {
            var line = new SalesOrderLine(null, entry.getKey(), entry.getValue(), null, null, null);
            return SalesPricingCalculator.chargedQuantity(line, catalog.get(entry.getKey()), false) == line.quantity()
                    ? line : line.withPerPiece(true);
        }).toList();
        var pallets = loaded.stream().map(u -> new OrderPallet(null, u.label(), null, null, u.lines().stream()
                .map(l -> new OrderPallet.Item(l.productId(), l.scanned())).toList(), null)).toList();
        SalesOrder draft;
        if (target == null) {
            draft = orders.create(customer.id(), customer.countryCode(), customer.incoterm(), DocumentType.OFFERTE);
        } else {
            if (!locks.lockOrder(target)) throw new NotFoundException("Verkooporder", target);
            draft = orders.get(target);
            if (draft.status() != QuoteStatus.CONCEPT || draft.docType() != DocumentType.OFFERTE || draft.archivedAt() != null
                    || !Objects.equals(draft.customerId(), customer.id()) || draft.goodsShippedAt() != null || draft.sentAt() != null
                    || draft.onKar() || draft.loadMode() != LoadMode.PALLETS || !draft.lines().isEmpty()
                    || !draft.extraLines().isEmpty() || !draft.pallets().isEmpty() || locks.find(target).isPresent()
                    || !SalesOrder.DIRECT_CHANNEL.equals(draft.salesChannel()) || draft.purpose() != SalesPurpose.STANDARD) {
                throw new BusinessRuleException("Kies een lege, nieuwe conceptofferte van deze klant.");
            }
        }
        var saved = orders.update(draft.id(), draft.withLinesAndPallets(lines, pallets), false, null);
        scans.adopt(saved.id(), loaded);
        return saved;
    }
}
