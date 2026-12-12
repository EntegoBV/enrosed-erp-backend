package be.enrosed.sales.application;

import be.enrosed.sales.application.port.out.QuoteDocumentRenderer;
import be.enrosed.sales.domain.LoadMode;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.sales.domain.SalesOrderLine;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static be.enrosed.sales.application.SalesLoadRecords.badRequest;

/**
 * The load plan of a staff PDF download (2026-12-11, Emre: "Wanneer ik offerte of factuur pdf doe wil ik optie
 * om de pallet vulling ook in 3d te kunnen tonen op de pdf").
 *
 * <p>The pictures are drawn by the ERP itself, with the same 3D as "Pallets in 3D bekijken" (the kept
 * laadindeling, else the order's own pallets loaded as full as they go): the server has no 3D of its own and
 * the browser's view is the one Emre knows. This class only checks what arrives and turns it into the
 * renderer's {@link QuoteDocumentRenderer.LoadPlan}: real JPEG or PNG pictures of a sane size, products that
 * are on the order, whole omdozen, and positions that each name one pallet once. Nothing is stored; the
 * document, its pallets, freight and price never change.</p>
 */
public final class SalesPdfLoadPlans {

    /** Pictures per download: a full truck of different pallets fits; identical ones come as one picture. */
    public static final int MAX_UNITS = 60;
    public static final int MAX_TOTAL = 1000;
    public static final int MAX_ITEMS = 200;
    public static final int MAX_LABEL = 80;
    public static final int MAX_CARTONS = 100_000;
    public static final int MAX_HEIGHT_CM = 400;
    /** One picture, decoded. The ERP sends JPEGs of about 0.1 MB. */
    public static final int MAX_IMAGE_BYTES = 3 * 1024 * 1024;
    /** All pictures of one download, decoded. */
    public static final long MAX_TOTAL_BYTES = 40L * 1024 * 1024;
    public static final int MAX_SIDE_PX = 4096;
    public static final int MIN_SIDE_PX = 16;

    private static final String JPEG = "data:image/jpeg;base64,";
    private static final String PNG = "data:image/png;base64,";

    private SalesPdfLoadPlans() {}

    /* ---- what the client sends ------------------------------------------------------------------- */

    /** Numbers arrive as BigDecimal so "2.5 omdozen" is refused instead of silently cut to 2. */
    public record ItemInput(BigDecimal productId, BigDecimal cartons) {}

    public record UnitInput(String image, List<BigDecimal> positions, List<String> labels,
                            BigDecimal heightCm, List<ItemInput> items, BigDecimal fillPct) {}

    public record LoadPlanInput(Boolean kar, BigDecimal total, BigDecimal lengthCm, BigDecimal widthCm,
                                List<UnitInput> units) {}

    /** The POST body of {@code /api/sales-orders/{id}/pdf}; without a load plan the PDF is the GET's. */
    public record PdfRequest(LoadPlanInput loadPlan) {}

    /* ---- the check ------------------------------------------------------------------------------- */

    /** The checked plan, or null when the request carries none (no units). 400 with a sentence otherwise. */
    public static QuoteDocumentRenderer.LoadPlan check(SalesOrder order, PdfRequest request) {
        LoadPlanInput input = request == null ? null : request.loadPlan();
        if (input == null || input.units() == null || input.units().isEmpty()) return null;
        if (order.isCreditNote()) throw badRequest("Een creditnota heeft geen laadplan");
        if (order.loadMode() == LoadMode.LOOSE_CARTONS) throw badRequest("Losse dozen hebben geen laadplan");
        if (input.units().size() > MAX_UNITS) throw badRequest("Te veel beelden in het laadplan (max " + MAX_UNITS + ")");
        int total = whole(input.total(), 1, MAX_TOTAL, "Aantal pallets");
        BigDecimal length = size(input.lengthCm(), "Lengte");
        BigDecimal width = size(input.widthCm(), "Breedte");

        Set<Long> onOrder = new HashSet<>();
        for (SalesOrderLine line : order.lines()) if (line.productId() != null) onOrder.add(line.productId());

        Set<Integer> seen = new HashSet<>();
        long bytes = 0;
        List<QuoteDocumentRenderer.LoadPlanUnit> units = new ArrayList<>();
        for (UnitInput unit : input.units()) {
            if (unit == null) throw badRequest("Leeg beeld in het laadplan");
            List<BigDecimal> rawPositions = unit.positions() == null ? List.of() : unit.positions();
            if (rawPositions.isEmpty()) throw badRequest("Een beeld zonder pallet");
            List<Integer> positions = new ArrayList<>(rawPositions.size());
            for (BigDecimal raw : rawPositions) {
                int position = whole(raw, 1, total, "Palletnummer");
                if (!seen.add(position)) throw badRequest("Pallet " + position + " staat twee keer in het laadplan");
                positions.add(position);
            }
            List<String> labels = new ArrayList<>(positions.size());
            List<String> rawLabels = unit.labels() == null ? List.of() : unit.labels();
            if (!rawLabels.isEmpty() && rawLabels.size() != positions.size())
                throw badRequest("Namen en palletnummers tellen niet even veel");
            for (String label : rawLabels) {
                String clean = label == null ? "" : label.strip();
                if (clean.length() > MAX_LABEL) throw badRequest("Palletnaam te lang (max " + MAX_LABEL + " tekens)");
                labels.add(clean);
            }
            Integer height = unit.heightCm() == null ? null
                    : whole(unit.heightCm().setScale(0, RoundingMode.CEILING), 1, MAX_HEIGHT_CM, "Hoogte");
            Integer fill = unit.fillPct() == null ? null
                    : whole(unit.fillPct().setScale(0, RoundingMode.HALF_UP), 0, 100, "Vulling");
            byte[] image = image(unit.image());
            bytes += image.length;
            if (bytes > MAX_TOTAL_BYTES) throw badRequest("Het laadplan is te groot");
            units.add(new QuoteDocumentRenderer.LoadPlanUnit(dataUri(unit.image(), image), positions, labels, height,
                    items(unit.items(), onOrder), fill));
        }
        return new QuoteDocumentRenderer.LoadPlan(Boolean.TRUE.equals(input.kar()), total, length, width, units);
    }

    private static List<QuoteDocumentRenderer.LoadPlanItem> items(List<ItemInput> input, Set<Long> onOrder) {
        if (input == null || input.isEmpty()) return List.of();
        if (input.size() > MAX_ITEMS) throw badRequest("Te veel producten op één pallet");
        Map<Long, Integer> items = new LinkedHashMap<>();
        for (ItemInput item : input) {
            if (item == null || item.productId() == null) throw badRequest("Product ontbreekt");
            long productId;
            try {
                productId = item.productId().longValueExact();
            } catch (ArithmeticException notWhole) {
                throw badRequest("Ongeldig product");
            }
            if (!onOrder.contains(productId)) throw badRequest("Product " + productId + " staat niet op de order");
            int cartons = whole(item.cartons(), 1, MAX_CARTONS, "Omdozen");
            if (items.put(productId, cartons) != null) throw badRequest("Product " + productId + " staat twee keer op één pallet");
        }
        return items.entrySet().stream().map(entry -> new QuoteDocumentRenderer.LoadPlanItem(entry.getKey(), entry.getValue())).toList();
    }

    /** The picture's bytes: a JPEG or PNG data URI whose bytes are that kind, of a sane size and dimensions. */
    static byte[] image(String value) {
        if (value == null) throw badRequest("Beeld ontbreekt");
        boolean jpeg = value.startsWith(JPEG);
        boolean png = value.startsWith(PNG);
        if (!jpeg && !png) throw badRequest("Beeld moet JPEG of PNG zijn");
        String data = value.substring(jpeg ? JPEG.length() : PNG.length());
        if ((long) data.length() * 3 / 4 > MAX_IMAGE_BYTES + 4) throw badRequest("Beeld te groot");
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException broken) {
            throw badRequest("Beeld onleesbaar");
        }
        if (bytes.length > MAX_IMAGE_BYTES) throw badRequest("Beeld te groot");
        boolean jpegBytes = bytes.length > 3 && (bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff;
        boolean pngBytes = bytes.length > 8 && (bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
        if (jpeg ? !jpegBytes : !pngBytes) throw badRequest("Beeld onleesbaar");
        /* Only the header is read: a picture of 40,000 × 40,000 pixels would cost the PDF gigabytes to draw. */
        try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<ImageReader> readers = stream == null ? null : ImageIO.getImageReaders(stream);
            if (readers == null || !readers.hasNext()) throw badRequest("Beeld onleesbaar");
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width < MIN_SIDE_PX || height < MIN_SIDE_PX || width > MAX_SIDE_PX || height > MAX_SIDE_PX)
                    throw badRequest("Beeld te groot of te klein");
            } finally {
                reader.dispose();
            }
        } catch (IOException unreadable) {
            throw badRequest("Beeld onleesbaar");
        }
        return bytes;
    }

    /** Written again from the checked bytes, so nothing but the picture reaches the template. */
    private static String dataUri(String value, byte[] bytes) {
        return (value.startsWith(JPEG) ? JPEG : PNG) + Base64.getEncoder().encodeToString(bytes);
    }

    private static int whole(BigDecimal value, int min, int max, String what) {
        if (value == null) throw badRequest(what + " ontbreekt");
        int whole;
        try {
            whole = value.intValueExact();
        } catch (ArithmeticException notWhole) {
            throw badRequest(what + " moet een geheel getal zijn");
        }
        if (whole < min || whole > max) throw badRequest(what + " moet tussen " + min + " en " + max + " liggen");
        return whole;
    }

    /** A floor side in cm (up to two decimals), or null when not sent: the PDF then names no floor. */
    private static BigDecimal size(BigDecimal value, String what) {
        if (value == null) return null;
        if (value.signum() <= 0 || value.compareTo(BigDecimal.valueOf(400)) > 0) throw badRequest(what + " ongeldig");
        return value.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
    }
}
