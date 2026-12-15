package be.enrosed.catalog.application;

import be.enrosed.catalog.adapter.in.rest.ProductFamilyDto;
import be.enrosed.catalog.adapter.out.persistence.CanonicalCatalogDaos;
import be.enrosed.catalog.adapter.out.persistence.CatalogDaos;
import be.enrosed.catalog.adapter.out.persistence.CategoryEntity;
import be.enrosed.catalog.adapter.out.persistence.CategoryTextEntity;
import be.enrosed.catalog.adapter.out.persistence.ContentTranslationEntity;
import be.enrosed.catalog.adapter.out.persistence.ProductEntity;
import be.enrosed.catalog.adapter.out.persistence.ProductFamilyEntity;
import be.enrosed.catalog.adapter.out.persistence.ProductFamilyTextEntity;
import be.enrosed.catalog.adapter.out.persistence.ProductTextEntity;
import be.enrosed.catalog.domain.CatalogChannel;
import be.enrosed.catalog.domain.ContentScope;
import be.enrosed.catalog.domain.PublicationState;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.Language;
import be.enrosed.shared.LanguageFallback;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/** One lifecycle/preflight rule set for public families and strict catalogue exports. */
@ApplicationScoped
public class PublicLocalizationCompletenessService {
    private final CatalogDaos.Categories categories;
    private final ContentTranslationService content;
    private final PublicProductNameResolver publicProductNames;
    private final PublicFamilyPhotoProjection publicPhotos;
    private final ObjectMapper json;

    public PublicLocalizationCompletenessService(
            CatalogDaos.Categories categories,
            ContentTranslationService content,
            PublicProductNameResolver publicProductNames,
            PublicFamilyPhotoProjection publicPhotos,
            ObjectMapper json) {
        this.categories = categories;
        this.content = content;
        this.publicProductNames = publicProductNames;
        this.publicPhotos = publicPhotos;
        this.json = json;
    }

    /**
     * What the check reads that does not depend on the family: the categories and the required copy per scope and
     * language. {@link #lookups()} reads it lazily, each part once (the family list, erp-traag.md C2); a lone check
     * makes its own.
     */
    public final class Lookups {
        private List<CategoryEntity> categories;
        private final java.util.Map<ContentScope, List<ContentTranslationEntity>> copy = new java.util.EnumMap<>(ContentScope.class);
        private final java.util.Map<String, List<String>> missingCopy = new java.util.HashMap<>();

        List<CategoryEntity> categories() {
            if (categories == null) categories = PublicLocalizationCompletenessService.this.categories.listAll();
            return categories;
        }

        /** content.missingRequired(scope, language), from one read of the scope. */
        List<String> missingCopy(ContentScope scope, Language language) {
            return missingCopy.computeIfAbsent(scope.name() + ':' + language.name(), key ->
                    copy.computeIfAbsent(scope, content::list).stream()
                            .filter(entity -> entity.required)
                            .filter(entity -> entity.texts.stream().noneMatch(text ->
                                    text.language == language && text.value != null && !text.value.isBlank()))
                            .map(entity -> entity.key)
                            .toList());
        }
    }

    public Lookups lookups() { return new Lookups(); }

    public List<String> issues(ProductFamilyEntity family, List<ProductEntity> members) {
        return issues(family, members, null);
    }

    public List<String> issues(ProductFamilyEntity family, List<ProductEntity> members, Lookups lookups) {
        List<String> issues = new ArrayList<>();
        if (ready(family.websiteStatus)) {
            issues.addAll(missing(family, members, CatalogChannel.WEBSITE, lookups));
        }
        if (ready(family.catalogueStatus)) {
            issues.addAll(missing(family, members, CatalogChannel.CATALOGUE, lookups));
        }
        return List.copyOf(issues);
    }

    public List<String> missing(
            ProductFamilyEntity family, List<ProductEntity> members, CatalogChannel channel) {
        return missing(family, members, channel, null);
    }

    private List<String> missing(
            ProductFamilyEntity family, List<ProductEntity> members, CatalogChannel channel, Lookups lookups) {
        ContentScope scope = channel == CatalogChannel.WEBSITE
                ? ContentScope.WEBSITE : ContentScope.CATALOG;
        String channelKey = channel == CatalogChannel.WEBSITE ? "website" : "catalog";
        String familyKey = blank(family.publicHandle) ? family.familyKey : family.publicHandle;
        String prefix = channelKey + ".families." + familyKey;
        List<String> missing = new ArrayList<>();
        CategoryEntity category = (lookups == null ? categories.listAll() : lookups.categories()).stream()
                .filter(item -> Objects.equals(item.id, family.categoryId)
                        || Objects.equals(CategoryPublicKey.from(item.code),
                                CategoryPublicKey.from(family.categoryKey)))
                .findFirst().orElse(null);

        for (Language language : Language.values()) {
            String locale = language.code();
            ProductFamilyTextEntity familyText = family.texts.stream()
                    .filter(text -> text.language == language).findFirst().orElse(null);
            required(missing, prefix + "." + locale + ".name", value(familyText, text -> text.name));
            required(missing, prefix + "." + locale + ".summary", value(familyText, text -> text.summary));
            required(missing, prefix + "." + locale + ".description",
                    value(familyText, text -> text.description));
            if (familyUses(family, text -> text.format)) {
                required(missing, prefix + "." + locale + ".format",
                        value(familyText, text -> text.format));
            }
            if (familyUsesHighlights(family)) {
                if (familyText == null || readStrings(familyText.highlightsJson).isEmpty()) {
                    missing.add(prefix + "." + locale + ".highlights");
                }
            }
            /* SEO may be safely derived from exact name + summary/description. */
            if (blank(value(familyText, text -> text.seoTitle))
                    && blank(value(familyText, text -> text.name))) {
                missing.add(prefix + "." + locale + ".seoTitle");
            }
            if (blank(value(familyText, text -> text.seoDescription))
                    && blank(value(familyText, text -> text.summary))
                    && blank(value(familyText, text -> text.description))) {
                missing.add(prefix + "." + locale + ".seoDescription");
            }

            CategoryTextEntity categoryText = category == null ? null : category.texts.stream()
                    .filter(text -> text.language == language).findFirst().orElse(null);
            required(missing, prefix + ".category." + locale + ".name",
                    value(categoryText, text -> text.name));
            required(missing, prefix + ".category." + locale + ".description",
                    value(categoryText, text -> text.description));
            required(missing, prefix + ".category." + locale + ".eyebrow",
                    value(categoryText, text -> text.eyebrow));
            if (categoryUsesMobileName(category)) {
                required(missing, prefix + ".category." + locale + ".mobileName",
                        value(categoryText, text -> text.mobileName));
            }
            if (categoryUsesNavigationName(category)) {
                required(missing, prefix + ".category." + locale + ".navigationName",
                        value(categoryText, text -> text.navigationName));
            }
            if (categoryUsesFooterName(category)) {
                required(missing, prefix + ".category." + locale + ".footerName",
                        value(categoryText, text -> text.footerName));
            }

            for (ProductEntity product : members.stream().filter(item -> item.active)
                    .sorted(Comparator.comparingInt(item -> item.variantPosition)).toList()) {
                String variantKey = blank(product.canonicalVariantKey)
                        ? String.valueOf(product.id) : product.canonicalVariantKey;
                if (productUsesPublicName(product)) {
                    LanguageFallback.Resolved<String> publicName =
                            publicProductNames.resolve(product, language);
                    if (blank(publicName.value()) || publicName.sourceLanguage() != language) {
                        missing.add(prefix + ".variants." + variantKey + "."
                                + locale + ".name");
                    }
                }
                /* Same rule as the public DTO: the variant's own colour text or, for a
                   standard colour, the colour dictionary. Staff translate the rest by hand. */
                if (productUses(product, product.colour, item -> item.colour)) {
                    required(missing, prefix + ".variants." + variantKey + "." + locale + ".color",
                            PublicColourText.exact(product, language));
                }
                /* No size: the Maat is one language-neutral value, never translated. */
            }

            publicPhotos.selected(family, members, channel).stream()
                    .sorted(Comparator.comparingInt(image -> image.position))
                    .forEach(image -> {
                        List<ProductFamilyDto.AltTextDto> alts = blank(image.altTextsJson)
                                ? List.of()
                                : read(image.altTextsJson,
                                        new TypeReference<List<ProductFamilyDto.AltTextDto>>() {});
                        /* Same rule as the public DTO: an explicit alt or one generated from
                           the exact family name. Only a genuine gap is reported. */
                        LanguageFallback.Resolved<String> alt = FamilyPhotoAltText.resolve(
                                family, image, members, alts, language);
                        if (blank(alt.value()) || alt.sourceLanguage() != language) {
                            missing.add(prefix + ".images." + image.sourceKey + "."
                                    + locale + ".alt");
                        }
                    });

            (lookups == null ? content.missingRequired(scope, language) : lookups.missingCopy(scope, language)).forEach(key ->
                    missing.add(channelKey + ".copy." + locale + "." + key));
        }
        return List.copyOf(missing);
    }

    public void validateReadyOrPublished(ProductFamilyEntity family, List<ProductEntity> members) {
        List<String> missing = issues(family, members);
        if (!missing.isEmpty()) {
            throw new BusinessRuleException("Publicatiecopy is onvolledig: "
                    + String.join("; ", missing));
        }
    }

    private boolean familyUses(
            ProductFamilyEntity family, Function<ProductFamilyTextEntity, String> field) {
        return !blank(family.format) || family.texts.stream().map(field).anyMatch(value -> !blank(value));
    }

    private boolean familyUsesHighlights(ProductFamilyEntity family) {
        return !readStrings(family.highlightsJson).isEmpty()
                || family.texts.stream().anyMatch(text -> !readStrings(text.highlightsJson).isEmpty());
    }

    private static boolean categoryUsesMobileName(CategoryEntity category) {
        return category != null && (!blank(category.mobileName)
                || category.texts.stream().anyMatch(text -> !blank(text.mobileName)));
    }

    private static boolean categoryUsesNavigationName(CategoryEntity category) {
        return category != null && (!blank(category.navigationName)
                || category.texts.stream().anyMatch(text -> !blank(text.navigationName)));
    }

    private static boolean categoryUsesFooterName(CategoryEntity category) {
        return category != null && (!blank(category.footerName)
                || category.texts.stream().anyMatch(text -> !blank(text.footerName)));
    }

    private static boolean productUses(
            ProductEntity product, String base, Function<ProductTextEntity, String> field) {
        return !blank(base) || product.texts.stream().map(field).anyMatch(value -> !blank(value));
    }

    private static boolean productUsesPublicName(ProductEntity product) {
        return !blank(product.publicName) || !blank(product.name)
                || product.texts.stream().anyMatch(text ->
                        !blank(text.publicName) || !blank(text.name));
    }

    private List<String> readStrings(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        return read(raw, new TypeReference<List<String>>() {});
    }

    private <T> T read(String raw, TypeReference<T> type) {
        try {
            return json.readValue(raw, type);
        } catch (Exception exception) {
            throw new BusinessRuleException("Ongeldige publieke vertaling in de database");
        }
    }

    private static <T> String value(T row, Function<T, String> field) {
        return row == null ? null : field.apply(row);
    }

    private static void required(List<String> missing, String path, String value) {
        if (blank(value)) missing.add(path);
    }

    private static boolean ready(PublicationState state) {
        return state == PublicationState.READY || state == PublicationState.PUBLISHED;
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }
}
