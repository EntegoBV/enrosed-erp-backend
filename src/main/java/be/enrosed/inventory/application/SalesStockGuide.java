package be.enrosed.inventory.application;

import be.enrosed.catalog.application.CatalogMutationLock;
import be.enrosed.inventory.adapter.out.persistence.SalesStockGuideEntity;
import be.enrosed.shared.BusinessRuleException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

@ApplicationScoped
public class SalesStockGuide {
    public record Snapshot(long revision, boolean enabled, Map<Long, Integer> quantities) {}

    private final EntityManager entities;
    private final CatalogMutationLock lock;
    private final ObjectMapper json;

    public SalesStockGuide(EntityManager entities, CatalogMutationLock lock, ObjectMapper json) {
        this.entities = entities;
        this.lock = lock;
        this.json = json;
    }

    public Snapshot read() {
        var row = entities.find(SalesStockGuideEntity.class, 1L);
        if (row == null) return new Snapshot(0, false, Map.of());
        try {
            return new Snapshot(row.revision, row.enabled,
                    json.readValue(row.quantities, new TypeReference<Map<Long, Integer>>() {}));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    public Snapshot replace(Snapshot next) {
        // Serialize the initial insert as well as later saves from competing devices.
        lock.acquire();
        var row = entities.find(SalesStockGuideEntity.class, 1L);
        if (next.revision() != (row == null ? 0 : row.revision)) {
            throw new BusinessRuleException("De tijdelijke verkoopvoorraad is intussen gewijzigd. Open de lijst opnieuw.");
        }
        var values = new HashMap<>(next.quantities());
        if (!values.isEmpty()) {
            var ids = new HashSet<>(entities.createQuery("select p.id from ProductEntity p", Long.class).getResultList());
            if (!ids.containsAll(values.keySet())) {
                // A deleted article must never prevent switching off a previously saved list.
                var previous = read().quantities();
                values.entrySet().removeIf(entry -> !ids.contains(entry.getKey())
                        && entry.getValue().equals(previous.get(entry.getKey())));
                if (!ids.containsAll(values.keySet())) {
                    throw new BusinessRuleException("Een artikel bestaat niet meer. Vernieuw de productlijst.");
                }
            }
        }
        boolean create = row == null;
        if (create) row = new SalesStockGuideEntity();
        row.revision++;
        row.enabled = next.enabled();
        try {
            row.quantities = json.writeValueAsString(values);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        if (create) entities.persist(row);
        return new Snapshot(row.revision, row.enabled, values);
    }
}
