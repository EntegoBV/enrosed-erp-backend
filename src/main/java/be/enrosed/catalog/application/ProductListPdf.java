package be.enrosed.catalog.application;

import be.enrosed.catalog.domain.Carton;
import be.enrosed.catalog.domain.Dimensions;
import be.enrosed.catalog.domain.Packaging;
import be.enrosed.shared.PdfFonts;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** Shareable product list for a sales point. Product data is escaped as text before it enters the PDF. */
public final class ProductListPdf {
    private ProductListPdf() {}

    private static final PdfFonts FONTS = new PdfFonts();
    private static final Locale DUTCH = Locale.forLanguageTag("nl-BE");
    private static final String COLUMNS = "<colgroup><col style='width:8%'/><col style='width:24%'/>"
            + "<col style='width:16%'/><col style='width:26%'/><col style='width:11%'/><col style='width:15%'/></colgroup>";
    private static final String HEAD = """
            <html><head><meta charset="UTF-8"/><style>
            @page { size: A4 landscape; margin: 22mm 10mm 14mm;
              @top-left {content: element(locationheader); vertical-align: middle;}
              @bottom-right {content: "Pagina " counter(page) " / " counter(pages);
                            font-family: 'DejaVu Sans'; font-size: 7.5pt; color: #665c5e;}
              @bottom-left {content: element(issued); vertical-align: middle;} }
            body {margin:0; color:#292529; font:8pt/1.35 'DejaVu Sans',sans-serif;}
            .location {position:running(locationheader);font-size:15pt;font-weight:bold;color:#502239;}
            .brand {color:#71344b;font-size:8pt;letter-spacing:1.6pt;margin-bottom:2pt;}
            .issued {position:running(issued);color:#665c5e;font-size:7.5pt;}
            table {width:100%;border-collapse:collapse;table-layout:fixed;}
            .list {-fs-table-paginate:paginate;}
            thead {display:table-header-group;}
            th {background:#63253e;color:white;font-size:7.7pt;text-align:left;padding:5.5pt 4pt;}
            tr {page-break-inside:avoid;}
            td {vertical-align:middle;padding:5pt 4pt;word-wrap:break-word;}
            td.record {border-bottom:0.6pt solid #ddd6d8;padding:0;}
            .description {margin:0 4pt 5pt 8%;color:#665c5e;font-size:7.6pt;}
            .photo {text-align:center;} img {width:44pt;height:44pt;vertical-align:middle;}
            .title {font-size:8.6pt;font-weight:bold;} .price {font-weight:bold;font-size:9.2pt;}
            .muted {color:#665c5e;font-size:7.2pt;} .label {color:#665c5e;}
            .line {margin-top:2pt;} .sku {font-weight:bold;color:#63253e;}
            </style></head><body>
            """;

    public static byte[] render(String locationName, List<TicaProductListExport.Row> rows,
                                Map<String, byte[]> thumbnails) {
        NumberFormat euros = NumberFormat.getNumberInstance(DUTCH);
        euros.setMinimumFractionDigits(2);
        euros.setMaximumFractionDigits(2);
        String date = LocalDate.now(ZoneId.of("Europe/Brussels")).format(
                DateTimeFormatter.ofPattern("d MMMM uuuu", DUTCH));
        StringBuilder html = new StringBuilder(HEAD)
                .append("<div class='location'><div class='brand'>ENROSED</div>Productlijst voor ")
                .append(escape(locationName)).append("</div><div class='issued'>")
                .append(date).append(" / ").append(rows.size()).append(rows.size() == 1 ? " product" : " producten")
                .append("</div><table class='list'>").append(COLUMNS)
                .append("<thead><tr><th>Foto</th><th>Product</th><th>Artikelcodes</th>")
                .append("<th>Afmetingen en verpakking<br/>Breedte × diepte × hoogte</th><th>Voorraad</th><th>TICA-prijs excl. btw</th></tr></thead><tbody>");
        for (var row : rows) {
            byte[] photo = row.photoKey() == null ? null : thumbnails.get(row.photoKey());
            appendRow(html, row, photo, euros);
        }
        if (rows.isEmpty()) html.append("<tr><td colspan='6'>Geen producten op deze locatie.</td></tr>");
        html.append("</tbody></table></body></html>");
        return FONTS.render(html.toString());
    }

    private static void appendRow(StringBuilder out, TicaProductListExport.Row p, byte[] photo, NumberFormat euros) {
        out.append("<tr><td class='record' colspan='6'><table>").append(COLUMNS)
                .append("<tbody><tr><td class='photo'>");
        if (photo == null) out.append("<span class='muted'>Geen foto</span>");
        else out.append("<img alt='' src='data:image/jpeg;base64,").append(Base64.getEncoder().encodeToString(photo)).append("'/>");
        out.append("</td><td><div class='title'>").append(escape(p.productName())).append("</div><div class='sku'>")
                .append(escape(p.sku())).append("</div>");
        if (p.familyName() != null && !p.familyName().equals(p.productName())) line(out, "Familie", p.familyName());
        line(out, "Categorie", p.categoryName());
        line(out, "Kleur", p.colour());
        line(out, "Maat", p.variantSize());
        out.append("</td><td>");
        line(out, "Productbarcode", p.ean());
        line(out, "Stukbarcode", p.innerBarcode());
        line(out, "HS-code", p.hsCode());
        Packaging pack = p.packaging() == null ? Packaging.none() : p.packaging();
        line(out, "Verpakking", pack.barcode());
        line(out, "Omdoos", p.cartonBarcode());
        out.append("</td><td>");
        measurements(out, "Product", p.dimensions(), p.dimensions() == null ? null : p.dimensions().weightKg());
        if (pack.isPresent()) {
            String type = pack.kind().dutchLabel();
            line(out, "Verpakking", pack.piecesPerUnit() == null ? type : type + " (" + pack.piecesPerUnit() + " st.)");
            measurements(out, "Verpakking", pack.dimensions(), pack.dimensions().weightKg());
        }
        Carton carton = p.carton();
        if (carton != null) {
            if (carton.piecesPerCarton() > 0) line(out, "Inhoud omdoos", carton.piecesPerCarton() + " st.");
            measurements(out, "Omdoos", carton.dimensions(), carton.weightKg());
        }
        out.append("</td><td><div>").append(p.stockUnits()).append(" ").append(escape(p.salesUnit())).append("</div>");
        line(out, "Omdozen", p.cartonStock());
        if (p.loosePieces() != 0) line(out, "Losse stuks", String.valueOf(p.loosePieces()));
        out.append("</td><td><div class='price'>")
                .append(p.priceExclVat() == null ? "Onbekend" : "€ " + euros.format(be.enrosed.shared.DocumentFormat.cents(p.priceExclVat()))).append("</div>");
        if (present(p.priceUnit())) out.append("<div>").append(escape(p.priceUnit())).append("</div>");
        if (present(p.priceSource())) out.append("<div class='muted'>").append(escape(p.priceSource())).append("</div>");
        out.append("</td></tr></tbody></table>");
        if (present(p.description())) out.append("<div class='description'>").append(escape(p.description())).append("</div>");
        out.append("</td></tr>");
    }

    private static void measurements(StringBuilder out, String label, Dimensions dims, BigDecimal weight) {
        String size = dims == null ? "" : dims.label().replace(Dimensions.AXIS_ORDER_SHORT + ": ", "").replace('.', ',');
        if (weight != null && weight.signum() > 0) {
            String kg = weight.stripTrailingZeros().toPlainString().replace('.', ',') + " kg";
            size = size.isEmpty() ? kg : size + " / " + kg;
        }
        line(out, label, size);
    }

    private static void line(StringBuilder out, String label, String value) {
        if (present(value)) out.append("<div><span class='label'>").append(label).append(":</span> ")
                .append(escape(value)).append("</div>");
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    private static String escape(String text) {
        if (text == null) return "";
        // Imported descriptions sometimes contain a control character which is invalid in XHTML.
        return text.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\uFFFE\\uFFFF]", "")
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Decodes a subsampled first frame, so the PDF embeds only a compact product thumbnail. */
    public static byte[] thumbnail(byte[] source) {
        if (source == null || source.length == 0) return null;
        final int edge = 160;
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > 40_000_000L) return null;
                int sample = Math.max(1, Math.max(width, height) / (edge * 2));
                var param = reader.getDefaultReadParam();
                param.setSourceSubsampling(sample, sample, 0, 0);
                var decoded = reader.read(0, param);
                double scale = Math.min((double) edge / decoded.getWidth(), (double) edge / decoded.getHeight());
                int w = Math.max(1, (int) Math.round(decoded.getWidth() * scale));
                int h = Math.max(1, (int) Math.round(decoded.getHeight() * scale));
                var result = new BufferedImage(edge, edge, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = result.createGraphics();
                try {
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, edge, edge);
                    g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    g.translate(edge / 2.0, edge / 2.0);
                    int orientation = PhotoRenditionService.jpegExifOrientation(source);
                    if (orientation >= 5) g.rotate(Math.PI / 2);
                    if (orientation == 3 || orientation == 4 || orientation == 7 || orientation == 8) g.rotate(Math.PI);
                    if (orientation == 2 || orientation == 4) g.scale(-1, 1);
                    if (orientation == 5 || orientation == 7) g.scale(1, -1);
                    g.drawImage(decoded, -w / 2, -h / 2, w, h, null);
                } finally {
                    g.dispose();
                }
                var bytes = new ByteArrayOutputStream();
                ImageIO.write(result, "jpeg", bytes);
                return bytes.toByteArray();
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException unreadablePhoto) {
            return null;
        }
    }
}
