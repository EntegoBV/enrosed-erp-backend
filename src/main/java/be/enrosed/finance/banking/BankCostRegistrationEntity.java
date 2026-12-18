package be.enrosed.finance.banking;

import jakarta.persistence.*;
import java.time.Instant;

/**
 * A durable receipt for one bank-led cost creation, one per request: a line may carry several (one transaction over
 * several costs). Retained when the line is unlinked; removed once its cost is gone, so only then may the line be
 * registered again.
 */
@Entity @Table(name="bank_cost_registration",uniqueConstraints=@UniqueConstraint(name="uq_bank_created_cost",columnNames="company_cost_id"),
        indexes=@Index(name="ix_bank_cost_registration_line",columnList="bank_statement_line_id"))
public class BankCostRegistrationEntity {
    @Id @Column(name="request_id",length=36) public String requestId;
    @Column(name="bank_statement_line_id",nullable=false) public long bankStatementLineId;
    @Column(name="request_hash",nullable=false,length=64) public String requestHash;
    @Column(name="company_cost_id",nullable=false) public long companyCostId;
    @Column(name="created_at",nullable=false) public Instant createdAt;
}
