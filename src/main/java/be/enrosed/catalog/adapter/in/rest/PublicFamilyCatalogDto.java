package be.enrosed.catalog.adapter.in.rest;

import be.enrosed.catalog.domain.CatalogChannel;
import be.enrosed.shared.Language;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Public family catalogue projection. It intentionally contains no suppliers,
 * costs, provenance, source identifiers, conflicts, or internal observations.
 */
public record PublicFamilyCatalogDto(
        CatalogChannel channel,
        Language language,
        List<Language> fallbackChain,
        long siteCopyRevision,
        String catalogRevision,
        Map<String, LocalizedValueDto> siteCopy,
        List<CategoryDto> categories,
        List<FamilyDto> families,
        /** False when staff withhold prices on the whole website: every {@code publicPrice} is then null on purpose. */
        boolean pricesVisible
) {
    public PublicFamilyCatalogDto(CatalogChannel channel, Language language, List<Language> fallbackChain,
                                  long siteCopyRevision, String catalogRevision,
                                  Map<String, LocalizedValueDto> siteCopy,
                                  List<CategoryDto> categories, List<FamilyDto> families) {
        this(channel, language, fallbackChain, siteCopyRevision, catalogRevision, siteCopy,
                categories, families, true);
    }

    public record FamilyDto(
            Long id,
            String familyKey,
            String publicHandle,
            String name,
            String summary,
            String description,
            String format,
            List<String> highlights,
            CategoryDto category,
            int productPosition,
            Long cardFeaturedProductId,
            List<String> tags,
            String status,
            SeoDto seo,
            DimensionsDto dimensions,
            List<PackageDto> packages,
            List<ImageDto> images,
            List<VariantDto> variants,
            Map<String, Language> textSources,
            /** WEBSITE only: the quote page photo, always one of {@code images}; null otherwise. */
            Long quoteImageId
    ) {
        public FamilyDto(Long id, String familyKey, String publicHandle, String name, String summary,
                         String description, String format, List<String> highlights,
                         CategoryDto category, int productPosition, Long cardFeaturedProductId,
                         List<String> tags, String status, SeoDto seo, DimensionsDto dimensions,
                         List<PackageDto> packages, List<ImageDto> images, List<VariantDto> variants,
                         Map<String, Language> textSources) {
            this(id, familyKey, publicHandle, name, summary, description, format, highlights,
                    category, productPosition, cardFeaturedProductId, tags, status, seo, dimensions,
                    packages, images, variants, textSources, null);
        }
    }

    public record CategoryDto(
            String key,
            String name,
            int position,
            String eyebrow,
            String description,
            String mobileName,
            String navigationName,
            String footerName,
            Long featuredProductId,
            Map<String, Language> textSources,
            /** The category's own photo, public: the picture a collection opens with; null when none. */
            String photoUrl,
            Integer photoWidth,
            Integer photoHeight
    ) {}

    public record SeoDto(String title, String description) {}

    /** Legacy wire names; length=B, width=D, height=H. */
    public record DimensionsDto(
            BigDecimal length,
            BigDecimal width,
            BigDecimal height,
            String unit,
            String raw
    ) {}

    public record PackageDto(
            String packageType,
            int position,
            DimensionsDto dimensions,
            Integer piecesPerPackage,
            BigDecimal weight,
            String weightUnit,
            Long variantProductId
    ) {}

    public record ImageDto(
            Long id,
            String smallUrl,
            String largeUrl,
            Integer smallWidth,
            Integer smallHeight,
            Integer largeWidth,
            Integer largeHeight,
            String alt,
            int position,
            Long variantProductId,
            String variantExternalId,
            String variantColor,
            Map<String, Language> textSources
    ) {}

    public record VariantDto(
            Long id,
            String sku,
            String barcode,
            String color,
            /** The Maat as typed on the product, the same in every language; {@code textSources.size} is always exact. */
            String size,
            String colorHex,
            String name,
            int position,
            String availability,
            Long primaryImageId,
            PublicPriceDto publicPrice,
            Map<String, Language> textSources,
            String salesUnit,
            Integer piecesPerDisplay,
            /** What one piece is called in the requested language; {@code textSources.unit} is always exact. */
            UnitDto unit,
            /** "Verkocht per": CARTON, PACKAGE or UNIT, never null. Not a price, so never hidden. */
            String orderStep,
            /** Sales units one order step moves; null for a carton step whose carton content is unknown. */
            Integer unitsPerOrderStep,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            WebsiteStockDto websiteStock
    ) {
        public VariantDto(Long id, String sku, String barcode, String color, String size, String colorHex,
                          String name, int position, String availability, Long primaryImageId,
                          PublicPriceDto publicPrice, Map<String, Language> textSources,
                          String salesUnit, Integer piecesPerDisplay) {
            this(id, sku, barcode, color, size, colorHex, name, position, availability,
                    primaryImageId, publicPrice, textSources, salesUnit, piecesPerDisplay, null, "CARTON", null, null);
        }

        public VariantDto(Long id, String sku, String barcode, String color, String size, String colorHex,
                          String name, int position, String availability, Long primaryImageId,
                          PublicPriceDto publicPrice, Map<String, Language> textSources) {
            this(id, sku, barcode, color, size, colorHex, name, position, availability,
                    primaryImageId, publicPrice, textSources, "PIECE", null);
        }
    }

    public record PublicPriceDto(
            BigDecimal amount,
            String currency,
            BigDecimal compareAtAmount
    ) {}
}
