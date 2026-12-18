package be.enrosed.catalog.adapter.out.persistence;

import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.catalog.domain.PackagingKind;
import be.enrosed.catalog.domain.PublicationState;
import be.enrosed.catalog.domain.SalesUnit;
import be.enrosed.shared.Currency;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "product")
public class ProductEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    public Long id;

    @Column(unique = true)
    public String sku;
    /** Internal/document name used on quotes, order lines and invoices. */
    public String name;

    /**
     * Optional customer-facing base name. While null (or still equal to {@link #name}),
     * ordinary product edits keep it inherited from the document name. Once an editor
     * gives it a different value, later document-name edits leave it untouched.
     */
    @Column(name = "public_name")
    public String publicName;

    /* Legacy storage names: length=B, width=D, height=H in all displays. */
    public BigDecimal productLengthCm;
    public BigDecimal productWidthCm;
    public BigDecimal productHeightCm;
    /** Weight of one piece, in kilograms; null when never weighed. */
    public BigDecimal productWeightKg;

    /* Gift box or display around the product, with its own outer size. */
    @Enumerated(EnumType.STRING)
    public PackagingKind packagingKind;
    public BigDecimal packagingLengthCm;
    public BigDecimal packagingWidthCm;
    public BigDecimal packagingHeightCm;
    public BigDecimal packagingWeightKg;
    /** EAN on the gift box or display itself, when it is scanned apart from the article. */
    public String packagingBarcode;
    /** Pieces one display holds; null for a gift box around a single piece. */
    public Integer packagingPiecesPerUnit;
    @Enumerated(EnumType.STRING)
    public SalesUnit packagingSalesUnit;
    /** What one piece is called on customer documents (UnitNames key); null reads as "stuk". */
    @Column(length = 40)
    public String packagingUnitKey;
    /**
     * "Verkocht per" (OrderStep name); null reads as the full carton. A plain string on
     * purpose: no generated enum check constraint has to learn a later value.
     */
    @Column(name = "packagingorderstep", length = 16)
    public String packagingOrderStep;

    /* Explicit merchandising variant attributes; size is not a physical dimension. */
    public String colour;
    public String variantSize;
    @Column(length = 7)
    public String colourHex;

    /** Sales copy for the quote and the catalogue. */
    @Column(length = 2000)
    public String description;

    public Long categoryId;
    public Long supplierId;
    /** Internal purchasing note; never exposed by the public catalogue projection. */
    @Column(length = 4000)
    public String supplierNote;
    public boolean active = true;
    /** A demo piece: shown, never sold; invisible to every public channel. */
    @org.hibernate.annotations.ColumnDefault("false")
    @Column(nullable = false)
    public boolean demo;

    /** Canonical family relation. Nullable for pre-migration rows. */
    public Long familyId;

    /** Stable variant identity from the canonical manifest, independent from SKU. */
    @Column(unique = true)
    public String canonicalVariantKey;

    /** Product-level EAN/barcode without guessing inner- or outer-carton semantics. */
    @Column(unique = true)
    public String canonicalBarcode;

    /** Explicit merchandising order inside the family. */
    public int variantPosition;

    /** False means that zero stock is only a persistence placeholder, not an observed value. */
    public boolean inventoryKnown = true;

    /** Historical import availability retained for provenance only. */
    public Boolean publicAvailability;

    /** Optional website notice. The date is an estimate, never a stock receipt. */
    @org.hibernate.annotations.ColumnDefault("false")
    @Column(name = "website_out_of_stock", nullable = false)
    public boolean websiteOutOfStock;
    @Column(name = "website_restock_from")
    public LocalDate websiteRestockFrom;
    @Column(name = "website_restock_until")
    public LocalDate websiteRestockUntil;

    /** Optional stable grouping key shared by related stock-bearing SKUs. */
    public String familyKey;

    /** Stable public URL identity; deliberately independent from name and SKU. */
    @Column(unique = true)
    public String publicHandle;

    @Enumerated(EnumType.STRING)
    public PublicationState websiteStatus = PublicationState.DRAFT;

    @Enumerated(EnumType.STRING)
    public PublicationState orderAppStatus = PublicationState.DRAFT;

    public String barcodeInner;
    public String barcodeOuter;
    public String hsCode;

    /* Legacy storage names: length=B, width=D, height=H in all displays. */
    public BigDecimal cartonLengthCm;
    public BigDecimal cartonWidthCm;
    public BigDecimal cartonHeightCm;
    public int piecesPerCarton = 1;
    public BigDecimal cartonWeightKg;
    /** Hand-counted pieces per 40' HC; null lets the carton size decide. */
    public Integer piecesPerHc;
    /** Manual 20ft GP count; null allows a derived capacity without storing the estimate. */
    public Integer piecesPer20Ft;

    @Column(precision = 19, scale = 6)
    public BigDecimal exwPrice;
    @Enumerated(EnumType.STRING)
    public Currency exwCurrency = Currency.USD;
    @Column(precision = 19, scale = 6)
    public BigDecimal extraUnitCost;

    @Column(precision = 19, scale = 6)
    public BigDecimal landedCostEur;
    public String landedCostSource;

    @Column(precision = 19, scale = 4)
    public BigDecimal markupPct;
    @Column(precision = 19, scale = 4)
    public BigDecimal fixedSalesPriceEur;

    /** Voorraad in stuks. */
    public int stockQuantity;

    @OneToMany(mappedBy = "product", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
    @OrderBy("position ASC")
    public List<ProductPhotoEntity> photos = new ArrayList<>();

    /** Naam, beschrijving en kleur in andere talen. */
    @OneToMany(mappedBy = "product", cascade = CascadeType.ALL, orphanRemoval = true, fetch = FetchType.EAGER)
    @OrderBy("language ASC")
    public List<ProductTextEntity> texts = new ArrayList<>();

    /** The packaging as the domain reads it, for projections that work on rows. */
    public Packaging packaging() {
        return CatalogMapper.packaging(this);
    }

    /** The outer carton as the domain reads it, for projections that work on rows. */
    public Carton carton() {
        return CatalogMapper.carton(this);
    }
}
