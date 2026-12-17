package be.enrosed.sales.application;

import be.enrosed.shared.BusinessRuleException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** A refused save. Only the exact stock changes displayed to staff may be retried. */
public final class ShipmentCorrectionRequired extends BusinessRuleException {
    public record Change(long productId, String sku, String name, int before, int after, int unitPieces) {
        public int stockDelta() { return before - after; }
    }

    private final String confirmation;
    private final List<Change> changes;

    private ShipmentCorrectionRequired(String confirmation, List<Change> changes) {
        super("Bevestig eerst het voorraadverschil voor deze al verzonden bestelling.");
        this.confirmation = confirmation;
        this.changes = List.copyOf(changes);
    }

    public String confirmation() { return confirmation; }
    public List<Change> changes() { return changes; }

    /** Recomputed under the invoice lock on both requests, after order-step rounding. */
    static void requireConfirmed(String basis, List<Change> changes, String answer) {
        String expected;
        try {
            expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((basis + "|" + changes).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        if (answer == null) throw new ShipmentCorrectionRequired(expected, changes);
        if (changes.isEmpty() || !expected.equals(answer))
            throw new BusinessRuleException("De levering is intussen gewijzigd. Laad de factuur opnieuw en controleer de aantallen.");
    }
}
