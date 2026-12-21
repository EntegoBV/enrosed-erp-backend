package be.enrosed.catalog.adapter.in.rest;

import be.enrosed.catalog.adapter.out.persistence.CanonicalCatalogDaos;
import be.enrosed.catalog.adapter.out.persistence.CatalogDaos;
import be.enrosed.catalog.adapter.out.persistence.ProductFamilyEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

/** Builds the complete administrator family projection for every command endpoint. */
@ApplicationScoped
public class ProductFamilyDtoFactory {
    private final CanonicalCatalogDaos.ExternalIdentifiers identifiers;
    private final CanonicalCatalogDaos.PriceObservations prices;
    private final CanonicalCatalogDaos.Provenance provenance;
    private final CanonicalCatalogDaos.ImportConflicts conflicts;
    private final CatalogDaos.Products products;
    private final ObjectMapper json;

    @Inject
    be.enrosed.catalog.application.PublicLocalizationCompletenessService localization;

    public ProductFamilyDtoFactory(
            CanonicalCatalogDaos.ExternalIdentifiers identifiers,
            CanonicalCatalogDaos.PriceObservations prices,
            CanonicalCatalogDaos.Provenance provenance,
            CanonicalCatalogDaos.ImportConflicts conflicts,
            CatalogDaos.Products products,
            ObjectMapper json) {
        this.identifiers = identifiers;
        this.prices = prices;
        this.provenance = provenance;
        this.conflicts = conflicts;
        this.products = products;
        this.json = json;
    }

    public ProductFamilyDto from(ProductFamilyEntity family) {
        var members = products.list("familyId = ?1 order by variantPosition, id", family.id);
        ProductFamilyDto result = ProductFamilyDto.from(
                family,
                identifiers.list("ownerType = ?1 and familyId = ?2", "FAMILY", family.id),
                prices.list("familyId", family.id),
                provenance.list("ownerType = ?1 and familyId = ?2", "FAMILY", family.id),
                conflicts.list("familyKey", family.familyKey),
                members,
                json);
        return localization == null ? result
                : result.withAdditionalPublicationIssues(localization.issues(family, members));
    }

    /**
     * The list (erp-traag.md C1/C2, 2026-12-15): the same projection as {@link #from} per family, from five reads for
     * all families instead of five per family, and the family-independent part of the publication check read once.
     * Identifiers, provenance and conflicts come in id order; a single family reads them in the database's own order,
     * which is the same order unless rows were rewritten.
     */
    public java.util.List<ProductFamilyDto> fromAll(java.util.List<ProductFamilyEntity> families) {
        var members = grouped(products.list("familyId is not null order by variantPosition, id"), member -> member.familyId);
        var familyIdentifiers = grouped(identifiers.list("ownerType = ?1 and familyId is not null order by id", "FAMILY"),
                row -> row.familyId);
        var familyPrices = grouped(prices.list("familyId is not null order by id"), row -> row.familyId);
        var familyProvenance = grouped(provenance.list("ownerType = ?1 and familyId is not null order by id", "FAMILY"),
                row -> row.familyId);
        var familyConflicts = grouped(conflicts.list("familyKey is not null order by id"), row -> row.familyKey);
        var lookups = localization == null ? null : localization.lookups();
        return families.stream().map(family -> {
            var own = members.getOrDefault(family.id, java.util.List.of());
            ProductFamilyDto result = ProductFamilyDto.from(family,
                    familyIdentifiers.getOrDefault(family.id, java.util.List.of()),
                    familyPrices.getOrDefault(family.id, java.util.List.of()),
                    familyProvenance.getOrDefault(family.id, java.util.List.of()),
                    family.familyKey == null ? java.util.List.of() : familyConflicts.getOrDefault(family.familyKey, java.util.List.of()),
                    own, json);
            return lookups == null ? result
                    : result.withAdditionalPublicationIssues(localization.issues(family, own, lookups));
        }).toList();
    }

    /** Same publication rules as fromAll. Stop at the first failing check for each active family. */
    long countActiveWithIssues(java.util.List<ProductFamilyEntity> active) {
        if (active.isEmpty()) return 0;
        var members = grouped(products.list("familyId is not null order by variantPosition, id"), member -> member.familyId);
        var lookups = localization == null ? null : localization.lookups();
        return active.stream().filter(family -> {
            var own = members.getOrDefault(family.id, java.util.List.of());
            return !ProductFamilyDto.publicationIssues(family, own, json).isEmpty()
                    || (lookups != null && !localization.issues(family, own, lookups).isEmpty());
        }).count();
    }

    private static <K, T> java.util.Map<K, java.util.List<T>> grouped(java.util.List<T> rows, java.util.function.Function<T, K> key) {
        java.util.Map<K, java.util.List<T>> map = new java.util.HashMap<>();
        for (T row : rows) map.computeIfAbsent(key.apply(row), k -> new java.util.ArrayList<>()).add(row);
        return map;
    }
}
