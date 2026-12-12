package be.enrosed.sales.application;

import be.enrosed.sales.application.port.out.SalesLoadRecordStore;
import be.enrosed.sales.domain.SalesOrder;
import be.enrosed.sales.domain.SalesOrderLine;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.ActorRef;
import be.enrosed.shared.security.CurrentActor;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The laadindeling (load record) of a sales document (2026-12-10, Emre: "manueel op dat scherm aanduiden
 * welke product op welke pallet is terechtgekomen ... daar moeten we de 3D ook kunnen bewaren"): what was
 * really loaded on which pallet or kar, with the 3D placement when it came from the 3D.
 *
 * <p>It is a record of the loading, never part of the sale: saving, changing or wiping it never touches the
 * order, its version, lines, hand pallets, freight, pricing or any stored document, and it writes no order
 * history. So it is allowed in every status, also on an accepted, invoiced or paid document. The pakbon
 * prints it before the hand pallets and the automatic layout (QuoteService.packingSlip).</p>
 *
 * <p>Concurrency: a save row-locks the sales order (no write) and, when the client sends
 * {@code baseSavedAt}, refuses with 409 when the stored record is not the one the screen started from.</p>
 */
@ApplicationScoped
public class SalesLoadRecords {

    public static final int MAX_UNITS = 300;
    public static final int MAX_BOXES = 3000;
    public static final int MAX_CARTONS = 100_000;
    public static final int MAX_HEIGHT_CM = 400;
    public static final int MAX_LABEL = 80;
    public static final int MAX_TYPE = 60;
    public static final int MAX_PAYLOAD = 2_000_000;
    public static final int MAX_SAVED_BY = 200;
    /** The 3D works in centimetres around the carrier: nothing real lies a metre away from it. */
    public static final BigDecimal MAX_COORDINATE = BigDecimal.valueOf(1000);
    private static final BigDecimal MAX_BOX_ID = BigDecimal.valueOf(1_000_000_000L);
    private static final Set<String> UPS = Set.of("h", "w", "l");

    public static final String CHANGED = "De laadindeling is intussen gewijzigd. Open ze opnieuw.";

    /* ---- what the API answers and the payload stores --------------------------------------------- */

    /** One omdoos in the 3D (the ERP's BuilderBox): key is its productId, up its standing side, turned a quarter turn. */
    public record Box(long id, long key, double x, double y, double z, String up, boolean turned) {}

    public record Item(long productId, int cartons) {}

    /** One pallet or kar as loaded; {@code boxes} null when the unit was marked in the list, not laid in 3D. */
    public record Unit(String label, String type, Integer heightCm, List<Item> items, List<Box> boxes) {
        public Unit {
            items = items == null ? List.of() : List.copyOf(items);
            boxes = boxes == null ? null : List.copyOf(boxes);
        }
    }

    /** GET / PUT answer. {@code savedAt} is an ISO instant, the value to send back as {@code baseSavedAt}. */
    public record View(List<Unit> units, String savedAt, String savedBy) {}

    /** The stored JSON. */
    public record Payload(List<Unit> units) {}

    /* ---- what the client sends ------------------------------------------------------------------- */

    /** Numbers arrive as BigDecimal so "2.5 omdozen" is refused instead of silently cut to 2. */
    public record BoxInput(BigDecimal id, BigDecimal key, BigDecimal x, BigDecimal y, BigDecimal z,
                           String up, Boolean turned) {}

    public record ItemInput(BigDecimal productId, BigDecimal cartons) {}

    public record UnitInput(String label, String type, BigDecimal heightCm, List<ItemInput> items,
                            List<BoxInput> boxes) {}

    /**
     * PUT body. {@code baseSavedAt} omitted skips the check; given (null included) it must name the record the
     * screen started from: null = "there was none".
     */
    public static final class SaveRequest {
        public List<UnitInput> units;
        private String baseSavedAt;
        private boolean baseGiven;

        public SaveRequest() {}

        public SaveRequest(List<UnitInput> units) {
            this.units = units;
        }

        @JsonProperty("baseSavedAt")
        public void setBaseSavedAt(String value) {
            this.baseSavedAt = value;
            this.baseGiven = true;
        }

        public String baseSavedAt() {
            return baseSavedAt;
        }

        public boolean baseGiven() {
            return baseGiven;
        }
    }

    @Inject SalesLoadRecordStore store;
    @Inject SalesOrderService salesOrders;
    @Inject CurrentActor currentActor;
    @Inject ObjectMapper json;

    /** The stored laadindeling, empty when none (or when its JSON can no longer be read). */
    public Optional<View> find(long orderId) {
        return store.find(orderId).flatMap(this::view);
    }

    /** GET: the order must exist (404); a credit note never has one. */
    public Optional<View> get(long orderId) {
        salesOrders.get(orderId);
        return find(orderId);
    }

    /**
     * PUT: validates and stores the laadindeling, or deletes it when no unit with contents is left
     * (answers empty then).
     */
    @Transactional
    public Optional<View> save(long orderId, SaveRequest request) {
        SalesOrder order = salesOrders.get(orderId);
        if (order.isCreditNote()) throw badRequest("Een creditnota heeft geen pakbon");
        if (request == null) throw badRequest("De laadindeling ontbreekt");
        List<Unit> units = validate(order, request.units);
        if (!store.lockOrder(orderId)) throw new NotFoundException("Verkooporder", orderId);
        var current = store.find(orderId);
        if (request.baseGiven()) requireBase(current.map(SalesLoadRecordStore.Stored::savedAt).orElse(null),
                request.baseSavedAt());
        if (units.isEmpty()) {
            store.delete(orderId);
            return Optional.empty();
        }
        String payload;
        try {
            payload = json.writeValueAsString(new Payload(units));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Laadindeling niet te bewaren", e);
        }
        if (payload.length() > MAX_PAYLOAD) throw badRequest("De laadindeling is te groot om te bewaren");
        /* Milliseconds: what the database keeps and the screen sends back compare exactly. */
        Instant savedAt = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        if (current.isPresent() && !savedAt.isAfter(current.get().savedAt()))
            savedAt = current.get().savedAt().plusMillis(1);
        String savedBy = savedBy();
        store.save(new SalesLoadRecordStore.Stored(orderId, payload, savedAt, savedBy));
        return Optional.of(new View(units, savedAt.toString(), savedBy));
    }

    /** DELETE: wipes the laadindeling; nothing else changes. */
    @Transactional
    public void delete(long orderId) {
        SalesOrder order = salesOrders.get(orderId);
        if (order.isCreditNote()) throw badRequest("Een creditnota heeft geen pakbon");
        if (!store.lockOrder(orderId)) throw new NotFoundException("Verkooporder", orderId);
        store.delete(orderId);
    }

    /* ---- rules ----------------------------------------------------------------------------------- */

    private static void requireBase(Instant stored, String base) {
        if (base == null || base.isBlank()) {
            if (stored != null) throw changed();
            return;
        }
        Instant expected;
        try {
            expected = Instant.parse(base.strip());
        } catch (DateTimeParseException e) {
            throw badRequest("baseSavedAt is geen geldig tijdstip");
        }
        if (stored == null || !stored.equals(expected)) throw changed();
    }

    List<Unit> validate(SalesOrder order, List<UnitInput> input) {
        if (input == null) throw badRequest("De laadindeling heeft geen lijst met pallets");
        boolean kar = order.onKar();
        String word = kar ? "Kar" : "Pallet";
        if (input.size() > MAX_UNITS)
            throw badRequest("Een laadindeling telt hoogstens " + MAX_UNITS + (kar ? " karren" : " pallets"));
        Set<Long> onOrder = new HashSet<>();
        for (SalesOrderLine line : order.lines()) if (line.productId() != null) onOrder.add(line.productId());

        List<Unit> units = new ArrayList<>();
        for (UnitInput unit : input) {
            if (unit == null || unit.items() == null || unit.items().isEmpty()) continue;
            String label = unit.label() == null ? "" : unit.label().strip();
            if (label.isEmpty()) label = word + " " + (units.size() + 1);
            if (label.length() > MAX_LABEL)
                throw badRequest("De naam van een " + word.toLowerCase() + " mag hoogstens " + MAX_LABEL + " tekens hebben");
            String type = unit.type() == null || unit.type().isBlank() ? null : unit.type().strip();
            if (type != null && type.length() > MAX_TYPE)
                throw badRequest(label + ": het type mag hoogstens " + MAX_TYPE + " tekens hebben");
            Integer height = null;
            if (unit.heightCm() != null) {
                /* The 3D's top is a measured figure (182.4): whole centimetres, rounded up, as the pallet stands. */
                Integer value = unit.heightCm().signum() <= 0 ? null
                        : wholeNumber(unit.heightCm().setScale(0, java.math.RoundingMode.CEILING), 1, MAX_HEIGHT_CM);
                if (value == null) throw badRequest(label + ": de hoogte moet tussen 1 en "
                        + MAX_HEIGHT_CM + " cm liggen");
                height = value;
            }

            Map<Long, Integer> cartons = new LinkedHashMap<>();
            for (ItemInput item : unit.items()) {
                if (item == null || item.productId() == null) throw badRequest(label + ": een product zonder id");
                Long productId = wholeId(item.productId());
                if (productId == null || !onOrder.contains(productId))
                    throw badRequest(label + ": product " + item.productId().toPlainString() + " staat niet op deze order");
                Integer count = item.cartons() == null ? null : wholeNumber(item.cartons(), 1, MAX_CARTONS);
                if (count == null) throw badRequest(label + ": het aantal omdozen moet een heel getal zijn, van 1 tot "
                        + MAX_CARTONS);
                if (cartons.putIfAbsent(productId, count) != null)
                    throw badRequest(label + ": product " + productId + " staat er twee keer op");
            }
            List<Item> items = new ArrayList<>();
            cartons.forEach((productId, count) -> items.add(new Item(productId, count)));
            units.add(new Unit(label, type, height, items, boxes(label, unit.boxes(), cartons)));
        }
        return units;
    }

    private static List<Box> boxes(String label, List<BoxInput> input, Map<Long, Integer> cartons) {
        if (input == null) return null;
        if (input.size() > MAX_BOXES)
            throw badRequest(label + ": hoogstens " + MAX_BOXES + " omdozen in de 3D-plaatsing");
        Set<Long> ids = new HashSet<>();
        Map<Long, Integer> perKey = new HashMap<>();
        List<Box> boxes = new ArrayList<>(input.size());
        for (BoxInput box : input) {
            if (box == null) throw badRequest(label + ": de 3D-plaatsing is ongeldig");
            Long id = box.id() == null ? null : wholeId(box.id());
            if (id == null || box.id().compareTo(MAX_BOX_ID) > 0 || !ids.add(id))
                throw badRequest(label + ": de 3D-plaatsing is ongeldig (doos-id)");
            Long key = box.key() == null ? null : wholeId(box.key());
            if (key == null || !cartons.containsKey(key))
                throw badRequest(label + ": een omdoos in de 3D-plaatsing hoort bij geen product van deze pallet");
            if (!coordinate(box.x()) || !coordinate(box.y()) || !coordinate(box.z()))
                throw badRequest(label + ": de 3D-plaatsing is ongeldig (positie)");
            String up = box.up() == null ? null : box.up().strip();
            if (up == null || !UPS.contains(up)) throw badRequest(label + ": de 3D-plaatsing is ongeldig (stand)");
            perKey.merge(key, 1, Integer::sum);
            boxes.add(new Box(id, key, box.x().doubleValue(), box.y().doubleValue(), box.z().doubleValue(), up,
                    Boolean.TRUE.equals(box.turned())));
        }
        for (var entry : cartons.entrySet()) {
            int placed = perKey.getOrDefault(entry.getKey(), 0);
            if (placed != entry.getValue())
                throw badRequest(label + ": de 3D-plaatsing telt " + placed + " omdozen van product " + entry.getKey()
                        + ", de lijst " + entry.getValue());
        }
        return boxes;
    }

    private static boolean coordinate(BigDecimal value) {
        return value != null && value.abs().compareTo(MAX_COORDINATE) <= 0;
    }

    /** A whole number within the bounds, else null ("3.0" counts as 3). */
    private static Integer wholeNumber(BigDecimal value, int min, int max) {
        if (value == null || value.signum() != 0 && value.stripTrailingZeros().scale() > 0) return null;
        if (value.compareTo(BigDecimal.valueOf(min)) < 0 || value.compareTo(BigDecimal.valueOf(max)) > 0) return null;
        return value.intValue();
    }

    /** A positive whole id, else null. */
    private static Long wholeId(BigDecimal value) {
        if (value == null || value.signum() < 0 || value.signum() != 0 && value.stripTrailingZeros().scale() > 0)
            return null;
        if (value.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) return null;
        return value.longValue();
    }

    private Optional<View> view(SalesLoadRecordStore.Stored stored) {
        try {
            Payload payload = json.readValue(stored.payload(), Payload.class);
            List<Unit> units = payload == null || payload.units() == null ? List.of()
                    : payload.units().stream().filter(Objects::nonNull).toList();
            return Optional.of(new View(units, stored.savedAt() == null ? null : stored.savedAt().toString(),
                    stored.savedBy()));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    private String savedBy() {
        ActorRef actor = currentActor == null ? ActorRef.SYSTEM : currentActor.current();
        String name = actor.displayName() != null && !actor.displayName().isBlank() ? actor.displayName() : actor.username();
        if (name == null || name.isBlank()) return null;
        name = name.strip();
        return name.length() > MAX_SAVED_BY ? name.substring(0, MAX_SAVED_BY) : name;
    }

    static BadRequestException badRequest(String message) {
        return new BadRequestException(message, Response.status(Response.Status.BAD_REQUEST)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(Map.of("status", 400, "message", message, "timestamp", Instant.now().toString()))
                .build());
    }

    private static WebApplicationException changed() {
        return new WebApplicationException(CHANGED, Response.status(Response.Status.CONFLICT)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(Map.of("status", 409, "code", "LOAD_RECORD_CHANGED", "message", CHANGED,
                        "timestamp", Instant.now().toString()))
                .build());
    }
}
