package be.enrosed.finance.application;

import be.enrosed.finance.domain.CompanyCost;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/** Where the company costs are kept. */
public interface CompanyCosts {
    /** Newest date first; both bounds optional and inclusive. */
    List<CompanyCost> findBetween(LocalDate from, LocalDate to);
    Optional<CompanyCost> findById(long id);
    default Optional<CompanyCost> findByIdForUpdate(long id) { return findById(id); }
    /** Every cost a recurring definition booked, any date. */
    List<CompanyCost> findByRecurringCost(long recurringCostId);
    CompanyCost save(CompanyCost cost);
    void deleteById(long id);
    /** How many costs carry the channel or fair code, regardless of case. */
    long countBySalesChannel(String code);
    /** Every cost linked to the supplier of Leveranciers, newest date first. */
    List<CompanyCost> findBySupplier(long supplierId);
    long countBySupplier(long supplierId);
    /** Takes the supplier link off its costs; the number of costs changed. */
    int unlinkSupplier(long supplierId);
}
