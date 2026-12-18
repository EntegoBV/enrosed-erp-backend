package be.enrosed.finance.banking;

import be.enrosed.finance.adapter.out.persistence.CompanyCostEntity;
import be.enrosed.finance.application.CompanyCostService;
import be.enrosed.finance.domain.CompanyCost;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.*;
import jakarta.transaction.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

/** Create an ordinary local cost and its payment from one existing bank line (or part of it), without an orphan-cost retry window. */
@ApplicationScoped
public class BankCostRegistrationService {
    @Inject EntityManager em;
    @Inject CompanyCostService costs;
    @Inject BankStatementService bank;
    @Inject ObjectMapper json;

    /** {@code part}: the invoice may be less than what is open on the line (a free or a partly linked one); the rest stays open. */
    public record Request(String requestId,CompanyCost cost,Boolean part) {
        public Request(String requestId,CompanyCost cost) {this(requestId,cost,null);}
    }
    public record Result(BankStatementLineEntity line,CompanyCostService.CostView cost) {}
    public static class Conflict extends BusinessRuleException {
        public final String code;
        Conflict(String code,String message) {super(message);this.code=code;}
    }

    /**
     * One receipt per request, so a line may carry several costs made from it. The same request answers the same,
     * also after other parts were added. A receipt of another request whose cost exists but hangs on no transaction any
     * more refuses a new registration (the expense would count twice); one whose cost moved to another transaction is
     * settled there, and one whose cost was deleted goes and counts no more.
     */
    @Transactional
    public Result register(long id,Request request) {
        if(request==null||request.cost()==null)throw new BusinessRuleException("Vul de gegevens van de nieuwe kost in");
        String requestId=checkedId(request.requestId());
        if(request.cost().id()!=null)throw new BusinessRuleException("Kies een bestaande kost via de factuurlijst");
        boolean part=Boolean.TRUE.equals(request.part());
        var line=em.find(BankStatementLineEntity.class,id,LockModeType.PESSIMISTIC_WRITE);
        if(line==null)throw new NotFoundException("Banktransactie",id);
        bank.requireUnclassified(line);
        if(line.amountEur.signum()>=0)throw new BusinessRuleException("Een nieuwe uitgave hoort bij een uitgaande banktransactie");
        var clean=unpaid(request.cost());
        String hash=hash(line,clean,part);
        var receipt=em.find(BankCostRegistrationEntity.class,requestId);
        if(receipt!=null) {
            if(receipt.bankStatementLineId!=id)throw new Conflict("BANK_COST_REGISTRATION_CHANGED","Deze registratiecode hoort bij een andere banktransactie; open het formulier opnieuw");
            if(!receipt.requestHash.equals(hash))throw new Conflict("BANK_COST_REGISTRATION_CHANGED","De kost is al geregistreerd met andere gegevens. Herhaal het oorspronkelijke verzoek of open de bestaande kost");
            var cost=em.find(CompanyCostEntity.class,receipt.companyCostId,LockModeType.PESSIMISTIC_WRITE);
            if(cost==null)throw changedAfterRegistration();
            var view=costs.view(cost.toDomain());
            var linked=view.payments().stream().filter(payment->Objects.equals(payment.bankStatementLineId(),id)).toList();
            var described=bank.describe(line);
            if(linked.size()!=1)throw changedAfterRegistration();
            // With part the line may carry other parts by now: the cost's own payment is the check, not the line.
            if(part?linked.getFirst().amountEur().compareTo(view.cashTotalEur())!=0
                    :!BankAmountMatch.matches(line.amountEur,linked.getFirst().amountEur().negate())
                    ||!BankAmountMatch.matches(line.amountEur,described.allocatedAmountEur))throw changedAfterRegistration();
            return new Result(described,view);
        }
        CompanyCostEntity unlinked=null;
        boolean registered=false;
        for(var other:em.createQuery("from BankCostRegistrationEntity r where r.bankStatementLineId=:id order by r.createdAt,r.requestId",BankCostRegistrationEntity.class)
                .setParameter("id",id).getResultList()) {
            var cost=em.find(CompanyCostEntity.class,other.companyCostId);
            // That cost was deleted: nothing counts twice, so its receipt goes.
            if(cost==null) {em.remove(other);continue;}
            registered=true;
            if(unlinked==null&&!bank.costOnLine(cost.id,id)&&!settledElsewhere(cost))unlinked=cost;
        }
        if(!part&&registered&&bank.describe(line).allocated)throw new Conflict("BANK_COST_REGISTRATION_EXISTS","Voor deze banktransactie werd al een kost aangemaakt. Vernieuw het overzicht en hergebruik die kost");
        // After "Koppeling losmaken" the cost stays paid: a second one would count the expense and its VAT twice.
        if(unlinked!=null)throw new Conflict("BANK_COST_REGISTRATION_EXISTS","Voor deze banktransactie bestaat al kost '"+unlinked.description+"': koppel die opnieuw of verwijder die eerst");
        var described=bank.describe(line);
        if(!part&&described.allocated)throw new Conflict("BANK_ALREADY_ALLOCATED","Deze banktransactie is intussen gekoppeld. Vernieuw het overzicht; er werd geen nieuwe kost aangemaakt");
        if(part&&described.openEur.signum()==0)throw new Conflict("BANK_ALREADY_ALLOCATED","Deze banktransactie is intussen volledig gekoppeld. Vernieuw het overzicht; er werd geen nieuwe kost aangemaakt");
        // Normal local validation owns VAT, classification and entered invoice amounts. Never infer those from bank text.
        var cost=costs.create(clean);
        if(!part&&!bank.fits(line,cost.totalInclEur().negate(),false))
            throw new BusinessRuleException("Het factuurtotaal mag maximaal € 0,02 afwijken van de banktransactie. Gebruik een bestaande kost voor een deelbetaling");
        if(part&&cost.totalInclEur().signum()<=0)throw new BusinessRuleException("De richting van de betaling komt niet overeen met de kost of creditnota");
        if(part&&!bank.fits(line,cost.totalInclEur().negate(),true))throw bank.tooHigh("De factuur",cost.totalInclEur(),line);
        var saved=bank.recordCostPayment(id,new BankStatementService.CostAllocation(cost.id(),false,part));
        receipt=new BankCostRegistrationEntity();
        receipt.requestId=requestId;receipt.bankStatementLineId=id;receipt.requestHash=hash;receipt.companyCostId=cost.id();receipt.createdAt=Instant.now();
        em.persist(receipt);
        em.flush();
        return new Result(saved,costs.view(costs.get(cost.id())));
    }
    /** Every payment of the cost is on the bank: it was moved to the transaction it belongs to, and nothing of it is loose. */
    private boolean settledElsewhere(CompanyCostEntity cost) {
        Object[] rows=em.createQuery("select count(p),count(p.bankStatementLineId) from CostPaymentEntity p where p.companyCostId=:cost",Object[].class)
                .setParameter("cost",cost.id).getSingleResult();
        long all=(Long)rows[0],onBank=(Long)rows[1];
        return all==0?cost.bankStatementLineId!=null:all==onBank;
    }
    private static Conflict changedAfterRegistration() {
        return new Conflict("BANK_COST_REGISTRATION_CHANGED","De eerder geregistreerde kost of bankkoppeling is gewijzigd. Controleer de bestaande registratie; er wordt geen nieuwe kost aangemaakt");
    }
    private static String checkedId(String value) {
        try {if(value==null||!UUID.fromString(value).toString().equals(value))throw new IllegalArgumentException();return value;}
        catch(IllegalArgumentException invalid) {throw new BusinessRuleException("De registratiecode ontbreekt of is ongeldig; open het formulier opnieuw");}
    }
    private static CompanyCost unpaid(CompanyCost value) {
        return new CompanyCost(null,value.date(),value.category(),value.description(),value.party(),value.amountExclEur(),value.amountInclEur(),value.vatPct(),
                value.reference(),null,value.salesChannel(),value.notes(),null,null,null,value.vatRegime(),value.vatRegimeConfirmed(),value.supplierCountry(),
                value.costKind(),value.expenseType(),value.vatDeductiblePct(),value.taxDeductiblePct(),value.depreciationYears(),value.depreciationStart(),null,
                // As sent: absent stays absent in the hash (NON_NULL), so a retry of an older request still answers the same.
                value.supplierId(),value.paymentReference());
    }
    /** {@code part} joins the content only when sent, so a retry of an older request still answers the same. */
    private String hash(BankStatementLineEntity line,CompanyCost cost,boolean part) {
        try {
            String content=line.id+"\n"+line.account+"\n"+line.amountEur.toPlainString()+"\n"+line.bookedAt+"\n"+line.timeZone+"\n"+json.writeValueAsString(cost)
                    +(part?"\npart":"");
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch(Exception impossible) {throw new IllegalStateException(impossible);}
    }
}
