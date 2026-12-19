package be.enrosed.sales.application;

import be.enrosed.sales.application.port.out.PalletScanStore.Count;
import be.enrosed.sales.application.port.out.PalletScanStore.Event;
import be.enrosed.shared.BusinessRuleException;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Pure warehouse checks, no real mail, catalogue, order or stock required. */
public final class PalletScanCheck {
    private static final String EAN = "2000000000015";
    private static final String INNER = "2000000000053";
    private static final String ITF = "10012345678902";

    public static void main(String[] args) {
        require(EAN.equals(PalletScanPlan.gtin("0" + EAN)));
        require(ITF.equals(PalletScanPlan.gtin(ITF)));
        for (String invalid : List.of("2000000000016", "", "2000000", "box", "10012345678903")) {
            require(PalletScanPlan.gtin(invalid) == null);
        }
        var a = new PalletScans.Line(1, "DOM", "Stolp", null, EAN, INNER, null, 12, 2, List.of(3), 0, 0);
        var b = new PalletScans.Line(2, "BOX", "Rozenbox", null, ITF, null, null, 4, 1, List.of(), 0, 0);
        var first = new PalletScans.Unit(1, "Pallet 1", "Europallet", List.of(a));
        var other = new PalletScans.Unit(2, "Laaddeur", "Europallet", List.of(b));
        var plan = new PalletScanPlan(10, "DEMO", false, "plan", null, List.of(first, other), 3);
        var clear = plan.view(null, List.of());
        require(clear.scanned() == 0 && clear.total() == 3 && !clear.changed());
        require(plan.resolve(clear, input(1, 1, EAN)).piecesAt(0) == 12);
        require(plan.resolve(clear, input(2, 2, ITF)).productId() == 2);
        reject(plan, clear, input(1, 2, ITF), "Laaddeur");
        reject(plan, clear, input(1, 1, INNER), "artikelcode");
        reject(plan, clear, input(1, 1, "2000000000039"), "niet bij");
        reject(plan, clear, input(1, 1, ITF), "code");
        reject(plan, clear, input(9, 1, EAN), "Kies");
        var event = new Event(18, 10, UUID.randomUUID().toString(), "plan", 2, "SCAN", 1, 1, 12, 1, "alex", "Alex", Instant.EPOCH);
        var counts = List.of(new Count(1, 1, 1, 18));
        var inProgress = plan.view(event, counts);
        require(inProgress.revision() == 18 && inProgress.round() == 2 && inProgress.scanned() == 1);
        require(plan.resolve(inProgress, input(1, 1, EAN)).piecesAt(1) == 3);
        require(inProgress.last().by().equals("Alex") && inProgress.units().getFirst().lines().getFirst().lastId() == 18);
        var full = plan.view(event, List.of(new Count(1, 1, 2, 20)));
        reject(plan, full, input(1, 1, EAN), "geteld");
        var revised = new PalletScanPlan(10, "DEMO", false, "new", null, List.of(other, first), 3).view(event, counts);
        require(revised.changed() && revised.previousScanned() == 1 && revised.scanned() == 0 && revised.last() == null);
        System.out.println("Pallet scan checks passed");
    }

    private static PalletScans.Input input(int position, long id, String code) {
        return new PalletScans.Input(UUID.randomUUID().toString(), "plan", 1, "SCAN", position, id, code, 0, null);
    }

    private static void reject(PalletScanPlan plan, PalletScans.View view, PalletScans.Input input, String expected) {
        try {
            plan.resolve(view, input);
            throw new AssertionError("Unexpectedly accepted");
        } catch (BusinessRuleException expectedFailure) {
            require(expectedFailure.getMessage().contains(expected));
        }
    }

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError();
    }
}
