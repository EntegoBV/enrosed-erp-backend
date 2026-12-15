package be.enrosed.catalog.adapter.out.persistence;

import be.enrosed.catalog.application.port.out.StockLedger;
import be.enrosed.catalog.domain.StockMovement;
import io.quarkus.hibernate.orm.panache.PanacheRepository;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class PanacheStockLedger implements StockLedger, PanacheRepository<StockMovementEntity> {

    @Override
    public Long record(StockMovement movement) {
        StockMovementEntity entity = new StockMovementEntity();
        entity.productId = movement.productId();
        entity.locationId = movement.locationId();
        entity.at = movement.at();
        entity.delta = movement.delta();
        entity.quantityAfter = movement.quantityAfter();
        entity.kind = movement.kind().name();
        entity.reference = movement.reference();
        entity.actor = movement.actor();
        entity.purchaseOrderId = movement.purchaseOrderId();
        entity.ticaSaleId = movement.ticaSaleId();
        entity.ticaRevisionId = movement.ticaRevisionId();
        entity.sourceSoldAt = movement.sourceSoldAt();
        entity.looseDelta = movement.looseDelta();
        entity.loosePiecesAfter = movement.loosePiecesAfter();
        entity.unitPieces = movement.unitPieces();
        entity.sourceQuantity = movement.sourceQuantity();
        entity.sourceUnit = movement.sourceUnit();
        persist(entity);
        return entity.id;
    }

    @Override
    public boolean delete(long productId, long movementId) {
        StockMovementEntity row = find("id = ?1 and productId = ?2", movementId, productId).firstResult();
        if (row != null && row.ticaSaleId != null) {
            throw new be.enrosed.shared.BusinessRuleException(
                    "Een TICA-voorraadboeking hoort bij de verkoopbron en kan niet worden verwijderd.");
        }
        if (row != null && isPartnerReport(row.kind)) {
            throw new be.enrosed.shared.BusinessRuleException(
                    "Deze boeking hoort bij een veilingverkoop; trek de melding in via Veilingverkopen.");
        }
        return delete("id = ?1 and productId = ?2", movementId, productId) == 1;
    }

    @Override
    public List<StockMovement> forProduct(long productId) {
        return list("productId = ?1 order by at desc, id desc", productId).stream()
                .map(PanacheStockLedger::toDomain)
                .toList();
    }

    @Override
    public java.util.Map<Long, List<StockMovement>> byPurchaseOrder() {
        java.util.Map<Long, List<StockMovement>> grouped = new java.util.HashMap<>();
        for (StockMovementEntity row : list("purchaseOrderId is not null order by at desc, id desc"))
            grouped.computeIfAbsent(row.purchaseOrderId, id -> new java.util.ArrayList<>()).add(toDomain(row));
        return grouped;
    }

    @Override
    public List<StockMovement> forPurchaseOrder(long purchaseOrderId) {
        return list("purchaseOrderId = ?1 order by at desc, id desc", purchaseOrderId).stream()
                .map(PanacheStockLedger::toDomain)
                .toList();
    }

    @Override
    public List<StockMovement> between(Instant fromInclusive, Instant toExclusive) {
        return list("at >= ?1 and at < ?2 order by at, id", fromInclusive, toExclusive).stream()
                .map(PanacheStockLedger::toDomain)
                .toList();
    }

    @Override
    public Optional<StockMovement> lastBefore(long productId, long locationId, Instant before) {
        return find("productId = ?1 and locationId = ?2 and at < ?3 order by at desc, id desc",
                productId, locationId, before).firstResultOptional().map(PanacheStockLedger::toDomain);
    }

    private static boolean isPartnerReport(String kind) {
        return StockMovement.Kind.PARTNER_SALE.name().equals(kind) || StockMovement.Kind.PARTNER_BUYBACK.name().equals(kind);
    }

    private static StockMovement toDomain(StockMovementEntity entity) {
        return new StockMovement(entity.id, entity.productId, entity.locationId, entity.at,
                entity.delta, entity.quantityAfter, entity.kind(), entity.reference, entity.actor,
                entity.purchaseOrderId, entity.ticaSaleId, entity.ticaRevisionId, entity.sourceSoldAt,
                entity.looseDelta == null ? 0 : entity.looseDelta,
                entity.loosePiecesAfter == null ? 0 : entity.loosePiecesAfter, entity.unitPieces,
                entity.sourceQuantity, entity.sourceUnit);
    }
}
