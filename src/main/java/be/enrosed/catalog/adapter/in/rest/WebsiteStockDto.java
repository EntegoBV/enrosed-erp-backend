package be.enrosed.catalog.adapter.in.rest;

import be.enrosed.catalog.adapter.out.persistence.ProductEntity;
import be.enrosed.catalog.domain.CatalogChannel;

import java.time.LocalDate;

/** Absent means automatic availability. A notice without dates means temporarily unavailable. */
public record WebsiteStockDto(LocalDate expectedFrom, LocalDate expectedUntil) {
    static WebsiteStockDto from(ProductEntity product) {
        return product.websiteOutOfStock
                ? new WebsiteStockDto(product.websiteRestockFrom, product.websiteRestockUntil) : null;
    }

    static WebsiteStockDto forChannel(ProductEntity product, CatalogChannel channel) {
        return channel == CatalogChannel.WEBSITE ? from(product) : null;
    }
}
