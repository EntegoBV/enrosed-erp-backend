package be.enrosed.sales.application;

import be.enrosed.catalog.application.BarcodeValidator;
import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Product;
import be.enrosed.sales.application.port.out.PalletScanStore.Count;
import be.enrosed.sales.application.port.out.PalletScanStore.Event;
import be.enrosed.sales.domain.LoadMode;
import be.enrosed.sales.domain.QuoteStatus;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.shared.BusinessRuleException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The printed units, with the number of sales units in each part-filled carton. No prices or stock mutations. */
record PalletScanPlan(long orderId, String number, boolean trolley, String key, String blocked,
                      List<PalletScans.Unit> units, int total, List<PalletScans.Line> orderLines) {
    private static final BarcodeValidator BARCODES = new BarcodeValidator();

    static String gtin(String value) {
        String s = value == null ? "" : value.strip();
        if (s.isEmpty() || s.length() > 14 || !BARCODES.validate(s).valid()) return null;
        // A GTIN-13 scanner and an ITF reader returning the same GTIN with a leading zero agree.
        return s.length() == 14 && s.charAt(0) == '0' ? s.substring(1) : s;
    }

    private static final class Goods {
        final Product product;
        final int per;
        final List<Integer> partials = new ArrayList<>();
        int cartons;
        int assigned;

        Goods(Product product) {
            this.product = product;
            per = product.carton() == null ? 1 : Math.max(1, product.carton().piecesPerCarton());
        }

        void add(int pieces) {
            Carton carton = product.carton() == null ? Carton.empty() : product.carton();
            cartons = Math.addExact(cartons, carton.cartonsFor(pieces));
            if (pieces % per != 0) partials.add(pieces % per);
        }

        PalletScans.Line assign(int count) {
            int full = cartons - partials.size();
            int start = Math.max(0, assigned - full);
            assigned = Math.addExact(assigned, count);
            int end = Math.max(0, assigned - full);
            if (assigned > cartons) throw invalidPlan();
            var codes = product.barcodes();
            String outer = codes == null ? null : gtin(codes.outer());
            String inner = codes == null ? null : gtin(codes.inner());
            var photo = product.photoForSalesDocument();
            String url = photo == null ? null : "/api/products/" + product.id() + "/photos/" + photo.id();
            String sku = product.sku() == null || product.sku().isBlank() ? "#" + product.id() : product.sku();
            return new PalletScans.Line(product.id(), sku, product.name() == null ? sku : product.nameWithColour(), url, outer,
                    inner, gtin(product.canonicalBarcode()), per, count, List.copyOf(partials.subList(start, end)), 0, 0);
        }
    }

    static PalletScans.Line fullCarton(Product product) {
        if (!product.active() || product.carton() == null || product.carton().piecesPerCarton() <= 0) {
            throw new BusinessRuleException("Controleer of het artikel actief is en de inhoud van de omdoos is ingevuld.");
        }
        var goods = new Goods(product);
        goods.add(goods.per);
        return goods.assign(1);
    }

    static void eligible(SalesOrder order) {
        if (order.isCreditNote() || order.isPartnerAdvance() || order.loadMode() != LoadMode.PALLETS) {
            throw new BusinessRuleException("Dit document heeft geen pallets of karren om te scannen.");
        }
    }

    static PalletScanPlan build(SalesOrder order, List<QuoteService.SlipUnit> layout, Map<Long, Product> products, boolean exact) {
        eligible(order);
        Map<Long, Goods> goods = new LinkedHashMap<>();
        for (var line : order.lines()) {
            if (line.isUnavailable() || line.productId() == null || line.quantity() <= 0) continue;
            Product product = products.get(line.productId());
            if (product == null) throw invalidPlan();
            goods.computeIfAbsent(line.productId(), id -> new Goods(product))
                    .add(SalesPricingCalculator.chargedQuantity(line, product, exact));
        }
        if (goods.isEmpty()) throw new BusinessRuleException("Deze order bevat geen te laden omdozen.");

        String blocked = null;
        if (order.goodsShippedAt() != null) blocked = "Deze bestelling is al verzonden.";
        else if (order.archivedAt() != null || order.status() == QuoteStatus.GEANNULEERD
                || order.status() == QuoteStatus.AFGEWEZEN || order.status() == QuoteStatus.VERLOPEN) {
            blocked = "Deze bestelling is niet meer actief.";
        }
        List<PalletScans.Unit> units = new ArrayList<>();
        boolean kar = order.onKar();
        // Only a change to the actual picking instructions invalidates a round. A new price or note does not.
        StringBuilder stamp = new StringBuilder().append(order.id()).append('/').append(order.customerId()).append('/').append(kar);
        List<PalletScans.Line> ordered = new ArrayList<>();
        Map<Long, Long> totals = new HashMap<>();
        for (var unit : layout) for (var item : unit.items()) {
            if (item.cartons() > 0) totals.merge(item.productId(), (long) item.cartons(), Long::sum);
        }
        for (Goods row : goods.values()) {
            var line = row.assign(row.cartons);
            row.assigned = 0;
            ordered.add(line);
            stamp.append('/').append(line.productId()).append(':').append(line.expected()).append(':')
                    .append(line.perCarton()).append(':').append(line.partials()).append(':').append(line.outer());
        }
        // An incomplete plan must never turn green. Self-loading still accounts for every ordered carton.
        boolean valid = goods.values().stream().allMatch(g -> totals.getOrDefault(g.product.id(), 0L) == g.cartons);
        if (!valid) layout = List.of();
        for (var unit : layout) {
            Map<Long, Integer> byProduct = new LinkedHashMap<>();
            for (var item : unit.items()) {
                if (goods.containsKey(item.productId()) && item.cartons() > 0) {
                    byProduct.merge(item.productId(), item.cartons(), Math::addExact);
                }
            }
            if (byProduct.isEmpty()) continue;
            int position = units.size() + 1;
            String label = unit.label() == null || unit.label().isBlank() ? (kar ? "Kar " : "Pallet ") + position
                    : kar ? QuoteService.asKarLabel(unit.label()) : unit.label().strip();
            stamp.append('|').append(position).append('/').append(label.length()).append(':').append(label);
            List<PalletScans.Line> lines = new ArrayList<>();
            for (var entry : byProduct.entrySet()) {
                PalletScans.Line line = goods.get(entry.getKey()).assign(entry.getValue());
                lines.add(line);
                stamp.append('/').append(line.productId()).append(':').append(line.expected()).append(':')
                        .append(line.perCarton()).append(':').append(line.partials()).append(':').append(line.outer());
            }
            units.add(new PalletScans.Unit(position, label, unit.type(), List.copyOf(lines)));
        }
        int total = goods.values().stream().mapToInt(g -> g.cartons).reduce(0, Math::addExact);
        return new PalletScanPlan(order.id(), order.numberOrConceptLabel(), kar, digest(stamp), blocked, List.copyOf(units), total, List.copyOf(ordered));
    }

    private static BusinessRuleException invalidPlan() {
        return new BusinessRuleException("De verdeling op de pakbon klopt niet met de order. Controleer eerst de laadindeling.");
    }

    private static String digest(StringBuilder stamp) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(stamp.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Slot(int position, long productId) {}

    /** Actual carton contents travel with the physical pallet, even when a part-filled box is loaded first. */
    private static final class Picked {
        int cartons;
        long last;
        final List<Integer> partials = new ArrayList<>();
        void add(Count count, int per) {
            if (count.cartons() < 0 || count.pieces() < 1 || count.pieces() > per) throw invalidPlan();
            cartons = Math.addExact(cartons, count.cartons());
            last = Math.max(last, count.lastId());
            if (count.pieces() < per) {
                for (int i = 0; i < count.cartons(); i++) partials.add(count.pieces());
            }
        }

        boolean fits(PalletScans.Line line) {
            if (line == null || cartons > line.expected()) return false;
            int partial = Math.max(0, cartons - (line.expected() - line.partials().size()));
            return partials.stream().sorted().toList().equals(line.partials().stream().limit(partial).sorted().toList());
        }
    }

    PalletScans.View view(Event last, List<Count> counts, Event setup) {
        boolean changed = last != null && !key.equals(last.plan());
        boolean free = units.isEmpty() || (!changed && setup != null && ("FREE".equals(setup.action()) || "NEW".equals(setup.action())));
        int size = free ? (changed || setup == null ? 1 : Math.max(1, setup.position())) : units.size();
        Map<Long, PalletScans.Line> articles = new LinkedHashMap<>();
        for (var line : orderLines) articles.put(line.productId(), line);
        Map<Slot, PalletScans.Line> targets = new HashMap<>();
        for (var unit : units) for (var line : unit.lines()) targets.put(new Slot(unit.position(), line.productId()), line);
        Map<Slot, Picked> picked = new LinkedHashMap<>();
        Map<Long, Picked> across = new HashMap<>();
        int amount = 0;
        for (Count count : counts) {
            amount = Math.addExact(amount, count.cartons());
            if (changed) continue;
            var article = articles.get(count.productId());
            if (article == null) throw invalidPlan();
            var slot = new Slot(count.position(), count.productId());
            picked.computeIfAbsent(slot, ignored -> new Picked()).add(count, article.perCarton());
            across.computeIfAbsent(count.productId(), ignored -> new Picked()).add(count, article.perCarton());
        }
        boolean fits = !units.isEmpty() && picked.entrySet().stream().allMatch(entry -> entry.getValue().cartons == 0
                || entry.getValue().fits(targets.get(entry.getKey())));
        if (!free && !fits) throw invalidPlan();

        List<PalletScans.Line> overview = new ArrayList<>();
        Map<Integer, List<PalletScans.Line>> loaded = new HashMap<>();
        if (free) {
            for (var line : orderLines) {
                Picked n = across.getOrDefault(line.productId(), new Picked());
                List<Integer> remaining = new ArrayList<>(line.partials());
                for (Integer part : n.partials) if (!remaining.remove(part)) throw invalidPlan();
                if (line.expected() - n.cartons < remaining.size()) throw invalidPlan();
                overview.add(line.quantity(line.expected(), remaining, n.cartons, n.last));
            }
            picked.forEach((slot, n) -> {
                if (n.cartons == 0) return;
                if (slot.position() > size) throw invalidPlan();
                var line = articles.get(slot.productId());
                loaded.computeIfAbsent(slot.position(), ignored -> new ArrayList<>())
                        .add(line.quantity(n.cartons, n.partials, n.cartons, n.last));
            });
        }
        List<PalletScans.Unit> current = new ArrayList<>();
        for (int index = 1; index <= size; index++) {
            var unit = index <= units.size() ? units.get(index - 1) : null;
            String label = unit != null ? unit.label() : (trolley ? "Kar " : "Pallet ") + index;
            List<PalletScans.Line> lines = new ArrayList<>();
            if (free) {
                lines.addAll(loaded.getOrDefault(index, List.of()));
                lines.sort(java.util.Comparator.comparingLong(PalletScans.Line::productId));
            } else {
                for (var line : unit.lines()) {
                    Picked n = picked.get(new Slot(index, line.productId()));
                    lines.add(n == null ? line : line.withCount(n.cartons, n.last));
                }
            }
            current.add(new PalletScans.Unit(index, label, unit == null ? null : unit.type(), List.copyOf(lines)));
        }
        var recent = last == null || changed || last.delta() == 0 ? null
                : new PalletScans.Last(last.action(), last.position(), last.productId(), last.pieces(), last.displayName(), last.at());
        return new PalletScans.View(orderId, number, trolley, key, last == null ? 1 : last.round(),
                last == null ? 0 : last.id(), changed, blocked, List.copyOf(current), total,
                changed ? 0 : amount, changed ? amount : 0, recent, free, !units.isEmpty(), fits, List.copyOf(overview), null);
    }

    PalletScans.Line resolve(PalletScans.View current, PalletScans.Input input) {
        if (input.position() < 1 || input.position() > current.units().size()) throw new BusinessRuleException("Kies eerst een pallet of kar.");
        var chosen = current.units().get(input.position() - 1);
        long productId = input.productId();
        if ("SCAN".equals(input.action())) {
            String code = gtin(input.code());
            if (code == null) throw new BusinessRuleException("Ongeldige omdooscode. Scan opnieuw.");
            var matches = new HashSet<Long>();
            boolean inner = false;
            for (var line : orderLines) {
                if (code.equals(line.outer())) matches.add(line.productId());
                if (code.equals(line.inner()) || code.equals(line.article())) inner = true;
            }
            if (matches.isEmpty()) throw new BusinessRuleException(inner
                    ? "Dit is een artikelcode. Scan de omdoos." : "Deze omdoos hoort niet bij deze order.");
            if (matches.size() != 1 || !matches.contains(productId)) {
                throw new BusinessRuleException("De omdooscode past niet bij dit artikel. Controleer de code.");
            }
        }
        var result = chosen.lines().stream().filter(line -> line.productId() == productId).findFirst().orElse(null);
        if (current.free()) {
            var ordered = current.orderLines().stream().filter(line -> line.productId() == productId).findFirst()
                    .orElseThrow(() -> new BusinessRuleException("Dit artikel hoort niet bij deze order."));
            if (!"UNDO".equals(input.action())) {
                if (ordered.scanned() >= ordered.expected()) throw new BusinessRuleException("Alle omdozen van dit artikel zijn al geteld.");
                return ordered;
            }
            if (result != null) result = result.withCount(result.scanned(), ordered.lastId());
        }
        if ("UNDO".equals(input.action())) {
            if (result == null || result.scanned() == 0) throw new BusinessRuleException("Er is geen doos om terug te nemen.");
            return result;
        }
        if (result != null && result.scanned() < result.expected()) return result;
        for (var unit : current.units()) {
            if (unit.lines().stream().anyMatch(line -> line.productId() == productId && line.scanned() < line.expected())) {
                throw new BusinessRuleException("Deze omdoos hoort op " + unit.label() + ".");
            }
        }
        throw new BusinessRuleException(result == null ? "Dit artikel hoort niet op deze pallet." : "Alle omdozen van dit artikel zijn al geteld.");
    }
}
