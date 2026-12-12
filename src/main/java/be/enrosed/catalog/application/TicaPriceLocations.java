package be.enrosed.catalog.application;

import be.enrosed.catalog.adapter.out.persistence.ProductEntity;
import be.enrosed.catalog.adapter.out.persistence.ProductTicaLocationPriceEntity;
import be.enrosed.catalog.adapter.out.persistence.StockLocationEntity;
import be.enrosed.catalog.domain.StockLocation;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.tica.TicaStockEntities.Location;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import java.util.*;

@ApplicationScoped
public class TicaPriceLocations {
    @Inject EntityManager entities;

    List<StockLocationEntity> locations() {
        return entities.createQuery("from StockLocationEntity l order by l.position, l.name, l.id",
                StockLocationEntity.class).getResultList();
    }

    static boolean activePoint(StockLocationEntity location) {
        return location != null && location.active && location.kind == StockLocation.Kind.SALES_POINT;
    }

    static String key(String name) {
        String key = name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
        return key.startsWith("tica ") ? key.substring(5) : key;
    }

    record Aliases(Map<String, Set<Long>> mapped, Map<String, Set<Long>> named) {
        Long resolve(String key) {
            Set<Long> matches = mapped.getOrDefault(key, named.getOrDefault(key, Set.of()));
            return matches.size() == 1 ? matches.iterator().next() : null;
        }
    }

    Aliases aliases() {
        Map<String, Set<Long>> mapped = new HashMap<>();
        Map<String, Set<Long>> named = new HashMap<>();
        Set<Long> points = new HashSet<>();
        for (var point : locations()) {
            if (point.kind != StockLocation.Kind.SALES_POINT) continue;
            points.add(point.id);
            named.computeIfAbsent(key(point.name), unused -> new HashSet<>()).add(point.id);
            named.computeIfAbsent(key(point.code), unused -> new HashSet<>()).add(point.id);
        }
        for (var mapping : entities.createQuery("from TicaStockLocation where stockLocationId is not null",
                Location.class).getResultList()) {
            // An explicit stock mapping takes precedence, including one whose target is no longer a sales point.
            mapped.computeIfAbsent(key(mapping.sourceLocation), unused -> new HashSet<>())
                    .add(points.contains(mapping.stockLocationId) ? mapping.stockLocationId : null);
        }
        return new Aliases(mapped, named);
    }

    StockLocationEntity requireActive(long id) {
        // Serialize a price save with a location rename, deletion, deactivation or change of kind.
        var location = entities.find(StockLocationEntity.class, id, LockModeType.PESSIMISTIC_READ);
        if (!activePoint(location)) throw new BusinessRuleException("Kies een actief ERP-verkooppunt.");
        return location;
    }

    @Transactional
    void onStart(@Observes StartupEvent ignored) {
        bindLegacyPrices();
    }

    /** Preserve each historical price and bind only identities and current prices that agree. */
    @Transactional
    public void bindLegacyPrices() {
        List<Long> products = entities.createQuery("""
                select distinct p.productId from ProductTicaLocationPriceEntity p
                where p.stockLocationId is null order by p.productId
                """, Long.class).getResultList();
        if (products.isEmpty()) return;
        Aliases aliases = aliases();
        for (long productId : products) {
            if (entities.find(ProductEntity.class, productId, LockModeType.PESSIMISTIC_WRITE) == null) continue;
            List<ProductTicaLocationPriceEntity> rows = entities.createQuery("""
                    from ProductTicaLocationPriceEntity p where p.productId = :product order by p.id desc
                    """, ProductTicaLocationPriceEntity.class).setParameter("product", productId).getResultList();
            Map<Long, ProductTicaLocationPriceEntity> bound = new HashMap<>();
            Map<Long, Map<String, ProductTicaLocationPriceEntity>> candidates = new HashMap<>();
            for (var row : rows) {
                if (row.stockLocationId != null) {
                    bound.putIfAbsent(row.stockLocationId, row);
                } else {
                    Long match = aliases.resolve(row.locationKey);
                    if (match != null) candidates.computeIfAbsent(match, unused -> new HashMap<>())
                            .putIfAbsent(row.locationKey, row);
                }
            }
            candidates.forEach((pointId, byKey) -> {
                var current = bound.getOrDefault(pointId, byKey.values().iterator().next());
                if (byKey.values().stream().allMatch(row -> sameOverride(current, row))) {
                    for (var row : rows) {
                        if (row.stockLocationId == null && byKey.containsKey(row.locationKey))
                            row.stockLocationId = pointId;
                    }
                }
            });
        }
    }

    private static boolean sameOverride(ProductTicaLocationPriceEntity a, ProductTicaLocationPriceEntity b) {
        return a.inherited == b.inherited && (a.inherited || (Objects.equals(a.unit, b.unit)
                && a.priceExclVat.compareTo(b.priceExclVat) == 0));
    }
}
