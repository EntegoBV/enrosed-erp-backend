package be.enrosed.shipping.domain;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Money;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * ENROSED's own progressive markup on one complete shipment. Each rate applies only
 * to the slice above the previous limit. An empty schedule means no markup.
 */
public record CarrierMarkup(boolean enabled, List<Band> bands) {
    public record Band(BigDecimal upToEur, BigDecimal percent) {}
    public static final CarrierMarkup NONE = new CarrierMarkup(false, List.of());

    /** Check and normalise the entire schedule before saving, including any tiers kept while paused. */
    public static CarrierMarkup checked(Boolean enabled, List<Band> bands) {
        if (enabled == null || bands == null || enabled && bands.isEmpty() || bands.size() > 50)
            throw new BusinessRuleException("Vul 1 tot 50 margeschijven in of zet de ENROSED-marge uit.");
        if (bands.isEmpty()) return NONE;
        List<Band> valid = new ArrayList<>();
        BigDecimal from = BigDecimal.ZERO;
        for (int i = 0; i < bands.size(); i++) {
            Band band = bands.get(i);
            if (band == null || band.percent() == null || band.percent().signum() < 0
                    || band.percent().compareTo(Money.HUNDRED) > 0 || !twoDecimals(band.percent()))
                throw new BusinessRuleException("Vul per schijf een percentage van 0 tot 100 in met maximaal twee decimalen.");
            BigDecimal to = band.upToEur();
            if (i == bands.size() - 1) {
                if (to != null) throw new BusinessRuleException("Laat de laatste margeschijf doorlopen zonder bovengrens.");
            } else {
                if (to == null || to.compareTo(from) <= 0 || to.compareTo(BigDecimal.valueOf(10_000_000)) > 0
                        || !twoDecimals(to))
                    throw new BusinessRuleException("Gebruik oplopende grenzen boven € 0 tot € 10.000.000 met maximaal twee decimalen.");
                from = to;
            }
            valid.add(new Band(to == null ? null : to.setScale(2), band.percent().setScale(2)));
        }
        return new CarrierMarkup(enabled, List.copyOf(valid));
    }

    private static boolean twoDecimals(BigDecimal value) {
        return value.signum() == 0 || value.stripTrailingZeros().scale() <= 2;
    }

    /** Round just once. The manual extra, handling and VAT are added later and never earn markup. */
    public BigDecimal amount(BigDecimal carrierCostEur) {
        if (!enabled || carrierCostEur.signum() <= 0) return Money.money(BigDecimal.ZERO);
        BigDecimal from = BigDecimal.ZERO;
        BigDecimal sum = BigDecimal.ZERO;
        for (Band band : bands) {
            BigDecimal to = band.upToEur() == null ? carrierCostEur : carrierCostEur.min(band.upToEur());
            sum = sum.add(to.subtract(from).multiply(band.percent()));
            if (to.compareTo(carrierCostEur) >= 0) break;
            from = to;
        }
        return Money.money(sum.movePointLeft(2));
    }
}
