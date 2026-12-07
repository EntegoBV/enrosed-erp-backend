package be.enrosed.sales.application;

import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.sales.domain.PalletSpec;
import be.enrosed.sales.domain.PricedOrder;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Where every omdoos of a counted load stands: the picture behind the website's load plan
 * (POST /api/v1/public/quotes/load, PublicQuoteService.load).
 *
 * Nothing is counted here. SalesPricingCalculator.price counts the carriers, and all it keeps of the
 * layout is each carrier's products (PricedOrder.AutoPallet): the packer's places are gone when
 * PalletCalculator.packedPallets returns. This class asks the packer again and answers places only
 * where they are the load that was counted:
 *
 * - PACKED: the whole load packed again on the floor the count chose, the counted number of carriers
 *   as the limit. Accepted only when nothing is left, there are as many carriers as were counted and
 *   every carrier holds exactly the products and omdozen the count lists for it. The packer has no
 *   randomness, so that second run is then the counted run, omdoos for omdoos.
 * - UNIT: where that is refused, the count stood on a layout in whole layers (packedPallets gave way
 *   to mixedPallets or separatePallets), and such a layout has no places. Each listed carrier's
 *   omdozen are then packed on one deck on their own; where they all go on, that run is its picture
 *   and its top the carrier's height. A carrier whose omdozen do not go on one deck that way has no
 *   picture: only its products and its counted height are answered.
 *
 * So a picture is always a load the packer itself placed inside the floor and the height, of exactly
 * the omdozen the count put on that carrier. No place is ever worked out by this class.
 *
 * The frozen counting path (PalletPacker, PalletCalculator.packedPallets / mixedPallets / fit,
 * SalesPricingCalculator.floorFor / loadOn) is not touched: of it this class only calls fit, units,
 * deck and pack, as PalletCalculator.fullLoad does. On purpose it REPEATS how loadOn builds a line's
 * load and how packedPallets builds the kinds and hands one size's boxes out to its products. The
 * comparison with the counted carriers guards that copy: should the two ever drift apart, the answer
 * is UNIT or no picture, never a wrong picture. When the path gets a new rule (PACKED_2), this class
 * follows it or answers UNIT.
 */
public final class LoadPlacer {

    private LoadPlacer() {
    }

    /** The boxes are the whole load as the count packed it. */
    public static final String PACKED = "PACKED";
    /** The boxes are this carrier's omdozen packed on their own. */
    public static final String UNIT = "UNIT";
    /** Why a product stands on no carrier: its omdoos sizes are missing. */
    public static final String NO_SIZE = "NO_SIZE";
    /** Why a product stands on no carrier: its omdoos fits none (too large, too high or too heavy). */
    public static final String NO_FIT = "NO_FIT";

    /** PalletCalculator keeps no state; fit is the one method used, as SalesPricingCalculator.loadOn uses it. */
    private static final PalletCalculator FITS = new PalletCalculator();

    /** One priced line: its product's omdoos and the omdozen the pricing counted for it. */
    public record Line(long productId, Carton carton, int cartons) {
    }

    /** A product's omdozen on one carrier. */
    public record Item(long productId, int cartons) {
    }

    /**
     * One counted carrier. {@code layout}: PACKED, UNIT or null (no picture). {@code heightCm}: the loaded
     * height with the base, to one decimal; the count's own for PACKED and without a picture, the top of
     * the carrier's own run for UNIT. {@code items}: its products in the order the layout laid them (the
     * count's order without a picture). {@code boxes}: null without a picture or past the drawing cap, else
     * per omdoos {@code {product, x, y, z, up, turned}}: the index into {@link Plan#products}, the lowest
     * corner in hundredths of a cm measured from the corner of the nominal floor (x along the length, z
     * across the width, y up from the floor's surface), up 0 upright, 1 on its long side, 2 on its end,
     * turned 1 for a quarter turn on the floor.
     */
    public record Unit(String layout, BigDecimal heightCm, List<Item> items, List<int[]> boxes) {
    }

    /** A product that stands on no carrier, once, with its omdozen: NO_SIZE or NO_FIT. */
    public record Left(long productId, int cartons, String reason) {
    }

    /**
     * {@code products}: the products that stand on a carrier, in line order; a box names one by its place
     * here. {@code units}: the counted carriers, in their order. {@code capped}: one or more carriers have
     * a picture but no boxes, only because of the drawing cap.
     */
    public record Plan(List<Long> products, List<Unit> units, List<Left> left, boolean capped) {
    }

    /** The kinds the packer loads, and per kind its products with the omdozen each still hands out. */
    private record Kinds(List<PalletPacker.Kind> kinds, Map<Integer, List<long[]>> members) {
    }

    /** What the answer still draws: boxes for the first carriers only, and at most so many boxes in all. */
    private static final class Cap {
        private final int units;
        private int boxes;
        private boolean passed;
        private boolean capped;

        Cap(int units, int boxes) {
            this.units = units;
            this.boxes = boxes;
        }

        /** Whether the carrier at this place still gets its boxes; once one does not, none after it does. */
        boolean draws(int place, int count) {
            if (!passed && place < units && count <= boxes) {
                boxes -= count;
                return true;
            }
            passed = true;
            capped = true;
            return false;
        }
    }

    /**
     * The places of a counted load. {@code lines}: the priced lines in their order. {@code spec}: the floor
     * the count chose (with its spill, or the nominal floor where the spill would have cost a carrier).
     * {@code counted}: the carriers of that count (totals.autoPallets). {@code maxUnits} / {@code maxBoxes}:
     * the drawing cap.
     */
    public static Plan place(List<Line> lines, PalletSpec spec, List<PricedOrder.AutoPallet> counted,
                             int maxUnits, int maxBoxes) {
        /* Every line's load as the count saw it; what is not placeable stands on no carrier under any rule. */
        List<PalletCalculator.Load> loads = new ArrayList<>(lines.size());
        LinkedHashMap<Long, Left> left = new LinkedHashMap<>();
        for (Line line : lines) {
            Carton carton = line.carton() == null ? Carton.empty() : line.carton();
            PalletCalculator.Load load = loadOn(spec, line.productId(), carton, line.cartons());
            loads.add(load);
            if (line.cartons() > 0 && !load.placeable()) {
                left.merge(line.productId(), new Left(line.productId(), line.cartons(), hasSize(carton) ? NO_FIT : NO_SIZE),
                        (first, more) -> new Left(first.productId(), first.cartons() + more.cartons(), first.reason()));
            }
        }
        /* The placeable loads per product, in line order: the first line's load with the product's omdozen. */
        LinkedHashMap<Long, PalletCalculator.Load> byProduct = new LinkedHashMap<>();
        for (PalletCalculator.Load load : loads) {
            if (!load.placeable()) continue;
            byProduct.merge(load.productId(), load, (first, more) -> new PalletCalculator.Load(first.productId(),
                    first.cartons() + more.cartons(), first.fit(), first.cartonHeightCm(), first.cartonWeightKg(), first.box()));
        }
        /* A box names its product by its place among the products on a carrier, in line order. */
        Set<Long> standing = new HashSet<>();
        for (PricedOrder.AutoPallet pallet : counted) {
            for (PricedOrder.AutoPallet.Item item : pallet.items()) standing.add(item.productId());
        }
        List<Long> products = new ArrayList<>();
        Map<Long, Integer> index = new HashMap<>();
        for (Line line : lines) {
            if (standing.contains(line.productId()) && !index.containsKey(line.productId())) {
                index.put(line.productId(), products.size());
                products.add(line.productId());
            }
        }
        if (counted.isEmpty()) return new Plan(products, List.of(), List.copyOf(left.values()), false);

        Cap cap = new Cap(maxUnits, maxBoxes);
        List<Unit> units = packed(byProduct, spec, counted, index, cap);
        if (units == null) {
            cap = new Cap(maxUnits, maxBoxes);
            units = new ArrayList<>(counted.size());
            for (int place = 0; place < counted.size(); place++) {
                units.add(alone(counted.get(place), place, byProduct, spec, index, cap));
            }
        }
        return new Plan(products, List.copyOf(units), List.copyOf(left.values()), cap.capped);
    }

    /**
     * The whole load packed again, as PalletCalculator.packedPallets packs it: every carrier PACKED, or
     * null when that run is not the counted layout.
     */
    private static List<Unit> packed(Map<Long, PalletCalculator.Load> byProduct, PalletSpec spec,
                                     List<PricedOrder.AutoPallet> counted, Map<Long, Integer> index, Cap cap) {
        Kinds kinds = kindsOf(byProduct.values());
        if (kinds == null) return null;
        PalletPacker.Result plan = PalletPacker.pack(kinds.kinds(), PalletPacker.deck(spec), counted.size());
        if (!plan.left().isEmpty() || plan.pallets().size() != counted.size()) return null;
        int cornerX = PalletPacker.units(spec.lengthSpillCm());
        int cornerZ = PalletPacker.units(spec.widthSpillCm());
        List<Unit> units = new ArrayList<>(counted.size());
        for (int place = 0; place < counted.size(); place++) {
            PalletPacker.Pallet pallet = plan.pallets().get(place);
            PricedOrder.AutoPallet listed = counted.get(place);
            List<int[]> boxes = cap.draws(place, pallet.boxes().size()) ? new ArrayList<>(pallet.boxes().size()) : null;
            LinkedHashMap<Long, Integer> cartons = handOut(pallet, kinds, index, cornerX, cornerZ, boxes);
            if (cartons == null || !same(listed.items(), cartons)) return null;
            units.add(new Unit(PACKED, listed.heightCm(), items(cartons), boxes));
        }
        return units;
    }

    /**
     * One listed carrier's omdozen packed on one deck on their own: UNIT when they all go on, else the
     * carrier without a picture.
     */
    private static Unit alone(PricedOrder.AutoPallet listed, int place, Map<Long, PalletCalculator.Load> byProduct,
                              PalletSpec spec, Map<Long, Integer> index, Cap cap) {
        LinkedHashMap<Long, Integer> wanted = new LinkedHashMap<>();
        for (PricedOrder.AutoPallet.Item item : listed.items()) wanted.merge(item.productId(), item.cartons(), Integer::sum);
        Unit bare = new Unit(null, listed.heightCm(), items(wanted), null);
        /* This carrier's products in line order, each with the omdozen it has here. */
        List<PalletCalculator.Load> own = new ArrayList<>(wanted.size());
        for (PalletCalculator.Load load : byProduct.values()) {
            Integer cartons = wanted.get(load.productId());
            if (cartons != null && cartons > 0) {
                own.add(new PalletCalculator.Load(load.productId(), cartons, load.fit(), load.cartonHeightCm(),
                        load.cartonWeightKg(), load.box()));
            }
        }
        if (own.size() != wanted.size()) return bare;
        Kinds kinds = kindsOf(own);
        if (kinds == null) return bare;
        PalletPacker.Result run = PalletPacker.pack(kinds.kinds(), PalletPacker.deck(spec), 1);
        if (!run.left().isEmpty() || run.pallets().size() != 1) return bare;
        PalletPacker.Pallet pallet = run.pallets().get(0);
        List<int[]> boxes = new ArrayList<>(pallet.boxes().size());
        LinkedHashMap<Long, Integer> cartons = handOut(pallet, kinds, index,
                PalletPacker.units(spec.lengthSpillCm()), PalletPacker.units(spec.widthSpillCm()), boxes);
        if (cartons == null || !cartons.equals(wanted)) return bare;
        BigDecimal height = spec.baseHeightCm().add(BigDecimal.valueOf(pallet.top(), 2)).setScale(1, RoundingMode.HALF_UP);
        /* The cap is asked last: only a carrier that has a picture can lose its boxes to it. */
        return new Unit(UNIT, height, items(cartons), cap.draws(place, boxes.size()) ? boxes : null);
    }

    /**
     * One line's omdozen as the stacking sees them on a floor: SalesPricingCalculator.loadOn, line for line.
     * fit comes first, always: only a load that fits ever reaches PalletPacker.units (an absurd size overflows there).
     */
    private static PalletCalculator.Load loadOn(PalletSpec spec, long productId, Carton carton, int cartons) {
        PalletCalculator.Fit fit = FITS.fit(carton, spec);
        BigDecimal layerHeight = fit.layerHeightCm() != null ? fit.layerHeightCm()
                : carton.dimensions() == null ? null : carton.dimensions().heightCm();
        return new PalletCalculator.Load(productId, cartons, fit, layerHeight, carton.weightKg(), carton.dimensions());
    }

    /**
     * The packer's kinds of these loads, as PalletCalculator.packedPallets builds them: one kind per omdoos
     * size (length|width|height in hundredths as stored, not sorted), numbered from 1 in the order the sizes
     * first appear, its weight the heaviest product's of that size, its count their sum, its products in
     * line order, every side allowed. Null when a load has no omdoos sizes (the count then kept whole layers).
     */
    private static Kinds kindsOf(Iterable<PalletCalculator.Load> loads) {
        LinkedHashMap<String, int[]> kindOf = new LinkedHashMap<>();
        Map<Integer, List<long[]>> members = new HashMap<>();
        for (PalletCalculator.Load load : loads) {
            if (!hasSize(load.box())) return null;
            int length = PalletPacker.units(load.box().lengthCm());
            int width = PalletPacker.units(load.box().widthCm());
            int height = PalletPacker.units(load.box().heightCm());
            int weight = PalletPacker.units(load.weightKg());
            String size = length + "|" + width + "|" + height;
            int[] kind = kindOf.get(size);
            if (kind == null) {
                kind = new int[] {kindOf.size() + 1, length, width, height, weight, 0};
                kindOf.put(size, kind);
                members.put(kind[0], new ArrayList<>());
            }
            kind[4] = Math.max(kind[4], weight);
            kind[5] += load.cartons();
            members.get(kind[0]).add(new long[] {load.productId(), load.cartons()});
        }
        List<PalletPacker.Kind> kinds = new ArrayList<>(kindOf.size());
        for (int[] kind : kindOf.values()) {
            kinds.add(new PalletPacker.Kind(kind[0], kind[1], kind[2], kind[3], kind[4], kind[5], PalletPacker.ALL_SIDES));
        }
        return new Kinds(kinds, members);
    }

    /**
     * One packed carrier's boxes handed to the products, as packedPallets does: each box goes to the first
     * product of its size that still has omdozen. Answers the omdozen per product in the order their first
     * one was laid, and fills {@code boxes} (when given) with every box's place on the nominal floor. Null
     * when a box finds no product.
     */
    private static LinkedHashMap<Long, Integer> handOut(PalletPacker.Pallet pallet, Kinds kinds, Map<Long, Integer> index,
                                                        int cornerX, int cornerZ, List<int[]> boxes) {
        LinkedHashMap<Long, Integer> cartons = new LinkedHashMap<>();
        for (PalletPacker.Box box : pallet.boxes()) {
            long[] member = null;
            for (long[] candidate : kinds.members().get(box.key())) {
                if (candidate[1] > 0) {
                    member = candidate;
                    break;
                }
            }
            if (member == null) return null;
            member[1] -= 1;
            cartons.merge(member[0], 1, Integer::sum);
            if (boxes == null) continue;
            Integer product = index.get(member[0]);
            if (product == null) return null;
            boxes.add(new int[] {product, box.x() - cornerX, box.y(), box.z() - cornerZ,
                    box.up().equals("w") ? 1 : box.up().equals("l") ? 2 : 0, box.turned() ? 1 : 0});
        }
        return cartons;
    }

    /** Whether a packed carrier holds exactly the products and omdozen the count lists for it, in its order. */
    private static boolean same(List<PricedOrder.AutoPallet.Item> listed, LinkedHashMap<Long, Integer> packed) {
        if (listed.size() != packed.size()) return false;
        int at = 0;
        for (Map.Entry<Long, Integer> entry : packed.entrySet()) {
            PricedOrder.AutoPallet.Item item = listed.get(at++);
            if (item.productId() != entry.getKey() || item.cartons() != entry.getValue()) return false;
        }
        return true;
    }

    private static List<Item> items(Map<Long, Integer> cartons) {
        List<Item> items = new ArrayList<>(cartons.size());
        for (Map.Entry<Long, Integer> entry : cartons.entrySet()) items.add(new Item(entry.getKey(), entry.getValue()));
        return List.copyOf(items);
    }

    /** All three omdoos sizes: the first thing PalletCalculator.fit asks for. */
    private static boolean hasSize(Carton carton) {
        return carton != null && hasSize(carton.dimensions());
    }

    private static boolean hasSize(Dimensions size) {
        return size != null && positive(size.lengthCm()) && positive(size.widthCm()) && positive(size.heightCm());
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }
}
