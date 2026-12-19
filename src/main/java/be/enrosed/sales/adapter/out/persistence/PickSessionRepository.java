package be.enrosed.sales.adapter.out.persistence;

import be.enrosed.sales.application.PickSessions.Info;
import be.enrosed.sales.application.port.out.PickSessionStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
public class PickSessionRepository implements PickSessionStore {
    @Inject EntityManager em;
    @Inject ObjectMapper json;

    @Entity(name = "SalesPickSession")
    @Table(name = "sales_pick_session", uniqueConstraints = @UniqueConstraint(name = "uq_pick_order", columnNames = "linked_order_id"),
            indexes = @Index(name = "idx_pick_recent", columnList = "updated_at DESC"))
    public static class Head {
        @Id @Column(length = 36) public String id;
        @Column(length = 96, nullable = false) public String title;
        @Column(name = "updated_by", length = 200, nullable = false) public String updatedBy;
        @Column(name = "updated_at", nullable = false) public Instant updatedAt;
        public long revision;
        public int scanned;
        public int pieces;
        public int positions;
        public boolean archived;
        @Column(name = "linked_order_id") public Long linkedOrder;
        @Column(name = "linked_number", length = 200) public String linkedNumber;
        @Column(name = "customer_id") public Long customerId;
        @Column(name = "customer_name", columnDefinition = "text") public String customerName;
        @Column(columnDefinition = "text", nullable = false) public String payload;
    }

    @Entity(name = "SalesPickChange")
    @Table(name = "sales_pick_change", uniqueConstraints = @UniqueConstraint(name = "uq_pick_change", columnNames = {"session_id","revision"}))
    public static class Row {
        @Id @Column(name = "request_id", length = 36) public String requestId;
        @ManyToOne(fetch = FetchType.LAZY, optional = false)
        @JoinColumn(name = "session_id", nullable = false) public Head session;
        @Column(length = 12, nullable = false) public String action;
        public long revision;
        @Column(name = "unit_no") public int position;
        @Column(name = "product_id") public long productId;
        public int pieces;
        @Column(length = 14) public String code;
        @Column(length = 100, nullable = false) public String username;
        @Column(name = "recorded_at", nullable = false) public Instant recordedAt;
    }

    /** A history screen does not need the contents of every pallet. Empty untitled starts stay out of it. */
    @Override public List<Info> list() {
        return em.createQuery("""
                select p.id, p.title, p.updatedBy, p.updatedAt, p.revision, p.scanned, p.pieces, p.positions,
                       p.archived, p.linkedOrder, p.linkedNumber, p.customerId, p.customerName
                from SalesPickSession p where p.revision > 0 order by p.updatedAt desc, p.id
                """, Object[].class).getResultList().stream()
                .map(r -> new Info((String) r[0], (String) r[1], (String) r[2], (Instant) r[3], (long) r[4],
                        (int) r[5], (int) r[6], (int) r[7], (boolean) r[8], (Long) r[9], (String) r[10], (Long) r[11], (String) r[12]))
                .toList();
    }

    @Override public Optional<Session> read(String id, boolean lock) {
        Head h = em.find(Head.class, id, lock ? LockModeType.PESSIMISTIC_WRITE : LockModeType.NONE);
        if (h == null) return Optional.empty();
        try {
            return Optional.of(new Session(new Info(h.id, h.title, h.updatedBy, h.updatedAt, h.revision, h.scanned, h.pieces,
                    h.positions, h.archived, h.linkedOrder, h.linkedNumber, h.customerId, h.customerName),
                    json.readValue(h.payload, Contents.class)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Scansessie kon niet worden gelezen", e);
        }
    }

    @Override public Optional<Change> request(String requestId) {
        Row r = em.find(Row.class, requestId);
        return r == null ? Optional.empty() : Optional.of(new Change(r.requestId, em.getEntityManagerFactory()
                .getPersistenceUnitUtil().getIdentifier(r.session).toString(), r.action, r.revision, r.position, r.productId,
                r.pieces, r.code, r.username, r.recordedAt));
    }

    @Override public void save(Session session, Change change) {
        Info i = session.info();
        boolean start = i.revision() == 0;
        Head h = start ? new Head() : em.find(Head.class, i.id());
        h.id = i.id();
        h.title = i.title();
        h.updatedBy = i.by();
        h.updatedAt = i.at();
        h.revision = i.revision();
        h.scanned = i.scanned();
        h.pieces = i.pieces();
        h.positions = i.positions();
        h.archived = i.archived();
        h.linkedOrder = i.orderId();
        h.linkedNumber = i.orderNumber();
        h.customerId = i.customerId();
        h.customerName = i.customer();
        try {
            h.payload = json.writeValueAsString(session.contents());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Scansessie kon niet worden opgeslagen", e);
        }
        if (start) em.persist(h);
        Row row = new Row();
        row.requestId = change.requestId();
        row.session = h;
        row.action = change.action();
        row.revision = change.revision();
        row.position = change.position();
        row.productId = change.productId();
        row.pieces = change.pieces();
        row.code = change.code();
        row.username = change.actor();
        row.recordedAt = change.at();
        em.persist(row);
        em.flush();
    }
}
