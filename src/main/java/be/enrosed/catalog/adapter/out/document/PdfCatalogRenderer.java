package be.enrosed.catalog.adapter.out.document;

import be.enrosed.catalog.application.CatalogExportService;
import be.enrosed.catalog.application.CataloguePhotoPlan;
import be.enrosed.catalog.application.ContentTranslationService;
import be.enrosed.catalog.application.port.out.CatalogDocumentRenderer;
import be.enrosed.catalog.application.port.out.CatalogFamilyReader;
import be.enrosed.catalog.application.port.out.CataloguePallet;
import be.enrosed.catalog.application.port.out.PhotoStorage;
import be.enrosed.catalog.domain.Category;
import be.enrosed.catalog.domain.ContentScope;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.Photo;
import be.enrosed.catalog.domain.Product;
import be.enrosed.shared.Brand;
import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.ColourSwatches;
import be.enrosed.shared.DocumentFormat;
import be.enrosed.shared.DocumentText;
import be.enrosed.shared.Language;
import be.enrosed.shared.LanguageFallback;
import be.enrosed.shared.LocalizationIncompleteException;
import be.enrosed.shared.UnitNames;
import be.enrosed.shared.company.CompanyProfile;
import be.enrosed.shared.company.CompanyProfileService;
import be.enrosed.shared.security.StaffContactService;
import io.quarkus.qute.Location;
import io.quarkus.qute.Template;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;

import java.awt.Color;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Premium compact catalogue and family-based ENROSED wholesale brochure. */
@ApplicationScoped
public class PdfCatalogRenderer implements CatalogDocumentRenderer {

    private static final Logger LOG = Logger.getLogger(PdfCatalogRenderer.class);
    /**
     * Conservative A4 budget including chapter rows; long real SKUs wrap over several lines, and
     * every family row carries pallet, 20ft and 40ft. A layout whose overview still runs into the
     * footnote is laid out again with fewer rows, down to {@link #MIN_OVERVIEW_ROWS_PER_PAGE}.
     */
    private static final int OVERVIEW_ROWS_PER_PAGE = 10;
    private static final int MIN_OVERVIEW_ROWS_PER_PAGE = 6;
    /** The first layout, then compact, tight or bare sheets and fewer overview rows where they are needed. */
    private static final int MAX_BROCHURE_LAYOUTS = 5;
    /**
     * The compact catalogue's bottom page margin and the lines of footer note it holds above the brand
     * line. Each line more makes the margin one note line (6.4 pt at 1.3, 3 mm) deeper; past three
     * more the copy itself is too long and the margin stops growing.
     */
    private static final int COMPACT_FOOTER_MM = 20;
    private static final int COMPACT_FOOTER_LINES = 3;
    private static final int COMPACT_FOOTER_LINE_MM = 3;
    private static final int COMPACT_FOOTER_MAX_EXTRA_LINES = 3;
    /** All chapters share the same restrained bordeaux brand palette. */
    private static final int TONE_COUNT = 1;
    /* Real four-variant families with complete translated sales copy still fit the compact
       A4 composition. Keep a generous guard for pathological dashboard content without
       rejecting normal, print-ready product families. */
    private static final int FAMILY_PAGE_CAPACITY = 3_400;
    /** The overview says each family in one line; longer copy is cut at a word. */
    private static final int OVERVIEW_SUMMARY_CHARS = 92;
    /* A recipient's name fits two cover lines and one running header line at these lengths. */
    private static final int RECIPIENT_LINE_CHARS = 80;
    private static final int RECIPIENT_HEADER_CHARS = 48;
    private static final Color CATALOG_IMAGE_BACKGROUND = Color.WHITE;
    /** Row-major order matches the single, reviewed five-by-four rose-head photograph. */
    private static final List<String> PALETTE_COLOURS = List.of(
            "white", "ivory", "champagne", "peach", "yellow",
            "blushPink", "rosePink", "fuchsia", "cherryPink", "orange",
            "red", "bordeaux", "lilac", "purple", "black",
            "lightBlue", "blue", "navy", "mint", "emerald");

    private final Template simpleTemplate;
    private final Template brochureTemplate;
    private final be.enrosed.catalog.application.ProductService products;
    private final PhotoStorage photoStorage;
    private final Brand brand;
    private final CompanyProfileService company;
    private final CatalogPdfFonts fonts;
    private final PdfImageEncoder imageEncoder;
    private final CatalogEditorialAssets editorial;
    private final ContentTranslationService content;
    private final StaffContactService staffContacts;

    public PdfCatalogRenderer(@Location("catalog.html") Template simpleTemplate,
                              @Location("catalog-brochure.html") Template brochureTemplate,
                              be.enrosed.catalog.application.ProductService products,
                              PhotoStorage photoStorage,
                              Brand brand,
                              CompanyProfileService company,
                              CatalogPdfFonts fonts,
                              PdfImageEncoder imageEncoder,
                              CatalogEditorialAssets editorial,
                              ContentTranslationService content,
                              StaffContactService staffContacts) {
        this.simpleTemplate = simpleTemplate;
        this.brochureTemplate = brochureTemplate;
        this.products = products;
        this.photoStorage = photoStorage;
        this.brand = brand;
        this.company = company;
        this.fonts = fonts;
        this.imageEncoder = imageEncoder;
        this.editorial = editorial;
        this.content = content;
        this.staffContacts = staffContacts;
    }

    /**
     * One product in the compact catalogue: the colours of a family that share everything printed
     * above them (carton, pallet, kar, 20ft, 40ft and price). A family whose colours differ in one
     * of those gives one product per set of equal colours, so every printed figure is true for
     * every colour listed under it.
     */
    public record CompactProduct(
            String name,
            /** The Maat ("5.5*6cm"), empty when the colours have different ones: each colour then says its own. */
            String size,
            /** "6 × 6 × 5.5 cm" in B × D × H; distinct values joined. */
            String productSize,
            String hsCode,
            /** "40 bowls", "24 pcs", "5 displays (40 roses)". */
            String cartonQuantity,
            /** "34 × 20 × 35 cm". */
            String cartonSize,
            /** "3,360 bowls" and "(84 cartons)" on one europallet; "-" and "" when unknown. */
            String palletUnits, String palletCartons,
            /** The same on one Deense kar. */
            String karUnits, String karCartons,
            String capacity20Ft, String capacity40Ft,
            /** Null without prices. */
            String priceLabel, String displayPriceLabel, String perUnitLabel,
            /** Whether the colours get a photo cell: photos asked for and at least one colour has one. */
            boolean photos,
            List<CompactColour> colours,
            /** The price is "Prijs op aanvraag": there is no unit to print after it. */
            boolean priceOnRequest) {

        public CompactProduct {
            colours = List.copyOf(colours);
        }

        public CompactFigure carton() { return CompactFigure.of(cartonQuantity, cartonSize); }
        public CompactFigure pallet() { return CompactFigure.of(palletUnits, palletCartons); }
        public CompactFigure kar() { return CompactFigure.of(karUnits, karCartons); }
        public CompactFigure gp() { return CompactFigure.of(capacity20Ft, ""); }
        public CompactFigure hc() { return CompactFigure.of(capacity40Ft, ""); }

        /** "Display (8 bowls)" of "Display (8 bowls): € 31,60"; null without a display price. */
        public String displayPriceHead() {
            int split = displayPriceSplit();
            return split < 0 ? null : displayPriceLabel.substring(0, split);
        }

        public String displayPriceAmount() {
            int split = displayPriceSplit();
            return split < 0 ? null : displayPriceLabel.substring(split + 2);
        }

        private int displayPriceSplit() {
            return displayPriceLabel == null ? -1 : displayPriceLabel.lastIndexOf(": ");
        }

        /** The card's layout follows it: one colour, two or three, four or more. */
        public int colourCount() { return colours.size(); }

        /** Every colour is out of stock: the card says so once, in its heading. */
        public boolean allOutOfStock() {
            return !colours.isEmpty() && colours.stream().allMatch(CompactColour::outOfStock);
        }
    }

    /**
     * One logistics figure of a compact product: "3.360 bowls" whole, and split into its number and its
     * unit word so a layout can set them apart; the detail is the line under it ("(84 omdozen)", a size).
     */
    public record CompactFigure(String text, String number, String unit, String detail) {
        private static final java.util.regex.Pattern LEADING_NUMBER =
                java.util.regex.Pattern.compile("^([0-9](?:[0-9.,\\u00a0\\u202f ]*[0-9])?)\\s*(.*)$");

        static CompactFigure of(String text, String detail) {
            String value = text == null ? "" : text.strip();
            java.util.regex.Matcher matcher = LEADING_NUMBER.matcher(value);
            boolean split = matcher.matches();
            return new CompactFigure(value, split ? matcher.group(1) : value, split ? matcher.group(2) : "",
                    detail == null ? "" : detail);
        }

        /** False for "-": nothing is known or nothing fits. */
        public boolean known() {
            return !text.isEmpty() && !"-".equals(text);
        }
    }

    /** One colour (SKU) of a compact product. */
    public record CompactColour(
            /** "Cherry Pink", with " · 12x25" when the product's colours differ in Maat. */
            String label,
            /** The swatch colour, or null. */
            String swatch,
            String sku, String ean, String cartonEan,
            /** The colour's own photo as a data URI, or null. */
            String image,
            boolean outOfStock) {
        public boolean hasSwatch() {
            return swatch != null && !swatch.isBlank();
        }
    }

    public record CompactSection(String number, String name, String description, List<CompactProduct> products) {
        public CompactSection {
            products = List.copyOf(products);
        }

    }

    public record BrochureVariant(
            String sku, String name, String colour, String size, String colourHex,
            String productSize, String cartonSize, int piecesPerCarton,
            String ean, String priceLabel, String image, String gpCapacity, String displayPriceLabel, String cartonQuantityLabel,
            String perUnitLabel,
            /** Units on one europallet and in one 40' HC, worded like the 20ft figure; "-" when unknown. */
            String palletCapacity, String hcCapacity,
            /** Units on one Deense kar, worded the same; "-" when unknown. */
            String karCapacity) {
        public BrochureVariant(String sku, String name, String colour, String size, String colourHex,
                               String productSize, String cartonSize, int piecesPerCarton,
                               String ean, String priceLabel, String image, String gpCapacity,
                               String displayPriceLabel, String cartonQuantityLabel, String perUnitLabel,
                               String palletCapacity, String hcCapacity) {
            this(sku, name, colour, size, colourHex, productSize, cartonSize, piecesPerCarton,
                    ean, priceLabel, image, gpCapacity, displayPriceLabel, cartonQuantityLabel, perUnitLabel,
                    palletCapacity, hcCapacity, "-");
        }
        public BrochureVariant(String sku, String name, String colour, String size, String colourHex,
                               String productSize, String cartonSize, int piecesPerCarton,
                               String ean, String priceLabel, String image, String gpCapacity,
                               String displayPriceLabel, String cartonQuantityLabel, String perUnitLabel) {
            this(sku, name, colour, size, colourHex, productSize, cartonSize, piecesPerCarton,
                    ean, priceLabel, image, gpCapacity, displayPriceLabel, cartonQuantityLabel, perUnitLabel,
                    "-", "-", "-");
        }
        public BrochureVariant(String sku, String name, String colour, String size, String colourHex,
                               String productSize, String cartonSize, int piecesPerCarton,
                               String ean, String priceLabel, String image, String gpCapacity,
                               String displayPriceLabel, String cartonQuantityLabel) {
            this(sku, name, colour, size, colourHex, productSize, cartonSize, piecesPerCarton,
                    ean, priceLabel, image, gpCapacity, displayPriceLabel, cartonQuantityLabel, null);
        }
        public BrochureVariant(String sku, String name, String colour, String size, String colourHex,
                               String productSize, String cartonSize, int piecesPerCarton,
                               String ean, String priceLabel, String image, String gpCapacity) {
            this(sku, name, colour, size, colourHex, productSize, cartonSize, piecesPerCarton,
                    ean, priceLabel, image, gpCapacity, null, null);
        }
        public BrochureVariant(String sku, String name, String colour, String size, String colourHex,
                               String productSize, String cartonSize, int piecesPerCarton,
                               String ean, String priceLabel, String image) {
            this(sku, name, colour, size, colourHex, productSize, cartonSize, piecesPerCarton,
                    ean, priceLabel, image, "-");
        }

        public BrochureVariant(String sku, String name, String colour, String size, String colourHex,
                               String productSize, String cartonSize, int piecesPerCarton,
                               String ean, String priceLabel) {
            this(sku, name, colour, size, colourHex, productSize, cartonSize, piecesPerCarton,
                    ean, priceLabel, null);
        }
    }

    /** One line of the specification block: a translated label and its value. */
    public record SpecRow(String label, String value) {}

    /** Whether the variants differ in any of pallet, kar, 20ft and 40ft, as their table cells word them. */
    static boolean capacitiesDiffer(List<BrochureVariant> variants) {
        return variants != null && variants.size() > 1
                && (distinctCount(variants, BrochureVariant::palletCapacity) > 1
                || distinctCount(variants, BrochureVariant::karCapacity) > 1
                || distinctCount(variants, BrochureVariant::gpCapacity) > 1
                || distinctCount(variants, BrochureVariant::hcCapacity) > 1);
    }

    private static long distinctCount(List<BrochureVariant> variants,
                                      java.util.function.Function<BrochureVariant, String> value) {
        return variants.stream().map(value).distinct().limit(2).count();
    }

    /** Millimetre offsets expose one rose from the shared plate without modifying its pixels. */
    public record PaletteColour(String label, int left, int top) {}

    public record BrochureFamily(
            String anchor, String number, String name, String summary, String description, String format,
            List<String> highlights, String categoryKey, String categoryName, String familySize,
            String packageLine, String overviewImage, PhotoLayout photos,
            String referencePriceLabel, boolean compactDetail,
            List<BrochureVariant> variants, List<SpecRow> specs,
            /** The printed page this family sits on; 0 until the book is paginated. */
            int page,
            /** The facts the range table shows on one line. */
            RangeFacts facts,
            /** The chapter's tint class: bordeaux for the first chapter, then the other tones. */
            String tone, boolean largeDetailPhoto, String displayPriceLabel,
            /** "per bowl" when every variant shares the unit; null leaves the price without a suffix. */
            String perUnitLabel,
            /** For a sheet the compact design cannot hold: a smaller hero and colour strip. */
            boolean tightDetail,
            /** The last resort, when even that does not hold: no colour photos, gallery or long description,
                so the variant table with its prices always stays on the page. */
            boolean bareDetail) {

        public BrochureFamily(String anchor, String number, String name, String summary, String description,
                String format, List<String> highlights, String categoryKey, String categoryName,
                String familySize, String packageLine, String overviewImage, PhotoLayout photos,
                String referencePriceLabel, boolean compactDetail, List<BrochureVariant> variants,
                List<SpecRow> specs, int page, RangeFacts facts, String tone, boolean largeDetailPhoto,
                String displayPriceLabel, String perUnitLabel) {
            this(anchor, number, name, summary, description, format, highlights, categoryKey, categoryName,
                    familySize, packageLine, overviewImage, photos, referencePriceLabel, compactDetail,
                    variants, specs, page, facts, tone, largeDetailPhoto, displayPriceLabel, perUnitLabel, false, false);
        }

        public BrochureFamily(String anchor, String number, String name, String summary, String description,
                String format, List<String> highlights, String categoryKey, String categoryName,
                String familySize, String packageLine, String overviewImage, PhotoLayout photos,
                String referencePriceLabel, boolean compactDetail, List<BrochureVariant> variants,
                List<SpecRow> specs, int page, RangeFacts facts, String tone, boolean largeDetailPhoto,
                String displayPriceLabel) {
            this(anchor, number, name, summary, description, format, highlights, categoryKey, categoryName,
                    familySize, packageLine, overviewImage, photos, referencePriceLabel, compactDetail,
                    variants, specs, page, facts, tone, largeDetailPhoto, displayPriceLabel, (String) null);
        }

        public BrochureFamily(String anchor, String number, String name, String summary, String description,
                String format, List<String> highlights, String categoryKey, String categoryName,
                String familySize, String packageLine, String overviewImage, PhotoLayout photos,
                String referencePriceLabel, boolean compactDetail, List<BrochureVariant> variants,
                List<SpecRow> specs, int page, RangeFacts facts, String tone, boolean largeDetailPhoto) {
            this(anchor, number, name, summary, description, format, highlights, categoryKey, categoryName,
                    familySize, packageLine, overviewImage, photos, referencePriceLabel, compactDetail,
                    variants, specs, page, facts, tone, largeDetailPhoto, (String) null);
        }

        /** Compatibility for callers written before the pages were numbered. */
        public BrochureFamily(
                String anchor, String number, String name, String summary, String description,
                String format, List<String> highlights, String categoryKey, String categoryName,
                String familySize, String packageLine, String overviewImage, PhotoLayout photos,
                String referencePriceLabel, boolean compactDetail,
                List<BrochureVariant> variants, List<SpecRow> specs) {
            this(anchor, number, name, summary, description, format, highlights, categoryKey,
                    categoryName, familySize, packageLine, overviewImage, photos, referencePriceLabel,
                    compactDetail, variants, specs, 0, RangeFacts.empty(), "tone-1", false);
        }

        /** The same family on its printed page, numbered in reading order. */
        public BrochureFamily placed(String number, int page) {
            return placed(number, page, tone);
        }

        /** The same family on its printed page, numbered in reading order, in its chapter's tint. */
        public BrochureFamily placed(String number, int page, String tone) {
            return new BrochureFamily("family-" + number, number, name, summary, description, format,
                    highlights, categoryKey, categoryName, familySize, packageLine, overviewImage, photos,
                    referencePriceLabel, compactDetail, variants, specs, page, facts, tone, largeDetailPhoto, displayPriceLabel,
                    perUnitLabel, tightDetail, bareDetail);
        }

        /** The same sheet in the compact design, for content the spacious sheet cannot hold. */
        public BrochureFamily compact() {
            return new BrochureFamily(anchor, number, name, summary, description, format, highlights,
                    categoryKey, categoryName, familySize, packageLine, overviewImage, photos,
                    referencePriceLabel, true, variants, specs, page, facts, tone, largeDetailPhoto,
                    displayPriceLabel, perUnitLabel, tightDetail, bareDetail);
        }

        /** The compact sheet with a smaller hero and colour strip, for content the compact design cannot hold. */
        public BrochureFamily tight() {
            return new BrochureFamily(anchor, number, name, summary, description, format, highlights,
                    categoryKey, categoryName, familySize, packageLine, overviewImage, photos,
                    referencePriceLabel, true, variants, specs, page, facts, tone, largeDetailPhoto,
                    displayPriceLabel, perUnitLabel, true, bareDetail);
        }

        /** The tight sheet without colour photos, gallery or long description: the variant table stays whole. */
        public BrochureFamily bare() {
            return new BrochureFamily(anchor, number, name, summary, description, format, highlights,
                    categoryKey, categoryName, familySize, packageLine, overviewImage, photos,
                    referencePriceLabel, true, variants, specs, page, facts, tone, largeDetailPhoto,
                    displayPriceLabel, perUnitLabel, true, true);
        }

        /** The one line the overview says about this family. */
        public String overviewSummary() {
            String source = present(summary) ? summary : present(format) ? format : description;
            if (!present(source)) return "";
            String text = source.strip().replaceAll("\\s+", " ");
            if (text.length() <= OVERVIEW_SUMMARY_CHARS) return text;
            int cut = text.lastIndexOf(' ', OVERVIEW_SUMMARY_CHARS);
            return text.substring(0, cut > 40 ? cut : OVERVIEW_SUMMARY_CHARS).strip() + "…";
        }

        /** Compatibility for callers written before the specification block existed. */
        public BrochureFamily(
                String anchor, String number, String name, String summary, String description,
                String format, List<String> highlights, String categoryKey, String categoryName,
                String familySize, String packageLine, String overviewImage, PhotoLayout photos,
                String referencePriceLabel, boolean compactDetail, List<BrochureVariant> variants) {
            this(anchor, number, name, summary, description, format, highlights, categoryKey,
                    categoryName, familySize, packageLine, overviewImage, photos, referencePriceLabel,
                    compactDetail, variants, List.of());
        }

        /** The story column only earns its width when there is a story to tell. */
        public boolean hasStory() {
            return present(summary) || present(description)
                    || (highlights != null && !highlights.isEmpty());
        }

        /** One variant reads better as a specification list than as a one-row table. */
        public boolean showVariantTable() {
            return variants != null && variants.size() > 1;
        }

        /** Colour photographs identify the selected SKUs independently of the hero budget. */
        public boolean showVariantPhotos() {
            return showVariantTable() && variants.stream().anyMatch(variant -> present(variant.image()));
        }

        public List<List<BrochureVariant>> variantPhotoRows() {
            if (!showVariantPhotos()) return List.of();
            List<List<BrochureVariant>> rows = new ArrayList<>();
            for (int index = 0; index < variants.size(); index += 4) {
                rows.add(variants.subList(index, Math.min(index + 4, variants.size())));
            }
            return List.copyOf(rows);
        }

        /** An entirely unknown EAN column only consumes room needed by actual SKU values. */
        public boolean showVariantEan() {
            return variants != null && variants.stream()
                    .anyMatch(variant -> present(variant.ean()) && !"-".equals(variant.ean()));
        }

        /**
         * Differing or partially unknown capacities belong to the individual SKU: when any of pallet,
         * 20ft and 40ft differs, all three go on a line of their own under each variant row (and none
         * in the specification list), so the trio is never split.
         */
        public boolean showVariantCapacities() {
            return showVariantTable() && capacitiesDiffer(variants);
        }

        /** A single product without story copy gets the large product shot and the roomy list. */
        public boolean sheetLayout() {
            return !hasStory() && !showVariantTable();
        }
    }

    public record BrochureSection(
            String number, String name, String description, String categoryKey,
            EditorialLayout images,
            String familyCountLabel, List<BrochureFamily> families,
            /** The printed page the chapter starts on; 0 until the book is paginated. */
            int page,
            /** The chapter's tint class: bordeaux first, then the other tones in turn. */
            String tone) {

        /** Compatibility for callers written before the pages were numbered. */
        public BrochureSection(String number, String name, String description, String categoryKey,
                               EditorialLayout images, String familyCountLabel,
                               List<BrochureFamily> families) {
            this(number, name, description, categoryKey, images, familyCountLabel, families, 0, "tone-1");
        }

        /** Compatibility for callers written before the chapters were tinted. */
        public BrochureSection(String number, String name, String description, String categoryKey,
                               EditorialLayout images, String familyCountLabel,
                               List<BrochureFamily> families, int page) {
            this(number, name, description, categoryKey, images, familyCountLabel, families, page, "tone-1");
        }

        /** A repeated category run continues with its family sheet, without another opener. */
        public boolean hasIntroduction() {
            return families != null && !families.isEmpty() && families.getFirst().page() > page;
        }
    }

    public record PhotoTile(String image, String cssClass, int rowSpan) {}

    public record PhotoRow(List<PhotoTile> tiles) {}

    public record PhotoLayout(
            String kind, boolean present, int count, List<PhotoRow> rows, List<String> extras) {
        static PhotoLayout empty() {
            return new PhotoLayout("empty", false, 0, List.of(), List.of());
        }
    }

    public record EditorialTile(String image, int columnSpan) {}

    public record EditorialRow(String cssClass, List<EditorialTile> tiles) {}

    public record EditorialLayout(
            String kind, boolean present, List<EditorialRow> rows) {
        static EditorialLayout empty() {
            return new EditorialLayout("empty", false, List.of());
        }
    }

    /** One colour a family comes in: the swatch when the product card knows it, else just the name. */
    public record ColourDot(String hex, String name) {
        public boolean hasHex() {
            return present(hex);
        }
    }

    /**
     * What a buyer scans in the range table, one line per family: the facts
     * every variant shares, or the first two when they differ. Colours are
     * dots, not prose; the description stays on the family page.
     */
    public record RangeFacts(String skuLabel, List<ColourDot> colours, String colourLabel, String sizeLabel,
                             String productSize, String packaging, String carton, String cartonPieces,
                             String cbm, String hcCapacity, String ean, String gpCapacity,
                             /** Units on one europallet; printed with 20ft and 40ft, "-" when unknown. */
                             String palletCapacity,
                             /** Units on one Deense kar, printed after the pallet; "-" when unknown. */
                             String karCapacity) {
        public RangeFacts(String skuLabel, List<ColourDot> colours, String colourLabel, String sizeLabel,
                          String productSize, String packaging, String carton, String cartonPieces,
                          String cbm, String hcCapacity, String ean, String gpCapacity, String palletCapacity) {
            this(skuLabel, colours, colourLabel, sizeLabel, productSize, packaging, carton,
                    cartonPieces, cbm, hcCapacity, ean, gpCapacity, palletCapacity, "-");
        }

        public RangeFacts(String skuLabel, List<ColourDot> colours, String colourLabel, String sizeLabel,
                          String productSize, String packaging, String carton, String cartonPieces,
                          String cbm, String hcCapacity, String ean, String gpCapacity) {
            this(skuLabel, colours, colourLabel, sizeLabel, productSize, packaging, carton,
                    cartonPieces, cbm, hcCapacity, ean, gpCapacity, "-");
        }

        public RangeFacts(String skuLabel, List<ColourDot> colours, String colourLabel, String sizeLabel,
                          String productSize, String packaging, String carton, String cartonPieces,
                          String cbm, String hcCapacity, String ean) {
            this(skuLabel, colours, colourLabel, sizeLabel, productSize, packaging, carton,
                    cartonPieces, cbm, hcCapacity, ean, "-");
        }

        static RangeFacts empty() {
            return new RangeFacts("", List.of(), "", "", "", "", "", "", "", "", "");
        }
    }

    /** A line of the range table: a chapter heading in its tint, or one family with its facts. */
    public record OverviewRow(boolean header, String tone, String number, String name, String countLabel,
                              String anchor, int page, String image, RangeFacts facts, String priceLabel, String displayPriceLabel,
                              String perUnitLabel) {
        static OverviewRow group(BrochureSection section) {
            return new OverviewRow(true, section.tone(), section.number(), section.name(),
                    section.familyCountLabel(), "", section.page(), null, RangeFacts.empty(), null, null, null);
        }

        static OverviewRow family(BrochureFamily family) {
            return new OverviewRow(false, family.tone(), family.number(), family.name(), "",
                    family.anchor(), family.page(), family.overviewImage(), family.facts(),
                    family.referencePriceLabel(), family.displayPriceLabel(), family.perUnitLabel());
        }

        /**
         * "Display (12 st.):" of "Display (12 st.): € 49,00 - € 54,00": the narrow price cell puts
         * the amount under these words. The whole label when it names no amount after a colon.
         */
        public String displayPriceHead() {
            int split = displayPriceSplit();
            return split < 0 ? displayPriceLabel : displayPriceLabel.substring(0, split + 1).strip();
        }

        /** "€ 49,00 - € 54,00": the amount after the words; empty when the label has no colon. */
        public String displayPriceAmount() {
            int split = displayPriceSplit();
            return split < 0 ? "" : displayPriceLabel.substring(split + 1).strip();
        }

        /* Every language's display total ends in ": {price}" (" : " in French); the amount has no colon. */
        private int displayPriceSplit() {
            return displayPriceLabel == null ? -1 : displayPriceLabel.lastIndexOf(": ");
        }
    }

    public record OverviewPage(int number, int total, List<OverviewRow> rows) {}

    @Override
    public Document render(CatalogExportService.Model catalog) {
        if (catalog.request().resolvedLayout() == CatalogExportService.Layout.BROCHURE) {
            return new Document(fileName(catalog), brochurePdf(catalog), "application/pdf");
        }
        return new Document(fileName(catalog), compactPdf(catalog), "application/pdf");
    }

    /**
     * The name the studio saves the PDF under, built the same way there:
     * "enrosed-prijslijst-bloemen-janssens-nl.pdf" for a recipient, else
     * "enrosed-brochure-nl.pdf" or "enrosed-catalogus-nl.pdf".
     */
    static String fileName(CatalogExportService.Model catalog) {
        String language = catalogLanguage(catalog.request().language()).code();
        if (catalog.recipient() != null) {
            return "enrosed-prijslijst-" + catalog.recipient().fileSlug() + "-" + language + ".pdf";
        }
        return (catalog.request().resolvedLayout() == CatalogExportService.Layout.BROCHURE
                ? "enrosed-brochure-" : "enrosed-catalogus-") + language + ".pdf";
    }

    /**
     * The compact catalogue's footer note stands in the bottom page margin, which does not grow with
     * its text. The layout is read before the PDF is written; a note that runs past the lines the
     * margin holds (CompactFooterFit says when) is laid out again with a deeper margin, reusing the
     * photos already prepared, so the brand line and the page number never reach the paper edge.
     * Every other compact PDF is written from its first layout, as before.
     */
    private byte[] compactPdf(CatalogExportService.Model catalog) {
        requireCompleteCopy(catalog);
        PhotoResolver photos = new PhotoResolver();
        int[] noteLines = new int[1];
        Optional<byte[]> pdf = fonts.render(simpleHtml(catalog, photos, 0), laidOut -> {
            noteLines[0] = CompactFooterFit.noteLines(laidOut);
            return noteLines[0] <= COMPACT_FOOTER_LINES;
        });
        if (pdf.isPresent()) return pdf.get();
        int extraLines = noteLines[0] - COMPACT_FOOTER_LINES;
        if (extraLines > COMPACT_FOOTER_MAX_EXTRA_LINES) {
            LOG.warnf("De voetnoot van het compacte overzicht telt %d regels; kort de teksten in", (Object) noteLines[0]);
            extraLines = COMPACT_FOOTER_MAX_EXTRA_LINES;
        }
        LOG.infof("De voetnoot van het compacte overzicht telt %d regels; opnieuw met %d mm meer ondermarge",
                (Object) noteLines[0], (Object) (extraLines * COMPACT_FOOTER_LINE_MM));
        return fonts.render(simpleHtml(catalog, photos, extraLines));
    }

    /**
     * A family sheet is one fixed A4 page, so rows that do not fit would be clipped. The layout
     * is checked before the PDF is written; sheets that run into the footer are laid out again
     * in the compact design, reusing the photos already prepared for the first layout.
     */
    private byte[] brochurePdf(CatalogExportService.Model catalog) {
        requireCompleteCopy(catalog);
        PhotoResolver photos = new PhotoResolver();
        Set<String> compactSheets = new LinkedHashSet<>();
        Set<String> tightSheets = new LinkedHashSet<>();
        Set<String> bareSheets = new LinkedHashSet<>();
        int overviewRows = OVERVIEW_ROWS_PER_PAGE;
        List<FamilySheetFit.Overflow> overflows = new ArrayList<>();
        List<FamilySheetFit.OverviewRoom> overview = new ArrayList<>();
        for (int layout = 1; ; layout++) {
            boolean last = layout == MAX_BROCHURE_LAYOUTS;
            int rows = overviewRows;
            overflows.clear();
            overview.clear();
            Optional<byte[]> pdf = fonts.render(
                    brochureHtml(catalog, photos, compactSheets, tightSheets, bareSheets, rows), laidOut -> {
                        overflows.addAll(FamilySheetFit.overflowing(laidOut));
                        overview.addAll(FamilySheetFit.overviewRoom(laidOut));
                        boolean sheetsCanShrink = overflows.stream().anyMatch(overflow -> !overflow.bare());
                        boolean overviewCanShrink = rows > MIN_OVERVIEW_ROWS_PER_PAGE
                                && overview.stream().anyMatch(FamilySheetFit.OverviewRoom::overflowing);
                        return last || (!sheetsCanShrink && !overviewCanShrink);
                    });
            if (pdf.isPresent()) {
                overflows.forEach(overflow -> LOG.warnf(
                        "Catalogusfiche %s is ook compact %.1f mm te lang voor één A4-pagina; kort de teksten in",
                        overflow.anchor(), overflow.millimetres()));
                /* Nothing moves an overview row to the next page: a long table is clipped at the footnote. */
                for (FamilySheetFit.OverviewRoom room : overview) {
                    if (room.overflowing()) {
                        LOG.warnf("Overzichtspagina %d loopt %.1f mm in de voetnoot; de laatste rij wordt afgesneden",
                                (Object) room.page(), -room.millimetres());
                    } else {
                        LOG.debugf("Overzichtspagina %d: %.1f mm vrij boven de voetnoot",
                                (Object) room.page(), room.millimetres());
                    }
                }
                return pdf.get();
            }
            Set<String> nowCompact = new LinkedHashSet<>();
            Set<String> nowTight = new LinkedHashSet<>();
            Set<String> nowBare = new LinkedHashSet<>();
            for (FamilySheetFit.Overflow overflow : overflows) {
                if (!overflow.compact()) nowCompact.add(overflow.anchor());
                else if (!overflow.tight()) nowTight.add(overflow.anchor());
                else if (!overflow.bare()) nowBare.add(overflow.anchor());
            }
            if (!nowCompact.isEmpty()) {
                LOG.infof("Catalogusfiches %s passen niet ruim op hun pagina; compacte opmaak gebruikt", nowCompact);
                compactSheets.addAll(nowCompact);
            }
            if (!nowTight.isEmpty()) {
                LOG.infof("Catalogusfiches %s passen ook compact niet; kleinere beelden gebruikt", nowTight);
                tightSheets.addAll(nowTight);
            }
            if (!nowBare.isEmpty()) {
                LOG.infof("Catalogusfiches %s passen ook klein niet; zonder kleurfoto's en lange tekst", nowBare);
                bareSheets.addAll(nowBare);
            }
            if (rows > MIN_OVERVIEW_ROWS_PER_PAGE
                    && overview.stream().anyMatch(FamilySheetFit.OverviewRoom::overflowing)) {
                /* Below the fullest page: a budget the pagination rounds back to the same pages changes nothing. */
                int fullest = overview.stream().mapToInt(FamilySheetFit.OverviewRoom::rows).max().orElse(rows);
                overviewRows = Math.max(MIN_OVERVIEW_ROWS_PER_PAGE, Math.min(rows, fullest) - 1);
                LOG.infof("Het overzicht loopt in zijn voetnoot; opnieuw met hoogstens %d rijen per pagina",
                        overviewRows);
            }
        }
    }

    private void requireCompleteCopy(CatalogExportService.Model catalog) {
        if (!catalog.request().resolvedStrictLanguage()) return;
        List<String> missing = missingTranslations(catalog);
        if (!missing.isEmpty()) {
            throw new LocalizationIncompleteException("Cataloguscopy voor "
                    + catalogLanguage(catalog.request().language()).code() + " is onvolledig", missing);
        }
    }

    @Override
    public List<String> missingTranslations(CatalogExportService.Model catalog) {
        return strictMissing(catalog, catalogLanguage(catalog.request().language()));
    }

    /** {@code extraFooterLines}: the lines of footer note past the three the bottom margin holds (compactPdf). */
    private String simpleHtml(CatalogExportService.Model catalog, PhotoResolver photos, int extraFooterLines) {
        CatalogExportService.Request request = catalog.request();
        Language language = catalogLanguage(request.language());
        Map<String, String> copy = catalogCopy(language);
        Set<Long> catalogueFamilyPhotoIds = catalog.families().stream()
                .map(CatalogExportService.FamilyGroup::content)
                .filter(Objects::nonNull)
                .flatMap(family -> family.photos().stream())
                .map(CatalogFamilyReader.GalleryPhoto::id)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        /* The pallet and the kar of THIS export (its own heights and spill, or the standard). */
        CataloguePallet.Loads loads = catalog.loads();
        java.util.function.Function<CatalogExportService.FamilyGroup, List<CompactProduct>> compact = group ->
                compactProducts(group, language, request, catalog.prices(), loads, photos, copy,
                        catalogueFamilyPhotoIds);

        List<CompactSection> sections = new ArrayList<>();
        if (request.resolvedPreserveProductOrder()) {
            /* Category transitions label the requested order instead of sorting its family blocks. */
            List<CompactProduct> products = new ArrayList<>();
            String previousKey = null;
            Category previousCategory = null;
            for (CatalogExportService.FamilyGroup group : catalog.families()) {
                String key = categoryKey(group.category(), group.content());
                if (!products.isEmpty() && !Objects.equals(previousKey, key)) {
                    sections.add(compactSection(sections.size() + 1, previousCategory, products, language));
                    products = new ArrayList<>();
                }
                products.addAll(compact.apply(group));
                previousKey = key;
                previousCategory = group.category();
            }
            if (!products.isEmpty()) {
                sections.add(compactSection(sections.size() + 1, previousCategory, products, language));
            }
        } else {
            Map<Long, List<CompactProduct>> byCategory = new LinkedHashMap<>();
            List<Category> ordered = catalog.categoriesById().values().stream()
                    .sorted(Comparator.comparingInt(Category::position))
                    .toList();
            for (Category category : ordered) byCategory.put(category.id(), new ArrayList<>());
            List<CompactProduct> uncategorised = new ArrayList<>();
            for (CatalogExportService.FamilyGroup group : catalog.families()) {
                List<CompactProduct> bucket = group.category() == null
                        ? uncategorised : byCategory.get(group.category().id());
                (bucket == null ? uncategorised : bucket).addAll(compact.apply(group));
            }
            int chapter = 1;
            for (Category category : ordered) {
                List<CompactProduct> products = byCategory.get(category.id());
                if (products.isEmpty()) continue;
                sections.add(new CompactSection(twoDigits(chapter++), category.nameIn(language),
                        category.descriptionIn(language), products));
            }
            if (!uncategorised.isEmpty()) {
                sections.add(new CompactSection(twoDigits(chapter), null, null, uncategorised));
            }
        }

        CompanyProfile profile = company.get();
        String title = present(request.title()) ? request.title().trim()
                : copy(copy, "catalog.simple.title");
        boolean namedUnits = catalog.products().stream().anyMatch(PdfCatalogRenderer::namedUnit);
        return simpleTemplate
                .data("sections", sections)
                .data("itemCount", catalog.products().size())
                .data("itemCountLabel", countLabel(catalog.products().size(),
                        copy(copy, "catalog.simple.item.singular"),
                        copy(copy, "catalog.simple.item.plural")))
                .data("title", title)
                .data("intro", request.intro())
                .data("todayText", DocumentText.date(LocalDate.now(), language))
                .data("languageCode", language.code())
                .data("logo", editorial.image("logo-gold.png"))
                .data("company", profile)
                .data("catalogContacts", staffContacts.catalogContacts())
                .data("footerRoomMm", COMPACT_FOOTER_MM + extraFooterLines * COMPACT_FOOTER_LINE_MM)
                .data("icons", compactIcons())
                .data("recipientLine", recipientLine(catalog, copy, RECIPIENT_LINE_CHARS))
                /* The running header is one line: a long name is cut shorter there. */
                .data("recipientShort", catalog.recipient() == null ? ""
                        : clamp(catalog.recipient().name(), RECIPIENT_HEADER_CHARS))
                .data("validityLine", validityLine(catalog, language, copy))
                .data("footerNote", compactFooterNote(catalog, loads, namedUnits, language, copy))
                .data("copy", copy)
                .render();
    }

    /**
     * The note on every compact page, one text so the footer and its measuring copy cannot differ:
     * whose prices these are and until when (a price list for a recipient; an anonymous list keeps
     * its footer as it was), the standing sentence, then what the per-pallet and per-kar figures
     * assume.
     */
    private static String compactFooterNote(CatalogExportService.Model catalog, CataloguePallet.Loads loads,
                                            boolean namedUnits, Language language, Map<String, String> copy) {
        StringBuilder note = new StringBuilder();
        if (catalog.recipient() != null && catalog.request().includePrices()) {
            note.append(priceBasis(catalog, namedUnits, copy)).append(' ');
        }
        String validity = validityLine(catalog, language, copy);
        if (present(validity)) note.append(validity).append(". ");
        return note.append(copy(copy, "catalog.simple.footer")).append(' ')
                .append(palletBasis(loads.pallet(), language, copy)).append(' ')
                .append(karBasis(loads.kar(), language, copy)).toString();
    }

    /**
     * The compact catalogue's line icons (catalog-assets/icons), by the name the template asks them
     * under: gold for a known figure, the "Soft" grey for an unknown one.
     */
    private Map<String, String> compactIcons() {
        Map<String, String> icons = new LinkedHashMap<>();
        for (String name : List.of("carton", "pallet", "kar", "container20", "container40")) {
            icons.put(name, editorial.image("icons/" + name + ".png"));
            icons.put(name + "Soft", editorial.image("icons/" + name + "-soft.png"));
        }
        return icons;
    }

    private static CompactSection compactSection(
            int number, Category category, List<CompactProduct> products, Language language) {
        return new CompactSection(twoDigits(number), category == null ? null : category.nameIn(language),
                category == null ? null : category.descriptionIn(language), products);
    }

    private String brochureHtml(CatalogExportService.Model catalog, PhotoResolver photos,
                                Set<String> compactSheets, Set<String> tightSheets, Set<String> bareSheets,
                                int overviewRows) {
        CatalogExportService.Request request = catalog.request();
        Language language = catalogLanguage(request.language());
        Map<String, String> copy = catalogCopy(language);
        CatalogExportService.BrochureOptions requestedOptions = request.resolvedBrochure();
        CatalogExportService.BrochureOptions options = new CatalogExportService.BrochureOptions(
                requestedOptions.includeOverview(), requestedOptions.includeCategoryIntros(),
                requestedOptions.includeCustomisation(), requestedOptions.includeOrdering(),
                requestedOptions.includeBackCover(),
                defaultText(requestedOptions.coverTitle(),
                        copy(copy, "catalog.brochure.defaulttitle")),
                defaultText(requestedOptions.coverSubtitle(),
                        copy(copy, "catalog.brochure.defaultsubtitle")));
        List<BrochureFamily> allFamilies = new ArrayList<>();
        List<FamilyRenderData> renderedFamilies = new ArrayList<>();
        Map<String, List<FamilyRenderData>> byChapter = new LinkedHashMap<>();
        Map<String, Category> categoryByChapter = new LinkedHashMap<>();
        Map<String, String> categoryIdentityByChapter = new LinkedHashMap<>();
        CompanyProfile profile = company.get();

        int index = 1;
        int categoryRun = 0;
        String previousCategoryKey = null;
        List<CatalogExportService.FamilyGroup> familyOrder = request.resolvedPreserveProductOrder()
                ? catalog.families() : brochureFamilyOrder(catalog.families());
        String priceHeading = priceHeading(catalog, copy);
        /* The pallet and the kar of THIS export (its own heights and spill, or the standard). */
        CataloguePallet.Loads loads = catalog.loads();
        for (CatalogExportService.FamilyGroup group : familyOrder) {
            FamilyRenderData rendered = brochureFamily(
                    group, language, request, catalog.prices(), loads, priceHeading, photos, copy, index++);
            BrochureFamily family = rendered.family();
            allFamilies.add(family);
            renderedFamilies.add(rendered);
            String key = categoryKey(group.category(), group.content());
            if (!Objects.equals(previousCategoryKey, key)) categoryRun++;
            String chapterKey = request.resolvedPreserveProductOrder() ? "run:" + categoryRun : key;
            byChapter.computeIfAbsent(chapterKey, ignored -> new ArrayList<>()).add(rendered);
            categoryByChapter.putIfAbsent(chapterKey, group.category());
            categoryIdentityByChapter.putIfAbsent(chapterKey, key);
            previousCategoryKey = key;
        }

        /* The book in reading order: cover, overview, then per chapter its
           intro page and the family sheets. Every family learns its page so
           the overview can point at it and the footers can say it. */
        List<List<int[]>> overviewSlots = overviewSlots(
                byChapter.values().stream().map(List::size).toList(), overviewRows);
        int overviewPageCount = overviewSlots.size();
        /* The first page after the cover is 2; the overview pages come before the chapters. */
        int page = 2 + (options.includeOverview() ? overviewPageCount : 0);
        List<BrochureSection> sections = new ArrayList<>();
        List<BrochureFamily> pagedFamilies = new ArrayList<>();
        Set<String> introducedCategories = new LinkedHashSet<>();
        int sectionIndex = 1;
        int familyNumber = 1;
        for (Map.Entry<String, List<FamilyRenderData>> entry : byChapter.entrySet()) {
            Category category = categoryByChapter.get(entry.getKey());
            String name = category != null && present(category.nameIn(language))
                    ? category.nameIn(language) : entry.getValue().getFirst().family().categoryName();
            String description = category == null ? null : category.descriptionIn(language);
            /* The category's own photo opens its chapter; without one, the
               chapter opens with a mosaic of its products. */
            PhotoRef categoryLead = category == null || category.leadPhoto() == null
                    ? null : photos.productRef(category.leadPhoto());
            List<PhotoRef> categoryPhotos = categoryLead != null && photos.usable(categoryLead)
                    ? List.of(categoryLead) : photos.diverseFamilyPhotos(entry.getValue());
            int sectionPage = page;
            boolean showIntroduction = options.includeCategoryIntros()
                    && introducedCategories.add(categoryIdentityByChapter.get(entry.getKey()));
            if (showIntroduction) page++;
            /* One coherent brand palette across every chapter. */
            String tone = "tone-" + ((sectionIndex - 1) % TONE_COUNT + 1);
            List<BrochureFamily> chapter = new ArrayList<>();
            for (FamilyRenderData rendered : entry.getValue()) {
                BrochureFamily placed = rendered.family().placed(twoDigits(familyNumber++), page++, tone);
                chapter.add(bareSheets.contains(placed.anchor()) ? placed.bare()
                        : tightSheets.contains(placed.anchor()) ? placed.tight()
                        : compactSheets.contains(placed.anchor()) ? placed.compact() : placed);
            }
            pagedFamilies.addAll(chapter);
            sections.add(new BrochureSection(twoDigits(sectionIndex++), name, description,
                    entry.getValue().getFirst().family().categoryKey(),
                    showIntroduction ? photos.editorialLayout(categoryPhotos, false)
                            : EditorialLayout.empty(),
                    countLabel(entry.getValue().size(),
                            copy(copy, "catalog.common.selectedfamily.singular"),
                            copy(copy, "catalog.common.selectedfamily.plural")),
                    List.copyOf(chapter), sectionPage, tone));
        }

        List<OverviewPage> overviewPages = overviewPages(overviewSlots, sections);
        int palettePage = options.includeCustomisation() ? page++ : 0;
        if (options.includeCustomisation()) page++;
        if (options.includeOrdering()) page++;
        if (options.includeBackCover()) page++;
        String title = present(request.title())
                ? request.title().trim()
                : copy(copy, "catalog.brochure.intro.eyebrow") + " "
                        + LocalDate.now().getYear();
        String intro = present(request.intro()) ? request.intro().trim() : "";
        boolean namedUnits = catalog.products().stream().anyMatch(PdfCatalogRenderer::namedUnit);

        return brochureTemplate
                .data("title", title)
                .data("intro", intro)
                .data("itemCount", catalog.products().size())
                .data("familyCount", allFamilies.size())
                .data("familyCountLabel", countLabel(allFamilies.size(),
                        copy(copy, "catalog.common.family.singular"),
                        copy(copy, "catalog.common.family.plural")))
                .data("variantCountLabel", countLabel(catalog.products().size(),
                        copy(copy, "catalog.common.variant.singular"),
                        copy(copy, "catalog.common.variant.plural")))
                .data("families", pagedFamilies)
                .data("sections", sections)
                .data("overviewPages", overviewPages)
                .data("lastPage", page - 1)
                .data("palettePage", palettePage)
                .data("options", options)
                .data("includePrices", request.includePrices())
                /* One named unit in the book turns the "per piece" column header and footnote neutral. */
                .data("namedUnits", namedUnits)
                .data("palletBasis", palletBasis(loads.pallet(), language, copy))
                .data("karBasis", karBasis(loads.kar(), language, copy))
                .data("recipientLine", recipientLine(catalog, copy, RECIPIENT_LINE_CHARS))
                .data("validityLine", validityLine(catalog, language, copy))
                .data("priceHeading", priceHeading)
                .data("priceBasis", request.includePrices() ? priceBasis(catalog, namedUnits, copy) : "")
                .data("copy", copy)
                .data("company", profile)
                .data("catalogContacts", staffContacts.catalogContacts())
                .data("logo", editorial.image("logo-gold-print.png"))
                .data("privateLabelMinimum", privateLabelMinimum(language))
                .data("paletteRows", paletteRows(copy))
                .data("paletteImage", options.includeCustomisation() && request.resolvedPhotosPerProduct() > 0
                        ? editorial.image("rose-head-colour-palette-transparent-v1.png") : "")
                .data("customisationImage", options.includeCustomisation() && request.resolvedPhotosPerProduct() > 0
                        ? editorial.image("private-label-editorial-transparent-v1.png") : "")
                .data("orderingImage", options.includeOrdering() && request.resolvedPhotosPerProduct() > 0
                        ? editorial.image("ordering-editorial-transparent-v1.png") : "")
                .data("quoteUrl", "https://" + quotePage(language) + "/")
                .data("quoteLabel", quotePage(language))
                .data("quoteQr", options.includeOrdering()
                        ? editorial.image("quote-qr-" + language.code() + ".png") : "")
                .data("year", LocalDate.now().getYear())
                .data("languageCode", language.code())
                .render();
    }

    /** The localized website quote page, also encoded in the bundled quote-qr-{language}.png. */
    private static String quotePage(Language language) {
        return "enrosed.com/" + (language == Language.EN ? "" : language.code() + "/") + "quote";
    }

    private static List<List<PaletteColour>> paletteRows(Map<String, String> copy) {
        List<List<PaletteColour>> rows = new ArrayList<>();
        for (int row = 0; row < 4; row++) {
            List<PaletteColour> colours = new ArrayList<>();
            for (int column = 0; column < 5; column++) {
                String key = PALETTE_COLOURS.get(row * 5 + column);
                colours.add(new PaletteColour(copy(copy, "catalog.brochure.palette.colour." + key),
                        column * 30, row * 30));
            }
            rows.add(List.copyOf(colours));
        }
        return List.copyOf(rows);
    }

    /** Order actual domes within their chapter before numbering both the overview and detail sheets. */
    static List<CatalogExportService.FamilyGroup> brochureFamilyOrder(
            List<CatalogExportService.FamilyGroup> families) {
        List<CatalogExportService.FamilyGroup> ordered = new ArrayList<>(families);
        Map<String, List<Integer>> chapterSlots = new LinkedHashMap<>();
        for (int index = 0; index < families.size(); index++) {
            CatalogExportService.FamilyGroup group = families.get(index);
            String code = group.category() != null && present(group.category().code())
                    ? group.category().code() : group.content() == null ? null : group.content().categoryKey();
            if ("domes".equalsIgnoreCase(code)) {
                chapterSlots.computeIfAbsent(categoryKey(group.category(), group.content()),
                        ignored -> new ArrayList<>()).add(index);
            }
        }
        for (List<Integer> slots : chapterSlots.values()) {
            List<CatalogExportService.FamilyGroup> chapter = new ArrayList<>(
                    slots.stream().map(families::get).toList());
            chapter.sort((left, right) -> {
                boolean leftDome = isDomeFamily(left);
                boolean rightDome = isDomeFamily(right);
                if (!leftDome || !rightDome) return Boolean.compare(!leftDome, !rightDome);
                return DOME_SIZE_ORDER.compare(domeSize(left), domeSize(right));
            });
            for (int index = 0; index < slots.size(); index++) ordered.set(slots.get(index), chapter.get(index));
        }
        return List.copyOf(ordered);
    }

    private static boolean isDomeFamily(CatalogExportService.FamilyGroup group) {
        if (group.content() != null && domeIdentity(group.content().familyKey())) return true;
        // Newly imported models can have generic family keys. Their source product model
        // names still identify the physical type; translated catalogue titles never do.
        return group.variants().stream().anyMatch(product ->
                domeIdentity(product.familyKey()) || domeIdentity(product.name()));
    }

    private static boolean domeIdentity(String value) {
        if (value == null) return false;
        for (String token : value.toLowerCase(Locale.ROOT).split("[^a-z]+")) {
            if (token.equals("dome") || token.equals("stolp") || token.equals("rozenstolp")) return true;
        }
        return false;
    }

    private record DomeSize(BigDecimal height, BigDecimal diameter) {}

    private static final Comparator<DomeSize> DOME_SIZE_ORDER = Comparator
            .comparing(DomeSize::height, Comparator.nullsLast(BigDecimal::compareTo))
            .thenComparing(DomeSize::diameter, Comparator.nullsLast(BigDecimal::compareTo));

    private static DomeSize domeSize(CatalogExportService.FamilyGroup group) {
        // Product axes are explicit centimetres. Legacy family dimensions may store
        // "12 x 25" as width/depth with no height, so they are not an ordering source.
        // A family with multiple sizes starts at its smallest known selected size.
        return group.variants().stream().map(Product::dimensions).filter(Objects::nonNull)
                .filter(dimensions -> positive(dimensions.heightCm()))
                .map(dimensions -> {
                    BigDecimal width = positive(dimensions.lengthCm()) ? dimensions.lengthCm() : null;
                    BigDecimal depth = positive(dimensions.widthCm()) ? dimensions.widthCm() : null;
                    BigDecimal diameter = width == null ? depth : depth == null ? width : width.max(depth);
                    return new DomeSize(dimensions.heightCm(), diameter);
                })
                .min(DOME_SIZE_ORDER).orElseGet(() -> new DomeSize(null, null));
    }

    /**
     * A family's compact products: its colours in their order (variant order unless the selection's
     * own order is kept), one product for every set of colours that print the same figures.
     */
    private List<CompactProduct> compactProducts(
            CatalogExportService.FamilyGroup group, Language language,
            CatalogExportService.Request request, CatalogExportService.PriceBook prices,
            CataloguePallet.Loads loads,
            PhotoResolver photos, Map<String, String> copy, Set<Long> catalogueFamilyPhotoIds) {
        List<Product> variants = request.resolvedPreserveProductOrder() ? group.variants()
                : group.variants().stream().sorted(Comparator.comparingInt(Product::variantPosition)
                        .thenComparing(Product::id, Comparator.nullsLast(Long::compareTo))).toList();
        Map<List<String>, List<Product>> sets = new LinkedHashMap<>();
        for (Product product : variants) {
            sets.computeIfAbsent(compactFigures(product, language, request, prices, loads, copy),
                    ignored -> new ArrayList<>()).add(product);
        }
        List<CompactProduct> products = new ArrayList<>();
        for (List<Product> colours : sets.values()) {
            products.add(compactProduct(group.content(), colours, language, request, prices, loads, photos, copy,
                    catalogueFamilyPhotoIds));
        }
        return List.copyOf(products);
    }

    /**
     * Everything a compact product prints above its colours, as text: equal lists share one product.
     * The pallet and kar figures are this export's, so a height or spill that gives two colours
     * different counts splits their card, and one that makes them equal again joins them.
     */
    private List<String> compactFigures(Product product, Language language,
                                        CatalogExportService.Request request,
                                        CatalogExportService.PriceBook prices,
                                        CataloguePallet.Loads loads, Map<String, String> copy) {
        List<String> figures = new ArrayList<>();
        figures.add(cartonQuantity(product, language, copy, true));
        figures.add(product.carton() == null ? "" : compactDimensions(product.carton().dimensions()));
        figures.add(palletLabel(product, loads, language, copy, true));
        figures.add(karLabel(product, loads, language, copy, true));
        figures.add(namedCapacity(product, product.carton() == null ? null : product.carton().gpCapacity(), language, copy));
        figures.add(namedCapacity(product, product.carton() == null ? null : product.carton().hcCapacity(), language, copy));
        figures.add(perUnitLabel(product, language, copy));
        if (request.includePrices()) {
            figures.add(defaultText(priceLabel(product, language, prices), ""));
            figures.add(defaultText(displayPriceLabel(product, language, copy, prices), ""));
        }
        return figures.stream().map(value -> value == null ? "" : value).toList();
    }

    private CompactProduct compactProduct(
            CatalogFamilyReader.Family family, List<Product> colours, Language language,
            CatalogExportService.Request request, CatalogExportService.PriceBook prices,
            CataloguePallet.Loads loads,
            PhotoResolver photos, Map<String, String> copy, Set<Long> catalogueFamilyPhotoIds) {
        Product first = colours.getFirst();
        Set<String> sizes = new LinkedHashSet<>();
        for (Product product : colours) {
            if (present(product.variantSize())) sizes.add(product.variantSize().strip());
        }
        boolean sizePerColour = sizes.size() > 1;
        int allowed = request.resolvedPhotosPerProduct(
                family != null && family.id() != null ? family.id() : first.familyId());
        List<CompactColour> printed = colours.stream()
                .map(product -> compactColour(product, sizePerColour, allowed, photos, language,
                        catalogueFamilyPhotoIds))
                .toList();
        int pallet = cartonsPerPallet(first, loads);
        int kar = cartonsPerKar(first, loads);
        return new CompactProduct(
                compactName(family, first, language),
                sizePerColour || sizes.isEmpty() ? "" : sizes.iterator().next(),
                /* " / " between differing values: " · " already separates the parts of that line. */
                distinctJoined(colours, product -> compactDimensions(product.dimensions())).replace(" · ", " / "),
                distinctJoined(colours, Product::hsCode).replace(" · ", " / "),
                cartonQuantity(first, language, copy, true),
                first.carton() == null ? "" : compactDimensions(first.carton().dimensions()),
                loadUnits(first, pallet, language, copy), loadCartons(first, pallet, language, copy),
                loadUnits(first, kar, language, copy), loadCartons(first, kar, language, copy),
                namedCapacity(first, first.carton() == null ? null : first.carton().gpCapacity(), language, copy),
                namedCapacity(first, first.carton() == null ? null : first.carton().hcCapacity(), language, copy),
                request.includePrices()
                        ? defaultText(priceLabel(first, language, prices),
                                copy(copy, "catalog.brochure.overview.priceonrequest"))
                        : null,
                request.includePrices() ? displayPriceLabel(first, language, copy, prices) : null,
                perUnitLabel(first, language, copy),
                allowed > 0 && printed.stream().anyMatch(colour -> present(colour.image())),
                printed,
                request.includePrices() && !present(priceLabel(first, language, prices)));
    }

    /**
     * The family's catalogue name, as the brochure prints it. A product's own name only for a
     * product without a family, or where the family has no name of its own in this language and
     * the product has (a strict PDF asks the product names, never the family's, in this layout).
     */
    private static String compactName(CatalogFamilyReader.Family family, Product first, Language language) {
        LanguageFallback.Resolved<String> own = first.nameResolved(language);
        String fallback = defaultText(own.value(), first.sku());
        if (family == null) return fallback;
        LanguageFallback.Resolved<String> named = family.nameResolved(language);
        if (!present(named.value())) return fallback;
        if (named.sourceLanguage() != language && present(own.value()) && own.sourceLanguage() == language) {
            return own.value();
        }
        return named.value();
    }

    private CompactColour compactColour(Product product, boolean sizePerColour, int allowed,
                                        PhotoResolver photos, Language language,
                                        Set<Long> catalogueFamilyPhotoIds) {
        String colour = product.colourIn(language);
        String label = present(colour) ? colour.strip() : defaultText(product.nameIn(language), product.sku());
        if (sizePerColour && present(product.variantSize())) label += " · " + product.variantSize().strip();
        String image = null;
        if (allowed > 0) {
            /* The colour's first catalogue photo, as the one-photo row before it showed. */
            List<PhotoRef> refs = CataloguePhotoPlan.compactRow(
                            planVariant(product), catalogueFamilyPhotoIds, 1, photos::usablePlan)
                    .stream().map(PdfCatalogRenderer::photoRef).toList();
            if (!refs.isEmpty()) image = photos.compactColour(refs.getFirst());
        }
        return new CompactColour(label, ColourSwatches.orDefault(product.colourHex(), product.colour()),
                product.sku(),
                product.barcodes() == null ? null : product.barcodes().inner(),
                product.barcodes() == null ? null : product.barcodes().outer(),
                image, product.inventoryKnown() && product.stockQuantity() <= 0);
    }

    private FamilyRenderData brochureFamily(
            CatalogExportService.FamilyGroup group, Language language,
            CatalogExportService.Request request, CatalogExportService.PriceBook prices,
            CataloguePallet.Loads loads,
            String priceHeading, PhotoResolver photos, Map<String, String> copy, int index) {
        Product first = group.variants().getFirst();
        CatalogFamilyReader.Family family = group.content();
        String name = family == null ? first.nameIn(language) : family.nameIn(language);
        String summary = family == null ? first.descriptionIn(language) : family.summaryIn(language);
        String description = family == null ? first.descriptionIn(language)
                : family.descriptionIn(language);
        String format = family == null ? null : family.formatIn(language);
        List<String> highlights = family == null ? List.of() : family.highlightsIn(language);
        String categoryKey = group.category() == null
                ? family == null ? "" : defaultText(family.categoryKey(), "")
                : defaultText(group.category().code(), "");
        String categoryName = group.category() == null
                ? copy(copy, "catalog.common.collection")
                : group.category().nameIn(language);

        int allowed = request.resolvedPhotosPerProduct(
                family != null && family.id() != null ? family.id() : first.familyId());
        /* Which photos, and in which order, is decided by the plan the photo overview reads too. */
        CataloguePhotoPlan.FamilySelection selection = CataloguePhotoPlan.family(
                family != null, family == null ? List.of() : planGallery(family.photos()),
                family == null ? null : planGallery(family.catalogueDetailPhoto()),
                family == null ? null : planGallery(family.catalogueOverviewPhoto()),
                group.variants().stream().map(PdfCatalogRenderer::planVariant).toList(),
                allowed, photos::usablePlan);
        List<PhotoRef> imageRefs = selection.detail().stream()
                .map(entry -> photoRef(entry.ref())).toList();
        List<PhotoRef> detailOrder = photos.preferLargeLead(imageRefs);
        PhotoRef manualOverview = photoRef(selection.manualOverview());
        String overviewImage = manualOverview != null ? photos.overview(manualOverview)
                : detailOrder.isEmpty() ? null : photos.overview(detailOrder.getFirst());
        boolean largeDetail = family != null && "LARGE".equals(family.catalogueDetailSize())
                && detailOrder.size() == 1;
        PhotoLayout photoLayout = photos.brochureLayout(detailOrder, largeDetail);

        List<Product> variantOrder = request.resolvedPreserveProductOrder() ? group.variants()
                : group.variants().stream().sorted(Comparator.comparingInt(Product::variantPosition)
                        .thenComparing(Product::id, Comparator.nullsLast(Long::compareTo))).toList();
        List<BrochureVariant> variants = variantOrder.stream()
                .map(product -> new BrochureVariant(
                        product.sku(), product.nameIn(language), product.colourIn(language),
                        product.variantSize(),
                        ColourSwatches.orDefault(product.colourHex(), product.colour()),
                        compactDimensions(product.dimensions()),
                        product.carton() == null ? "" : compactDimensions(product.carton().dimensions()),
                        product.carton() == null ? 0 : product.carton().piecesPerCarton(),
                        defaultText(product.canonicalBarcode(), "-"),
                        request.includePrices() ? priceLabel(product, language, prices) : null,
                        allowed > 0 && group.variants().size() > 1
                                ? photos.variantImage(product, family) : null,
                        capacity20Ft(product, language, copy),
                        request.includePrices() ? displayPriceLabel(product, language, copy, prices) : null,
                        cartonQuantity(product, language, copy, true),
                        perUnitLabel(product, language, copy),
                        palletCapacity(product, loads, language, copy),
                        capacity40Ft(product, language, copy),
                        karCapacity(product, loads, language, copy)))
                .toList();

        String familySize = familyDimension(family, first);
        String packageLine = packageLine(family, group.variants(), language, copy);
        String referencePriceLabel = request.includePrices()
                ? referencePriceLabel(group.variants(), language, copy, prices) : null;
        String number = twoDigits(index);
        boolean capacitiesPerVariant = capacitiesDiffer(variants);
        List<SpecRow> specs = specRows(group.variants(), language, copy,
                request.includePrices() ? prices : null, priceHeading,
                capacitiesPerVariant ? null : product -> palletLabel(product, loads, language, copy, false),
                capacitiesPerVariant ? null : product -> karLabel(product, loads, language, copy, false));
        ensureFamilyPageCapacity(name, summary, description, format, highlights,
                categoryName, familySize, packageLine, referencePriceLabel,
                variants, photoLayout.extras().size(), specs.size());
        BrochureFamily rendered = new BrochureFamily(
                "family-" + number, number, defaultText(name, first.sku()), summary, description, format,
                highlights, categoryKey, categoryName, familySize,
                packageLine, overviewImage, photoLayout, referencePriceLabel,
                compactDetail(summary, description, highlights, variants.size(),
                        photoLayout.extras().size(),
                        variants.stream().anyMatch(variant -> present(variant.image()))),
                variants, specs, 0, rangeFacts(group.variants(), language, copy,
                        product -> palletCapacity(product, loads, language, copy),
                        product -> karCapacity(product, loads, language, copy)), "tone-1", largeDetail,
                request.includePrices() ? familyDisplayPriceLabel(group.variants(), language, copy, prices) : null,
                familyPerUnitLabel(group.variants(), language, copy));
        return new FamilyRenderData(rendered, List.copyOf(detailOrder));
    }

    /** The family's line in the range table, read off its variants. */
    private static RangeFacts rangeFacts(List<Product> variants, Language language, Map<String, String> copy,
                                         java.util.function.Function<Product, String> pallet,
                                         java.util.function.Function<Product, String> kar) {
        Product first = variants.getFirst();
        Map<String, String> words = DocumentText.of(language);
        List<ColourDot> colours = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Product product : variants) {
            String name = product.colourIn(language);
            String hex = ColourSwatches.orDefault(product.colourHex(), product.colour());
            if (!present(name) && !present(hex)) continue;
            String key = (present(hex) ? hex.toLowerCase(Locale.ROOT) : "") + "|" + (present(name) ? name.strip().toLowerCase(Locale.ROOT) : "");
            if (seen.add(key)) colours.add(new ColourDot(present(hex) ? hex : null, present(name) ? name.strip() : ""));
        }
        String packaging = sharedOrFirst(variants, product -> {
            if (product.packaging() == null || !product.packaging().isPresent()) return "";
            String kind = words.getOrDefault(product.packaging().kind() == be.enrosed.catalog.domain.PackagingKind.DISPLAY
                    ? "displayPackaging" : "giftPackaging", product.packaging().kind().dutchLabel());
            Integer per = product.packaging().piecesPerUnit();
            return per != null && per > 1 ? kind + " · " + unitsText(product, per, language, copy) : kind;
        });
        String cartonPieces = sharedOrFirst(variants, product -> {
            if (product.carton() == null) return "";
            String count = product.carton().piecesPerCarton() > 0
                    ? cartonQuantity(product, language, copy, true) : "";
            String weight = positive(product.carton().weightKg()) ? DocumentFormat.kg(product.carton().weightKg()) : "";
            return count.isEmpty() ? weight : weight.isEmpty() ? count : count + " · " + weight;
        });
        return new RangeFacts(
                skuLabel(variants), List.copyOf(colours),
                distinctJoined(variants, product -> product.colourIn(language)),
                distinctJoined(variants, Product::variantSize),
                sharedOrFirst(variants, product -> compactDimensions(product.dimensions())),
                packaging,
                sharedOrFirst(variants, product -> product.carton() == null ? "" : compactDimensions(product.carton().dimensions())),
                cartonPieces,
                sharedOrFirst(variants, product -> product.carton() == null || !positive(product.carton().cbm())
                        ? "" : DocumentFormat.cbm(product.carton().cbm())),
                /* Pallet, 20ft and 40ft always go together; an unknown figure says "-". */
                sharedOrFirst(variants, product -> capacity40Ft(product, language, copy)),
                variants.size() == 1 ? defaultText(first.canonicalBarcode(), "") : "",
                sharedOrFirst(variants, product -> capacity20Ft(product, language, copy)),
                sharedOrFirst(variants, pallet),
                sharedOrFirst(variants, kar));
    }

    /** One SKU, two SKUs, or the first and the last with a dash: enough to find the family in a price list. */
    private static String skuLabel(List<Product> variants) {
        List<String> skus = variants.stream().map(Product::sku).filter(PdfCatalogRenderer::present)
                .map(String::strip).distinct().toList();
        if (skus.isEmpty()) return "";
        if (skus.size() <= 2) return String.join(" · ", skus);
        return skus.getFirst() + " – " + skus.getLast();
    }

    /** The value every variant shares; when they differ, the first two with a hint that there is more. */
    private static String sharedOrFirst(List<Product> variants, java.util.function.Function<Product, String> value) {
        Set<String> values = new LinkedHashSet<>();
        for (Product product : variants) {
            String text = value.apply(product);
            if (present(text)) values.add(text.strip());
        }
        if (values.isEmpty()) return "";
        List<String> list = new ArrayList<>(values);
        if (list.size() == 1) return list.getFirst();
        return list.get(0) + " / " + list.get(1) + (list.size() > 2 ? " …" : "");
    }

    /**
     * Where each line of the range table lands: a chapter heading followed
     * by its families, at most {@code rowsPerPageLimit} lines a page, and a
     * heading never stranded at the foot of a page. Each slot is
     * {chapter index, family index} with -1 for the heading itself.
     */
    static List<List<int[]>> overviewSlots(List<Integer> chapterSizes) {
        return overviewSlots(chapterSizes, OVERVIEW_ROWS_PER_PAGE);
    }

    static List<List<int[]>> overviewSlots(List<Integer> chapterSizes, int rowsPerPageLimit) {
        int totalRows = chapterSizes.stream().filter(size -> size > 0).mapToInt(size -> size + 1).sum();
        int pageCount = Math.max(1, (totalRows + rowsPerPageLimit - 1) / rowsPerPageLimit);
        /* Share spare space between pages instead of leaving one orphaned family on the last. */
        int rowsPerPage = Math.max(2, (totalRows + pageCount - 1) / pageCount);
        List<List<int[]>> pages = new ArrayList<>();
        List<int[]> current = new ArrayList<>();
        for (int chapter = 0; chapter < chapterSizes.size(); chapter++) {
            int size = chapterSizes.get(chapter);
            if (size <= 0) continue;
            if (current.size() >= rowsPerPage - 1) {
                pages.add(List.copyOf(current));
                current = new ArrayList<>();
            }
            current.add(new int[] {chapter, -1});
            for (int family = 0; family < size; family++) {
                if (current.size() >= rowsPerPage) {
                    pages.add(List.copyOf(current));
                    current = new ArrayList<>();
                }
                current.add(new int[] {chapter, family});
            }
        }
        if (!current.isEmpty()) pages.add(List.copyOf(current));
        return List.copyOf(pages);
    }

    private static List<OverviewPage> overviewPages(List<List<int[]>> slots, List<BrochureSection> sections) {
        List<OverviewPage> pages = new ArrayList<>();
        for (int index = 0; index < slots.size(); index++) {
            List<OverviewRow> rows = new ArrayList<>();
            for (int[] slot : slots.get(index)) {
                BrochureSection section = sections.get(slot[0]);
                rows.add(slot[1] < 0 ? OverviewRow.group(section)
                        : OverviewRow.family(section.families().get(slot[1])));
            }
            pages.add(new OverviewPage(index + 1, slots.size(), List.copyOf(rows)));
        }
        return List.copyOf(pages);
    }

    private static boolean compactDetail(
            String summary, String description, List<String> highlights,
            int variantCount, int galleryCount, boolean hasVariantPhotos) {
        int copyLength = textLength(summary) + textLength(description)
                + highlights.stream().mapToInt(PdfCatalogRenderer::textLength).sum();
        // The colour strip takes a further 31 mm. Reserve that space even when
        // a shorter translation would otherwise select the spacious layout.
        return variantCount >= 4 || galleryCount > 0 || copyLength > 520
                || (hasVariantPhotos && (variantCount >= 3 || copyLength > 350));
    }

    /** Prevents a fixed print sheet from silently clipping extreme dashboard content. */
    private static void ensureFamilyPageCapacity(
            String name, String summary, String description, String format,
            List<String> highlights, String categoryName, String familySize,
            String packageLine, String referencePriceLabel,
            List<BrochureVariant> variants, int galleryCount, int specCount) {
        /* Shared pallet, 20ft and 40ft figures print once, as specification rows already counted above. */
        boolean capacitiesPerVariant = capacitiesDiffer(variants);
        int capacityUse = capacityText(name, 80)
                + specCount * 45
                + textLength(summary)
                + textLength(description)
                + capacityText(format, 120)
                + highlights.stream().mapToInt(PdfCatalogRenderer::textLength).sum()
                + capacityText(categoryName, 48)
                + capacityText(familySize, 48)
                + capacityText(packageLine, 80)
                + capacityText(referencePriceLabel, 24)
                + variants.size() * 150
                + variants.stream().mapToInt(variant -> variantCapacityUse(variant, capacitiesPerVariant)).sum()
                + galleryCount * 180;
        LOG.debugf("Catalogusfiche '%s': tekstbudget %d van %d", defaultText(name, "product"),
                (Object) capacityUse, (Object) FAMILY_PAGE_CAPACITY);
        if (capacityUse <= FAMILY_PAGE_CAPACITY) return;
        throw new BusinessRuleException("Cataloguspagina voor '" + defaultText(name, "product")
                + "' bevat te veel tekst, varianten of beelden voor één vaste A4-pagina. "
                + "Verkort de teksten of uitzonderlijk lange productvelden, of maak een "
                + "kleinere productselectie.");
    }

    private static void ensureFamilyPageCapacity(
            String name, String summary, String description, String format,
            List<String> highlights, String categoryName, String familySize,
            String packageLine, String referencePriceLabel,
            List<BrochureVariant> variants, int galleryCount) {
        ensureFamilyPageCapacity(name, summary, description, format, highlights, categoryName,
                familySize, packageLine, referencePriceLabel, variants, galleryCount, 0);
    }

    /**
     * The facts a buyer needs before ordering, at family level. Only values
     * shared by every variant are listed; anything that differs lives in the
     * variant table below. A single variant carries its item number, EAN and
     * price here because a one-row table would only repeat them.
     */
    private static List<SpecRow> specRows(
            List<Product> variants, Language language, Map<String, String> copy,
            /** Null without prices. */
            CatalogExportService.PriceBook prices, String priceHeading,
            /** Null when the variants differ in pallet, kar, 20ft or 40ft: the variant table then carries all four. */
            java.util.function.Function<Product, String> pallet,
            /** The kar figure, null exactly when {@code pallet} is. */
            java.util.function.Function<Product, String> kar) {
        List<SpecRow> rows = new ArrayList<>();
        Product first = variants.getFirst();
        boolean single = variants.size() == 1;
        Map<String, String> words = DocumentText.of(language);
        if (single && present(first.sku())) rows.add(new SpecRow(copy(copy, "catalog.spec.itemnumber"), first.sku()));

        addSpec(rows, copy(copy, "catalog.spec.productsize"), variants,
                product -> dimensionLabel(product.dimensions()));
        addSpec(rows, copy(copy, "catalog.spec.weight"), variants,
                product -> product.dimensions() == null || !positive(product.dimensions().weightKg())
                        ? "" : DocumentFormat.kg(product.dimensions().weightKg()));
        addSpec(rows, copy(copy, "catalog.spec.packaging"), variants, product -> {
            if (product.packaging() == null || !product.packaging().isPresent()) return "";
            String kind = words.getOrDefault(product.packaging().kind() == be.enrosed.catalog.domain.PackagingKind.DISPLAY
                    ? "displayPackaging" : "giftPackaging", product.packaging().kind().dutchLabel());
            String size = compactDimensions(product.packaging().dimensions());
            return size.isEmpty() ? kind : kind + " · " + size;
        });
        addSpec(rows, copy(copy, "catalog.spec.outercarton"), variants,
                product -> product.carton() == null ? "" : dimensionLabel(product.carton().dimensions()));
        /* Once a value carries its own unit ("40 bowls", "5 displays"), the label stops saying "pieces". */
        boolean ownWords = variants.stream().anyMatch(PdfCatalogRenderer::countsInOwnWords);
        addSpec(rows, copy(copy, ownWords
                ? "catalog.spec.unitspercarton" : "catalog.spec.piecespercarton"), variants,
                product -> product.carton() == null || product.carton().piecesPerCarton() <= 0
                        ? "" : cartonQuantity(product, language, copy, false));
        addSpec(rows, copy(copy, "catalog.spec.cartonweight"), variants,
                product -> product.carton() == null || !positive(product.carton().weightKg())
                        ? "" : DocumentFormat.kg(product.carton().weightKg()));
        addSpec(rows, copy(copy, "catalog.spec.cartonvolume"), variants,
                product -> product.carton() == null || !positive(product.carton().cbm())
                        ? "" : DocumentFormat.cbm(product.carton().cbm()));
        // Resolve each variant separately: a manual count or its own calculated
        // capacity. A real unknown must not inherit another variant's value.
        // Pallet, 20ft and 40ft always stand together, in that order; "-" when unknown.
        if (pallet != null) {
            addSpec(rows, copy(copy, ownWords
                    ? "catalog.spec.capacitypallet" : "catalog.spec.pallet"), variants, pallet);
            if (kar != null) {
                addSpec(rows, copy(copy, ownWords
                        ? "catalog.spec.capacitykar" : "catalog.spec.kar"), variants, kar);
            }
            addSpec(rows, copy(copy, ownWords
                    ? "catalog.spec.capacity20ft" : "catalog.spec.container20ft"), variants,
                    product -> capacity20Ft(product, language, copy));
            addSpec(rows, copy(copy, ownWords
                    ? "catalog.spec.capacity40ft" : "catalog.spec.container"), variants,
                    product -> capacity40Ft(product, language, copy));
        }
        addSpec(rows, copy(copy, "catalog.spec.hscode"), variants,
                product -> defaultText(product.hsCode(), ""));
        if (!single) {
            String colours = distinctJoined(variants, product -> product.colourIn(language));
            if (present(colours)) rows.add(new SpecRow(copy(copy, "catalog.spec.colours"), colours));
            String sizes = distinctJoined(variants, Product::variantSize);
            if (present(sizes)) rows.add(new SpecRow(copy(copy, "catalog.spec.sizes"), sizes));
        } else {
            if (present(first.canonicalBarcode())) rows.add(new SpecRow("EAN", first.canonicalBarcode()));
            if (prices != null) {
                String price = priceLabel(first, language, prices);
                String display = displayPriceLabel(first, language, copy, prices);
                boolean displayPrice = present(display);
                String per = perUnitLabel(first, language, copy);
                if (present(display) && present(price)
                        && !price.equals(copy(copy, "catalog.brochure.overview.priceonrequest"))) {
                    price = display + " · " + price + " " + per;
                } else if (present(display)) {
                    price = display;
                }
                rows.add(new SpecRow(priceHeading,
                        present(price) ? displayPrice ? price : price + " " + per
                                : copy(copy, "catalog.brochure.overview.priceonrequest")));
            }
        }
        return List.copyOf(rows);
    }

    private static String capacity20Ft(Product product, Language language, Map<String, String> copy) {
        Integer capacity = product.carton() == null ? null : product.carton().gpCapacity();
        return capacity == null ? "-" : capacityQuantity(product, capacity, language, copy);
    }

    /** Units in one 40' HC: the hand count, else full cartons by volume; "-" when unknown. */
    private static String capacity40Ft(Product product, Language language, Map<String, String> copy) {
        Integer capacity = product.carton() == null ? null : product.carton().hcCapacity();
        return capacity == null || capacity <= 0 ? "-" : capacityQuantity(product, capacity, language, copy);
    }

    /**
     * Whole omdozen on one pallet as Palletberekening stacks them, at this export's height and spill;
     * 0 when the carton size is incomplete.
     */
    private static int cartonsPerPallet(Product product, CataloguePallet.Loads loads) {
        return product.carton() == null ? 0 : loads.cartonsPerPallet(product.carton());
    }

    /** Units on one pallet, worded like the container figures: "864", "96 displays", "480 bowls". */
    private static String palletCapacity(Product product, CataloguePallet.Loads loads, Language language,
                                         Map<String, String> copy) {
        int cartons = cartonsPerPallet(product, loads);
        return cartons <= 0 ? "-"
                : capacityQuantity(product, (long) cartons * product.carton().piecesPerCarton(), language, copy);
    }

    /**
     * The pallet figure with the omdozen it takes, where there is room for them: "864 (72 omdozen)"
     * in the specification list, "864 st. (72 omdozen)" with {@code unitWord} in the compact catalogue.
     */
    private static String palletLabel(Product product, CataloguePallet.Loads loads, Language language,
                                      Map<String, String> copy, boolean unitWord) {
        return loadLabel(product, cartonsPerPallet(product, loads), language, copy, unitWord);
    }

    /** Whole omdozen on one Deense kar, stacked as on a pallet; 0 when the carton size is incomplete. */
    private static int cartonsPerKar(Product product, CataloguePallet.Loads loads) {
        return product.carton() == null ? 0 : loads.cartonsPerKar(product.carton());
    }

    /** Units on one Deense kar, worded like the pallet's: "480", "96 displays", "1.120 bowls". */
    private static String karCapacity(Product product, CataloguePallet.Loads loads, Language language,
                                      Map<String, String> copy) {
        int cartons = cartonsPerKar(product, loads);
        return cartons <= 0 ? "-"
                : capacityQuantity(product, (long) cartons * product.carton().piecesPerCarton(), language, copy);
    }

    /** The kar figure with its omdozen, exactly as {@link #palletLabel} words the pallet's. */
    private static String karLabel(Product product, CataloguePallet.Loads loads, Language language,
                                   Map<String, String> copy, boolean unitWord) {
        return loadLabel(product, cartonsPerKar(product, loads), language, copy, unitWord);
    }

    /** "864 (72 omdozen)" for a pallet or a kar of this many whole omdozen; "-" when none fit. */
    private static String loadLabel(Product product, int cartons, Language language,
                                    Map<String, String> copy, boolean unitWord) {
        if (cartons <= 0) return "-";
        long units = (long) cartons * product.carton().piecesPerCarton();
        return copy(copy, "catalog.quantity.palletcartons")
                .replace("{units}", unitWord ? namedCapacity(product, units, language, copy)
                        : capacityQuantity(product, units, language, copy))
                .replace("{cartons}", integer(cartons, language));
    }

    /** The units on a load of whole omdozen, always naming the unit: "3.360 bowls"; "-" when none fit. */
    private static String loadUnits(Product product, int cartons, Language language, Map<String, String> copy) {
        if (cartons <= 0 || product.carton() == null || product.carton().piecesPerCarton() <= 0) return "-";
        return namedCapacity(product, (long) cartons * product.carton().piecesPerCarton(), language, copy);
    }

    /** "(84 omdozen)": the pallet label's own words for the omdozen; empty when none fit. */
    private static String loadCartons(Product product, int cartons, Language language, Map<String, String> copy) {
        if ("-".equals(loadUnits(product, cartons, language, copy))) return "";
        return copy(copy, "catalog.quantity.palletcartons").replace("{units}", "")
                .replace("{cartons}", integer(cartons, language)).strip();
    }

    /** A capacity that always names its unit ("9.600 st.", "96 displays", "480 bowls"); "-" when unknown. */
    private static String namedCapacity(Product product, Integer quantity, Language language,
                                        Map<String, String> copy) {
        return quantity == null || quantity <= 0 ? "-" : namedCapacity(product, quantity.longValue(), language, copy);
    }

    private static String namedCapacity(Product product, long quantity, Language language,
                                        Map<String, String> copy) {
        return product.packaging().soldAsDisplay() ? capacityQuantity(product, quantity, language, copy)
                : unitsText(product, quantity, language, copy);
    }

    /**
     * What the per-pallet figures assume, once per document: footprint, loaded height, weight. With
     * a spill the sentence of its own key names it ("omdozen tot 2 cm over de rand"); without one
     * (a PDF made at spill 0) the older sentence prints, word for word what it always printed.
     */
    private static String palletBasis(CataloguePallet.Basis basis, Language language, Map<String, String> copy) {
        return basisText(copy(copy, basis.spills()
                ? "catalog.common.palletbasisspill" : "catalog.common.palletbasis"), basis, language);
    }

    /**
     * What the per-kar figures assume, once per document: the kar's floor, loaded height, weight.
     * With a spill: "omdozen tot 2 cm over de lange zijden", the only sides a kar's load may pass.
     */
    private static String karBasis(CataloguePallet.Basis basis, Language language, Map<String, String> copy) {
        return basisText(copy(copy, basis.spills()
                ? "catalog.common.karbasisspill" : "catalog.common.karbasis"), basis, language);
    }

    /** The size is the nominal floor (120 × 80, 127 × 54,5): the spill is named, never added to it. */
    private static String basisText(String sentence, CataloguePallet.Basis basis, Language language) {
        return sentence
                .replace("{size}", measure(basis.widthCm(), language) + " × " + measure(basis.depthCm(), language))
                .replace("{spill}", measure(basis.spillCm(), language))
                .replace("{height}", measure(basis.maxHeightCm(), language))
                .replace("{weight}", measure(basis.maxWeightKg(), language));
    }

    /** "120", "14,4": a pallet measure in the document's own number format. */
    private static String measure(BigDecimal value, Language language) {
        if (value == null) return "-";
        java.text.NumberFormat format = java.text.NumberFormat.getNumberInstance(language.locale());
        format.setMaximumFractionDigits(1);
        return format.format(value);
    }

    /** Quantities remain stored commercial units; the label makes displays distinct from inner pieces. */
    private static String capacityQuantity(Product product, long quantity, Language language,
                                           Map<String, String> copy) {
        String count = integer(quantity, language);
        if (product.packaging().soldAsDisplay()) {
            return copy(copy, "catalog.quantity.displays").replace("{count}", count);
        }
        return namedUnit(product) ? unitsText(product, quantity, language, copy) : count;
    }

    private static String cartonQuantity(Product product, Language language,
                                          Map<String, String> copy, boolean pieceSuffix) {
        int quantity = product.carton() == null ? 0 : product.carton().piecesPerCarton();
        if (!product.packaging().soldAsDisplay()) {
            /* A bare "40" would read as pieces; a named unit always says what it counts. */
            if (namedUnit(product)) return unitsText(product, quantity, language, copy);
            return integer(quantity, language) + (pieceSuffix ? " " + copy(copy, "catalog.common.pieces") : "");
        }
        Integer perDisplay = product.packaging().piecesPerUnit();
        if (perDisplay == null || perDisplay <= 1) return capacityQuantity(product, quantity, language, copy);
        if (namedUnit(product)) {
            return copy(copy, "catalog.quantity.displayunits")
                    .replace("{count}", integer(quantity, language))
                    .replace("{units}", unitsText(product, (long) quantity * perDisplay, language, copy));
        }
        return copy(copy, "catalog.quantity.displaycontents")
                .replace("{count}", integer(quantity, language))
                .replace("{pieces}", integer((long) quantity * perDisplay, language));
    }

    /** Anything but "stuk": the catalogue then names the unit next to every count. */
    private static boolean namedUnit(Product product) {
        return !UnitNames.DEFAULT.equals(product.packaging().unitKey());
    }

    /** Values that carry their own unit word: displays, or a named unit such as bowls. */
    private static boolean countsInOwnWords(Product product) {
        return product.packaging().soldAsDisplay() || namedUnit(product);
    }

    /** "40 st." in the catalogue's own editable wording, or "40 bowls" for a named unit. */
    private static String unitsText(Product product, long count, Language language, Map<String, String> copy) {
        return namedUnit(product) ? UnitNames.shortCount(product.packaging().unitKey(), count, language)
                : integer(count, language) + " " + copy(copy, "catalog.common.pieces");
    }

    /** "per bowl"; a plain piece keeps the catalogue's own editable "per stuk". */
    private static String perUnitLabel(Product product, Language language, Map<String, String> copy) {
        return namedUnit(product) ? UnitNames.per(product.packaging().unitKey(), language)
                : copy(copy, "catalog.simple.perpiece");
    }

    /** A family names the unit of its price only when every selected variant shares it. */
    private static String familyPerUnitLabel(List<Product> variants, Language language,
                                             Map<String, String> copy) {
        return sharedUnit(variants) == null ? null : perUnitLabel(variants.getFirst(), language, copy);
    }

    private static String sharedUnit(List<Product> variants) {
        Set<String> units = variants.stream().map(product -> product.packaging().unitKey())
                .collect(java.util.stream.Collectors.toSet());
        return units.size() == 1 ? units.iterator().next() : null;
    }

    /** Adds the value every variant shares; a differing or blank value is left to the table. */
    private static void addSpec(List<SpecRow> rows, String label, List<Product> variants,
                                java.util.function.Function<Product, String> value) {
        Set<String> values = new LinkedHashSet<>();
        for (Product product : variants) {
            String text = value.apply(product);
            values.add(text == null ? "" : text.strip());
        }
        values.remove("");
        if (values.size() == 1) rows.add(new SpecRow(label, values.iterator().next()));
    }

    private static String distinctJoined(List<Product> variants,
                                         java.util.function.Function<Product, String> value) {
        Set<String> values = new LinkedHashSet<>();
        for (Product product : variants) {
            String text = value.apply(product);
            if (present(text)) values.add(text.strip());
        }
        return String.join(" · ", values);
    }

    private static String integer(long value, Language language) {
        return java.text.NumberFormat.getIntegerInstance(language.locale()).format(value);
    }

    /** "11 × 11 × 25 cm" for a table whose header already names the axis order. */
    private static String compactDimensions(Dimensions dimensions) {
        String label = dimensionLabel(dimensions);
        int colon = label.indexOf(": ");
        return colon < 0 ? label : label.substring(colon + 2);
    }

    /** {@code capacitiesPerVariant}: the variant table carries pallet, 20ft and 40ft on a line under each row. */
    private static int variantCapacityUse(BrochureVariant variant, boolean capacitiesPerVariant) {
        return capacityText(variant.sku(), 24)
                + capacityText(variant.name(), 80)
                + capacityText(variant.colour(), 32)
                + capacityText(variant.size(), 24)
                + capacityText(variant.productSize(), 40)
                + capacityText(variant.cartonSize(), 48)
                + (capacitiesPerVariant ? capacityText(variant.palletCapacity(), 14)
                        + capacityText(variant.karCapacity(), 14)
                        + capacityText(variant.gpCapacity(), 14)
                        + capacityText(variant.hcCapacity(), 14) : 0)
                + capacityText(variant.ean(), 24)
                + capacityText(variant.priceLabel(), 24)
                + capacityText(variant.displayPriceLabel(), 48);
    }

    /** Narrow table cells consume extra vertical space once their comfortable line length is exceeded. */
    private static int capacityText(String value, int comfortableLength) {
        int length = textLength(value);
        return length + Math.max(0, length - comfortableLength) * 5;
    }

    private static int textLength(String value) {
        return value == null ? 0 : value.strip().length();
    }

    private static String familyDimension(CatalogFamilyReader.Family family, Product first) {
        if (family != null) {
            CatalogFamilyReader.Dimensions size = family.dimensions();
            // A null shared size means incomplete or different ERP variant dimensions.
            return size == null ? "" : axisLabel(size.width(), size.depth(), size.height(), size.unit());
        }
        return dimensionLabel(first.dimensions());
    }

    private static String packageLine(
            CatalogFamilyReader.Family family, List<Product> variants,
            Language language, Map<String, String> copy) {
        if (family == null || family.packages().isEmpty()) return "";
        Set<Long> selected = variants.stream().map(Product::id).filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toSet());
        CatalogFamilyReader.PackageInfo item = family.packages().stream()
                .filter(candidate -> candidate.productId() == null
                        || selected.contains(candidate.productId()))
                .sorted(Comparator
                        .comparing((CatalogFamilyReader.PackageInfo candidate) ->
                                !Boolean.TRUE.equals(candidate.operational()))
                        .thenComparingInt(CatalogFamilyReader.PackageInfo::position))
                .findFirst().orElse(null);
        if (item == null) return "";
        StringBuilder line = new StringBuilder();
        if (positive(item.width()) || positive(item.depth()) || positive(item.height())) {
            line.append(axisLabel(item.width(), item.depth(), item.height(), item.dimensionUnit()));
        }
        if (item.piecesPerPackage() != null && item.piecesPerPackage() > 0) {
            if (!line.isEmpty()) line.append(" · ");
            String unit = sharedUnit(variants);
            if (unit != null && !UnitNames.DEFAULT.equals(unit)) {
                line.append(UnitNames.shortCount(unit, item.piecesPerPackage(), language));
            } else {
                line.append(item.piecesPerPackage()).append(' ')
                        .append(copy(copy, "catalog.common.pieces"));
            }
        }
        return line.toString();
    }

    private static String axisLabel(BigDecimal width, BigDecimal depth, BigDecimal height,
                                    String unit) {
        return "B × D × H: " + decimal(width) + " × " + decimal(depth) + " × "
                + decimal(height) + " " + defaultText(unit, "cm");
    }

    private static String dimensionLabel(Dimensions dimensions) {
        return dimensions == null ? "" : dimensions.label();
    }

    private static String decimal(BigDecimal value) {
        return value == null || value.signum() <= 0 ? "-"
                : value.stripTrailingZeros().toPlainString();
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    /** Stored commercial price stays untouched; display sales only change its presentation here. */
    private record CatalogPrices(BigDecimal piece, BigDecimal display, Integer pieces,
                                 boolean approximatePiece) {}

    /** {@code amount} is what the price book prints: one-off, the customer's, the catalogue's, or null. */
    private static CatalogPrices catalogPrices(Product product, BigDecimal amount) {
        if (!positive(amount)) return new CatalogPrices(null, null, null, false);
        var packaging = product.packaging();
        Integer pieces = packaging == null ? null : packaging.piecesPerUnit();
        boolean confirmedDisplay = packaging != null
                && packaging.kind() == be.enrosed.catalog.domain.PackagingKind.DISPLAY
                && pieces != null && pieces > 1;
        if (!confirmedDisplay) {
            // A display-based amount without confirmed contents cannot become a claimed piece price.
            return new CatalogPrices(packaging != null && packaging.soldAsDisplay() ? null : amount,
                    null, null, false);
        }
        BigDecimal quantity = BigDecimal.valueOf(pieces);
        if (packaging.soldAsDisplay()) {
            /* A piece price worked out from a display price is rounded up to the cent, like every
               price the ERP works out itself; "≈" says it is not exactly the display price split. */
            BigDecimal piece = amount.divide(quantity, 2, java.math.RoundingMode.CEILING);
            return new CatalogPrices(piece, amount, pieces,
                    piece.multiply(quantity).compareTo(amount) != 0);
        }
        return new CatalogPrices(amount, amount.multiply(quantity), pieces, false);
    }

    private static String priceLabel(Product product, Language language, CatalogExportService.PriceBook book) {
        CatalogPrices prices = catalogPrices(product, book.printed(product));
        return prices.piece() == null ? null
                : (prices.approximatePiece() ? "≈ " : "") + formatPrice(prices.piece(), language);
    }

    private static String displayPriceLabel(Product product, Language language, Map<String, String> copy,
                                            CatalogExportService.PriceBook book) {
        CatalogPrices prices = catalogPrices(product, book.printed(product));
        return prices.display() == null ? null : displayPriceLabel(product,
                prices.pieces(), formatPrice(prices.display(), language), language, copy);
    }

    private static String displayPriceLabel(Product unitSource, int pieces, String amount, Language language,
                                           Map<String, String> copy) {
        if (namedUnit(unitSource)) {
            return copy(copy, "catalog.price.settotalunits")
                    .replace("{units}", unitsText(unitSource, pieces, language, copy)).replace("{price}", amount);
        }
        return copy(copy, "catalog.price.displaytotal")
                .replace("{pieces}", integer(pieces, language)).replace("{price}", amount);
    }

    /** A family total is meaningful only when all selected variants share confirmed display contents. */
    private static String familyDisplayPriceLabel(List<Product> variants, Language language,
                                                  Map<String, String> copy, CatalogExportService.PriceBook book) {
        List<CatalogPrices> prices = variants.stream()
                .map(product -> catalogPrices(product, book.printed(product))).toList();
        if (prices.isEmpty() || prices.stream().anyMatch(price -> price.display() == null)) return null;
        Integer pieces = prices.getFirst().pieces();
        if (prices.stream().anyMatch(price -> !Objects.equals(pieces, price.pieces()))) return null;
        if (sharedUnit(variants) == null) return null;
        List<BigDecimal> amounts = prices.stream().map(CatalogPrices::display).distinct().sorted().toList();
        String amount = formatPrice(amounts.getFirst(), language);
        if (amounts.size() > 1) amount += " - " + formatPrice(amounts.getLast(), language);
        return displayPriceLabel(variants.getFirst(), pieces, amount, language, copy);
    }

    private String referencePriceLabel(
            List<Product> variants, Language language, Map<String, String> copy,
            CatalogExportService.PriceBook book) {
        List<CatalogPrices> resolved = variants.stream()
                .map(product -> catalogPrices(product, book.printed(product))).toList();
        List<BigDecimal> prices = resolved.stream().map(CatalogPrices::piece)
                .filter(Objects::nonNull)
                .map(value -> value.setScale(2, java.math.RoundingMode.HALF_UP))
                .distinct().sorted().toList();
        if (prices.isEmpty()) return copy(copy, "catalog.brochure.overview.priceonrequest");
        String approximation = resolved.stream().anyMatch(CatalogPrices::approximatePiece) ? "≈ " : "";
        String minimum = approximation + formatPrice(prices.getFirst(), language);
        long pricedVariants = resolved.stream().map(CatalogPrices::piece).filter(Objects::nonNull).count();
        if (pricedVariants == variants.size()) {
            return prices.size() == 1 ? minimum
                    : minimum + " - " + formatPrice(prices.getLast(), language);
        }
        return copy(copy, "catalog.brochure.overview.from") + " " + minimum + " · "
                + copy(copy, "catalog.brochure.overview.priceonrequest");
    }

    /** "Prijslijst voor Bloemen Janssens" with prices, "Samengesteld voor …" without; "" when anonymous. */
    private static String recipientLine(CatalogExportService.Model catalog, Map<String, String> copy, int chars) {
        if (catalog.recipient() == null) return "";
        return copy(copy, catalog.request().includePrices() ? "catalog.pricelist.for" : "catalog.recipient.for")
                .replace("{customer}", clamp(catalog.recipient().name(), chars));
    }

    /** "Geldig tot 31/12/2026" for a priced PDF with a validity date; "" otherwise. */
    private static String validityLine(CatalogExportService.Model catalog, Language language,
                                       Map<String, String> copy) {
        LocalDate until = catalog.request().pricesValidUntil();
        if (!catalog.request().includePrices() || until == null) return "";
        return copy(copy, "catalog.pricelist.validuntil").replace("{date}", DocumentText.date(until, language));
    }

    /** "Uw prijs" on a price list for a recipient, "Referentieprijs" otherwise. */
    private static String priceHeading(CatalogExportService.Model catalog, Map<String, String> copy) {
        return copy(copy, catalog.recipient() != null && catalog.request().includePrices()
                ? "catalog.pricelist.yourprice" : "catalog.brochure.overview.referenceprice");
    }

    /** The VAT and unit basis of the printed prices, naming the recipient when there is one. */
    private static String priceBasis(CatalogExportService.Model catalog, boolean namedUnits,
                                     Map<String, String> copy) {
        if (catalog.recipient() == null) {
            return copy(copy, namedUnits ? "catalog.brochure.overview.pricebasisunits"
                    : "catalog.brochure.overview.pricebasis");
        }
        return copy(copy, namedUnits ? "catalog.pricelist.basisunits" : "catalog.pricelist.basis")
                .replace("{customer}", clamp(catalog.recipient().name(), RECIPIENT_LINE_CHARS));
    }

    /** A name as typed, cut at a word with "…" past {@code chars}, so it never runs into fixed print areas. */
    static String clamp(String value, int chars) {
        String text = value == null ? "" : value.strip().replaceAll("\\s+", " ");
        if (text.length() <= chars) return text;
        int cut = text.lastIndexOf(' ', chars - 1);
        return text.substring(0, cut > chars / 2 ? cut : chars - 1).strip() + "…";
    }

    /** Confirmed trade policy; also shown when the catalogue omits individual prices. */
    private static String privateLabelMinimum(Language language) {
        java.text.NumberFormat format = java.text.NumberFormat.getCurrencyInstance(language.locale());
        format.setCurrency(java.util.Currency.getInstance("EUR"));
        format.setMaximumFractionDigits(0);
        format.setMinimumFractionDigits(0);
        String amount = format.format(10_000);
        return switch (language) {
            case NL -> "Private label is mogelijk vanaf een orderwaarde van " + amount + ".";
            case EN -> "Private label is available from a minimum order value of " + amount + ".";
            case FR -> "La marque privée est possible à partir d’une commande de " + amount + ".";
            case DE -> "Private Label ist ab einem Mindestbestellwert von " + amount + " möglich.";
            case ES -> "La marca propia está disponible a partir de un pedido mínimo de " + amount + ".";
            case PL -> "Marka własna jest dostępna od minimalnej wartości zamówienia " + amount + ".";
            case PT -> "A marca própria está disponível a partir de uma encomenda mínima de " + amount + ".";
            case TR -> "Özel marka için minimum sipariş tutarı " + amount + ".";
            case EL -> "Η ιδιωτική ετικέτα είναι διαθέσιμη από ελάχιστη αξία παραγγελίας " + amount + ".";
        };
    }

    private static String formatPrice(BigDecimal price, Language language) {
        java.text.NumberFormat format = java.text.NumberFormat.getCurrencyInstance(language.locale());
        format.setCurrency(java.util.Currency.getInstance("EUR"));
        format.setMinimumFractionDigits(2);
        format.setMaximumFractionDigits(2);
        return format.format(be.enrosed.shared.DocumentFormat.cents(price));
    }

    private static String categoryKey(Category category, CatalogFamilyReader.Family family) {
        if (category != null && category.id() != null) return "category:" + category.id();
        if (family != null && present(family.categoryKey())) return "key:" + family.categoryKey();
        return "uncategorised";
    }

    private static List<PhotoRef> uniquePhotos(List<PhotoRef> refs) {
        Map<String, PhotoRef> unique = new LinkedHashMap<>();
        for (PhotoRef ref : refs) {
            if (ref != null && present(ref.storageKey())) unique.putIfAbsent(ref.storageKey(), ref);
        }
        return List.copyOf(unique.values());
    }

    private static PhotoLayout photoLayout(List<String> rawImages) {
        List<String> images = rawImages.stream().filter(PdfCatalogRenderer::present)
                .distinct().toList();
        int count = images.size();
        if (count == 0) return PhotoLayout.empty();
        if (count == 1) {
            return new PhotoLayout("one", true, 1,
                    List.of(new PhotoRow(List.of(
                            new PhotoTile(images.getFirst(), "single", 1)))), List.of());
        }
        if (count == 2) {
            return new PhotoLayout("two", true, 2,
                    List.of(new PhotoRow(List.of(
                            new PhotoTile(images.get(0), "half", 1),
                            new PhotoTile(images.get(1), "half", 1)))), List.of());
        }
        if (count == 3) {
            return new PhotoLayout("three", true, 3, List.of(
                    new PhotoRow(List.of(
                            new PhotoTile(images.get(0), "lead", 2),
                            new PhotoTile(images.get(1), "stack", 1))),
                    new PhotoRow(List.of(
                            new PhotoTile(images.get(2), "stack", 1)))), List.of());
        }
        return new PhotoLayout("four-plus", true, count, List.of(
                new PhotoRow(List.of(
                        new PhotoTile(images.get(0), "quarter", 1),
                        new PhotoTile(images.get(1), "quarter", 1))),
                new PhotoRow(List.of(
                        new PhotoTile(images.get(2), "quarter", 1),
                        new PhotoTile(images.get(3), "quarter", 1)))),
                count == 4 ? List.of() : List.copyOf(images.subList(4, count)));
    }

    private static String twoDigits(int value) {
        return String.format(Locale.ROOT, "%02d", value);
    }

    private static String countLabel(int count, String singular, String plural) {
        return count + " " + (count == 1 ? singular : plural);
    }

    private List<String> strictMissing(CatalogExportService.Model catalog, Language language) {
        List<String> missing = new ArrayList<>();
        boolean brochure = catalog.request().resolvedLayout()
                == CatalogExportService.Layout.BROCHURE;
        boolean categoryDescriptionsRendered = !brochure
                || catalog.request().resolvedBrochure().includeCategoryIntros();
        content.missingRequired(ContentScope.CATALOG, language).stream()
                .map(key -> "catalog.copy." + key).forEach(missing::add);
        Map<String, Category> renderedCategories = new LinkedHashMap<>();
        for (CatalogExportService.FamilyGroup group : catalog.families()) {
            Category category = group.category();
            if (category == null) continue;
            String key = category.id() == null ? "code:" + category.code() : "id:" + category.id();
            renderedCategories.putIfAbsent(key, category);
        }
        for (Category category : renderedCategories.values()) {
            requireSource(missing, "categories." + category.code() + ".name",
                    category.nameResolved(language), language);
            if (categoryDescriptionsRendered) {
                requireSource(missing, "categories." + category.code() + ".description",
                        category.descriptionResolved(language), language);
            }
        }
        for (CatalogExportService.FamilyGroup group : catalog.families()) {
            CatalogFamilyReader.Family family = group.content();
            if (brochure && family != null) {
                String prefix = "families." + family.familyKey();
                requireSource(missing, prefix + ".name", family.nameResolved(language), language);
                requireSource(missing, prefix + ".summary", family.summaryResolved(language), language);
                requireSource(missing, prefix + ".description",
                        family.descriptionResolved(language), language);
                if (familyUsesFormat(family)) {
                    requireSource(missing, prefix + ".format",
                            family.formatResolved(language), language);
                }
                if (familyUsesHighlights(family)) {
                    LanguageFallback.Resolved<List<String>> highlights =
                            family.highlightsResolved(language);
                    if (highlights.value() == null || highlights.value().isEmpty()
                            || highlights.sourceLanguage() != language) {
                        missing.add(prefix + ".highlights");
                    }
                }
            }
            for (Product product : group.variants()) {
                String prefix = "products." + product.id();
                if (!brochure || family == null) {
                    requireSource(missing, prefix + ".name",
                            product.nameResolved(language), language);
                }
                if (catalog.request().resolvedLayout() == CatalogExportService.Layout.BROCHURE
                        && family == null) {
                    requireSource(missing, prefix + ".description",
                            product.descriptionResolved(language), language);
                }
                if (productUsesColour(product)) {
                    requireSource(missing, prefix + ".color",
                            product.colourResolved(language), language);
                }
                /* No size: the Maat is one language-neutral value, exact in every language. */
            }
        }
        return List.copyOf(new LinkedHashSet<>(missing));
    }

    private static void requireSource(
            List<String> missing, String path,
            LanguageFallback.Resolved<String> value, Language requested) {
        if (!present(value.value()) || value.sourceLanguage() != requested) missing.add(path);
    }

    private static boolean familyUsesFormat(CatalogFamilyReader.Family family) {
        return present(family.format()) || family.texts().stream()
                .anyMatch(text -> present(text.format()));
    }

    private static boolean familyUsesHighlights(CatalogFamilyReader.Family family) {
        return !family.highlights().isEmpty() || family.texts().stream()
                .anyMatch(text -> text.highlights() != null && !text.highlights().isEmpty());
    }

    private static boolean productUsesColour(Product product) {
        return present(product.colour()) || product.texts().stream()
                .anyMatch(text -> present(text.colour()));
    }

    private static Language catalogLanguage(String code) {
        try {
            return Language.requireSupported(code, Language.NL);
        } catch (IllegalArgumentException exception) {
            throw new jakarta.ws.rs.BadRequestException(exception.getMessage());
        }
    }

    /**
     * The store's texts over the shipped seed: a key that never reached the
     * store (a seeding that rolled back, an older environment) still prints
     * its shipped wording instead of failing the whole document.
     */
    private Map<String, String> catalogCopy(Language language) {
        Map<String, String> merged = new LinkedHashMap<>(
                be.enrosed.catalog.application.PublicContentSeedLoader.catalogSeedValues(language));
        merged.putAll(content.values(ContentScope.CATALOG, language));
        return merged;
    }

    private static String copy(Map<String, String> values, String key) {
        String value = values.get(key);
        if (!present(value)) {
            throw new IllegalStateException("Cataloguscopy ontbreekt: " + key);
        }
        return value;
    }

    private static String defaultText(String value, String fallback) {
        return present(value) ? value : fallback;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private enum PhotoOwner { PRODUCT, FAMILY }

    private record PhotoRef(String storageKey, PhotoOwner owner, boolean catalogueLead) {}

    private record FamilyRenderData(BrochureFamily family, List<PhotoRef> sourcePhotos) {}

    private static PhotoRef photoRef(CataloguePhotoPlan.Ref ref) {
        return ref == null ? null : new PhotoRef(ref.storageKey(),
                ref.origin() == CataloguePhotoPlan.Origin.GALLERY ? PhotoOwner.FAMILY : PhotoOwner.PRODUCT,
                ref.catalogueLead());
    }

    private static CataloguePhotoPlan.Variant planVariant(Product product) {
        return new CataloguePhotoPlan.Variant(product.id(), product.photos().stream()
                .map(photo -> new CataloguePhotoPlan.VariantPhoto(
                        photo.id(), photo.storageKey(), photo.position(), photo.familyPhotoId(),
                        photo.leads(be.enrosed.catalog.domain.PhotoRole.CATALOGUE))).toList());
    }

    private static CataloguePhotoPlan.GalleryPhoto planGallery(CatalogFamilyReader.GalleryPhoto photo) {
        return photo == null ? null : new CataloguePhotoPlan.GalleryPhoto(
                photo.id(), photo.storageKey(), photo.position(), photo.variantProductId());
    }

    private static List<CataloguePhotoPlan.GalleryPhoto> planGallery(
            List<CatalogFamilyReader.GalleryPhoto> photos) {
        return photos.stream().map(PdfCatalogRenderer::planGallery).toList();
    }

    /** One render-local cache keeps all-collection exports from decoding the same blob repeatedly. */
    private final class PhotoResolver {
        private final Map<String, byte[]> sourceCache = new HashMap<>();
        private final Map<String, String> renditionCache = new HashMap<>();
        private final Map<String, PdfImageEncoder.ImageSize> dimensionsCache = new HashMap<>();
        private final Set<String> failed = new LinkedHashSet<>();

        PhotoRef productRef(Photo photo) {
            return photo == null || !present(photo.storageKey())
                    ? null : new PhotoRef(photo.storageKey(), PhotoOwner.PRODUCT,
                            photo.leads(be.enrosed.catalog.domain.PhotoRole.CATALOGUE));
        }

        /** Never borrow a generic family photograph to illustrate a particular colour. */
        String variantImage(Product product, CatalogFamilyReader.Family family) {
            List<CataloguePhotoPlan.Ref> candidates = CataloguePhotoPlan.variantCandidates(
                    planVariant(product), family != null,
                    family == null ? List.of() : planGallery(family.photos()));
            for (CataloguePhotoPlan.Ref planned : candidates) {
                PhotoRef candidate = photoRef(planned);
                if (!usable(candidate)) continue;
                String image = contained(candidate, "variant-colour", 40, 26, 720);
                if (present(image)) return image;
            }
            return null;
        }

        List<PhotoRef> preferLargeLead(List<PhotoRef> refs) {
            List<PhotoRef> result = new ArrayList<>(uniquePhotos(refs));
            /* Only the three-photo composition has one materially larger tile. Equal two/four
               grids retain the user's variantPosition/photo order exactly. */
            if (result.size() != 3) return List.copyOf(result);
            int best = bestLeadIndex(result, 7d / 6d);
            if (best > 0) result.add(0, result.remove(best));
            return List.copyOf(result);
        }

        List<PhotoRef> diverseFamilyPhotos(List<FamilyRenderData> families) {
            Map<String, PhotoRef> diverse = new LinkedHashMap<>();
            /* First pass: one strongest portrait/editorial candidate per family. This prevents
               a cover from becoming four colour variants of the first product range. */
            for (FamilyRenderData family : families) {
                List<PhotoRef> refs = uniquePhotos(family.sourcePhotos());
                if (refs.isEmpty()) continue;
                PhotoRef lead = refs.get(bestLeadIndex(refs, 210d / 297d));
                diverse.putIfAbsent(lead.storageKey(), lead);
            }
            /* Second pass: only after family diversity is secured may extra family photos fill
               an editorial mosaic. Explicit photo order stays the fallback order. */
            for (FamilyRenderData family : families) {
                for (PhotoRef ref : uniquePhotos(family.sourcePhotos())) {
                    diverse.putIfAbsent(ref.storageKey(), ref);
                }
            }
            return List.copyOf(diverse.values());
        }

        PhotoLayout brochureLayout(List<PhotoRef> refs, boolean largeDetail) {
            List<PhotoRef> unique = uniquePhotos(refs);
            List<String> images = new ArrayList<>();
            for (int index = 0; index < unique.size(); index++) {
                String image = largeDetail && unique.size() == 1
                        ? contained(unique.get(index), "detail-one-large", 80, 27, 2_400)
                        : detail(unique.get(index), unique.size(), index);
                if (present(image)) images.add(image);
            }
            return photoLayout(images);
        }

        EditorialLayout editorialLayout(List<PhotoRef> refs, boolean reverseOrder) {
            List<PhotoRef> forward = new ArrayList<>(uniquePhotos(refs));
            PhotoRef forwardLead = forward.isEmpty()
                    ? null : forward.get(bestLeadIndex(forward, 210d / 297d));
            List<PhotoRef> explicit = new ArrayList<>(forward);
            if (reverseOrder) {
                for (int left = 0, right = explicit.size() - 1; left < right; left++, right--) {
                    PhotoRef value = explicit.get(left);
                    explicit.set(left, explicit.get(right));
                    explicit.set(right, value);
                }
                /* Give the back cover a genuinely different lead whenever the selection allows
                   it; with four or fewer images the remaining mosaic is still reversed. */
                if (explicit.size() > 1) explicit.remove(forwardLead);
            }
            if (explicit.isEmpty()) return EditorialLayout.empty();

            int leadIndex = bestLeadIndex(explicit, 210d / 297d);
            List<PhotoRef> selected = new ArrayList<>();
            selected.add(explicit.get(leadIndex));
            for (PhotoRef ref : explicit) {
                if (selected.size() >= 4) break;
                if (!selected.contains(ref)) selected.add(ref);
            }

            int count = selected.size();
            List<String> images = new ArrayList<>();
            for (int index = 0; index < count; index++) {
                String image = editorial(selected.get(index), count, index);
                if (present(image)) images.add(image);
            }
            return editorialRows(images);
        }

        /* A colour's photo in the compact catalogue: small and square, the whole product fitted. */
        String compactColour(PhotoRef ref) {
            return contained(ref, "compact-colour", 1, 1, 480);
        }

        /* The small overview still shows the complete selected product, including its packaging. */
        String overview(PhotoRef ref) {
            return contained(ref, "overview-landscape", 4, 3, 1_200);
        }

        /* Specification pages show the whole product: fitted, never cropped. */
        private String detail(PhotoRef ref, int count, int index) {
            if (count == 1) return contained(ref, "detail-one", 16, 9, 2_400);
            if (count == 2) return contained(ref, "detail-two", 5, 6, 1_600);
            if (count == 3) return contained(ref,
                    index == 0 ? "detail-three-lead" : "detail-three-stack",
                    7, 6, index == 0 ? 1_900 : 1_300);
            return contained(ref, index < 4 ? "detail-grid" : "detail-extra",
                    index < 4 ? 16 : 17, 9, index < 4 ? 1_500 : 900);
        }

        private String editorial(PhotoRef ref, int count, int index) {
            if (count == 1) return contained(ref, "editorial-one", 184, 178, 2_400);
            if (count == 2) return contained(ref, "editorial-two", 184, 89, 2_200);
            if (count == 3) return contained(ref,
                    index == 0 ? "editorial-three-lead" : "editorial-three-tail",
                    index == 0 ? 184 : 92, index == 0 ? 107 : 71,
                    index == 0 ? 2_200 : 1_400);
            return contained(ref, "editorial-four", 92, 89, 1_600);
        }

        boolean usable(PhotoRef ref) {
            PdfImageEncoder.ImageSize size = dimensions(ref);
            return size.width() > 0 && size.height() > 0;
        }

        boolean usablePlan(CataloguePhotoPlan.Ref ref) {
            return usable(photoRef(ref));
        }

        private int bestLeadIndex(List<PhotoRef> refs, double targetAspect) {
            for (int index = 0; index < refs.size(); index++) {
                if (refs.get(index).catalogueLead()) return index;
            }
            int best = 0;
            double bestScore = Double.NEGATIVE_INFINITY;
            for (int index = 0; index < refs.size(); index++) {
                PdfImageEncoder.ImageSize size = dimensions(refs.get(index));
                double megapixels = Math.min(4d, size.pixels() / 1_000_000d);
                double aspect = size.aspect();
                double orientation = aspect <= 0d ? 0d
                        : Math.exp(-Math.abs(Math.log(aspect / targetAspect)));
                double order = 1d / (1d + index);
                double score = megapixels * 1.9d + orientation * 2.4d + order * .8d;
                if (score > bestScore) {
                    bestScore = score;
                    best = index;
                }
            }
            return best;
        }

        private EditorialLayout editorialRows(List<String> rawImages) {
            List<String> images = rawImages.stream().filter(PdfCatalogRenderer::present)
                    .distinct().toList();
            int count = images.size();
            if (count == 0) return EditorialLayout.empty();
            if (count == 1) {
                return new EditorialLayout("one", true, List.of(
                        new EditorialRow("full", List.of(
                                new EditorialTile(images.getFirst(), 1)))));
            }
            if (count == 2) {
                return new EditorialLayout("two", true, List.of(
                        new EditorialRow("half", List.of(
                                new EditorialTile(images.get(0), 1))),
                        new EditorialRow("half", List.of(
                                new EditorialTile(images.get(1), 1)))));
            }
            if (count == 3) {
                return new EditorialLayout("three", true, List.of(
                        new EditorialRow("lead", List.of(
                                new EditorialTile(images.get(0), 2))),
                        new EditorialRow("tail", List.of(
                                new EditorialTile(images.get(1), 1),
                                new EditorialTile(images.get(2), 1)))));
            }
            return new EditorialLayout("four-plus", true, List.of(
                    new EditorialRow("half", List.of(
                            new EditorialTile(images.get(0), 1),
                            new EditorialTile(images.get(1), 1))),
                    new EditorialRow("half", List.of(
                            new EditorialTile(images.get(2), 1),
                            new EditorialTile(images.get(3), 1)))));
        }

        private String contained(
                PhotoRef ref, String rendition, int aspectWidth, int aspectHeight, int maxEdge) {
            if (ref == null) return null;
            String value = renditionCache.computeIfAbsent(cacheKey(ref, rendition), ignored -> {
                String uri = imageEncoder.encodeContainedTrimmed(
                        source(ref), aspectWidth, aspectHeight, maxEdge, CATALOG_IMAGE_BACKGROUND);
                if (uri == null) failed(ref.storageKey(), null);
                return defaultText(uri, "");
            });
            return present(value) ? value : null;
        }

        private PdfImageEncoder.ImageSize dimensions(PhotoRef ref) {
            if (ref == null) return new PdfImageEncoder.ImageSize(0, 0);
            return dimensionsCache.computeIfAbsent(cacheKey(ref, "dimensions"),
                    ignored -> imageEncoder.inspect(source(ref)));
        }

        private byte[] source(PhotoRef ref) {
            if (ref == null) return new byte[0];
            return sourceCache.computeIfAbsent(cacheKey(ref, "source"), ignored -> {
                try (InputStream in = ref.owner() == PhotoOwner.FAMILY
                        ? photoStorage.read(ref.storageKey())
                        : products.photoData(ref.storageKey())) {
                    return in.readAllBytes();
                } catch (Exception exception) {
                    failed(ref.storageKey(), exception);
                    return new byte[0];
                }
            });
        }

        private String cacheKey(PhotoRef ref, String rendition) {
            return ref.owner().name() + ':' + ref.storageKey() + ':' + rendition;
        }

        private void failed(String key, Exception exception) {
            if (!failed.add(key)) return;
            if (exception == null) {
                LOG.warnf("Catalogusfoto %s kon niet gedecodeerd worden; placeholder gebruikt", key);
            } else {
                LOG.warnf("Catalogusfoto %s kon niet geladen worden: %s; placeholder gebruikt",
                        key, exception.getMessage());
            }
        }
    }
}
