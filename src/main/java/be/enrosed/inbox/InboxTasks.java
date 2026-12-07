package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import be.enrosed.shared.security.AdminIdentityProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import static be.enrosed.inbox.CrmDtos.Task;
import static be.enrosed.inbox.CrmDtos.TaskInput;
import static be.enrosed.inbox.CrmDtos.TaskPage;

/**
 * Follow-up tasks ("Opvolgen"): call back, send a sample, ask after a quote. A task may hang on a party, on a
 * conversation and on a sales document; it has a day, maybe an hour (24-hour "HH:mm"), and someone who does it.
 * The whole team sees every task; "mine" is what is given to me, or what I wrote and gave to nobody.
 */
@ApplicationScoped
public class InboxTasks {
    private static final Pattern TIME = Pattern.compile("^([01]\\d|2[0-3]):[0-5]\\d$");
    private static final Pattern SOURCE = Pattern.compile("^[A-Z][A-Z_]{1,23}$");
    private static final int DONE_SHOWN = 60;
    /** A task with a day but no hour reminds at this hour. */
    static final LocalTime DEFAULT_HOUR = LocalTime.of(9, 0);

    @Inject InboxService inbox;
    @Inject InboxDirectory directory;
    @Inject AdminIdentityProvider names;
    @Inject EntityManager em;
    @Inject jakarta.enterprise.event.Event<InboxPush.TaskAssigned> assigned;

    @Transactional
    public TaskPage list(String view, String owner, String partyType, Long partyId, Long threadId) {
        String me = inbox.me();
        boolean done = "DONE".equalsIgnoreCase(view == null ? "" : view.strip());
        StringBuilder hql = new StringBuilder("from InboxTaskEntity t where t.doneAt is " + (done ? "not null" : "null"));
        Map<String, Object> parameters = new HashMap<>();
        if ("ME".equalsIgnoreCase(owner == null ? "" : owner.strip())) {
            hql.append(" and ").append(mine());
            parameters.put("me", me);
        }
        if (partyType != null && !partyType.isBlank()) {
            if (partyId == null) throw new BusinessRuleException("Geef ook de relatie op.");
            hql.append(" and t.partyType = :partyType and t.partyId = :partyId");
            parameters.put("partyType", InboxService.partyType(partyType));
            parameters.put("partyId", partyId);
        }
        if (threadId != null) {
            hql.append(" and t.threadId = :threadId");
            parameters.put("threadId", threadId);
        }
        hql.append(done ? " order by t.doneAt desc, t.id desc"
                : " order by case when t.dueOn is null then 1 else 0 end, t.dueOn, case when t.dueTime is null then 1 else 0 end, t.dueTime, t.id");
        var query = em.createQuery(hql.toString(), InboxTaskEntity.class);
        parameters.forEach(query::setParameter);
        List<InboxTaskEntity> rows = query.setMaxResults(done ? DONE_SHOWN : 500).getResultList();
        LocalDate today = LocalDate.now(InboxService.ZONE);
        return new TaskPage(dtos(rows, me), count(me, "t.dueOn < :today", today), count(me, "t.dueOn = :today", today));
    }

    private static String mine() {
        return "(t.assignee = :me or (t.assignee is null and t.createdBy = :me))";
    }

    private long count(String me, String condition, LocalDate today) {
        return em.createQuery("select count(t) from InboxTaskEntity t where t.doneAt is null and " + mine() + " and " + condition,
                Long.class).setParameter("me", me).setParameter("today", today).getSingleResult();
    }

    /** My open tasks of today and earlier: the number beside Opvolgen. */
    long dueCount(String me) {
        return count(me, "t.dueOn <= :today", LocalDate.now(InboxService.ZONE));
    }

    /** Changes when a task or a note is written, changed or removed: part of the screens' change token. */
    String changeMark() {
        Object[] tasks = (Object[]) em.createQuery("select count(t), max(t.updatedAt) from InboxTaskEntity t").getSingleResult();
        Object[] notes = (Object[]) em.createQuery("select count(n), max(n.id), max(n.updatedAt) from InboxNoteEntity n").getSingleResult();
        return tasks[0] + ":" + tasks[1] + ":" + notes[0] + ":" + notes[1] + ":" + notes[2];
    }

    /** The tasks of one conversation, open and done, oldest first; the caller has checked the conversation. */
    List<Task> ofThread(long threadId, String me) {
        return dtos(InboxTaskEntity.<InboxTaskEntity>find("threadId = ?1 order by createdAt, id", threadId).page(0, 30).list(), me);
    }

    List<Task> openOfParty(String type, long id, String me) {
        return dtos(InboxTaskEntity.list("partyType = ?1 and partyId = ?2 and doneAt is null order by "
                + "case when dueOn is null then 1 else 0 end, dueOn, id", type, id), me);
    }

    /** A party's finished tasks before a moment, newest first (its timeline). */
    List<Task> doneOfParty(String type, long id, Instant before, int limit, String me) {
        return dtos(InboxTaskEntity.<InboxTaskEntity>find("partyType = ?1 and partyId = ?2 and doneAt is not null and doneAt < ?3 "
                + "order by doneAt desc, id desc", type, id, before).page(0, limit).list(), me);
    }

    @Transactional
    public Task create(TaskInput input) {
        String me = inbox.me();
        if (input == null) throw new BusinessRuleException("Geef de taak een naam.");
        Instant now = Instant.now();
        InboxTaskEntity row = new InboxTaskEntity();
        row.title = title(input.title());
        row.detail = detail(input.detail());
        row.dueOn = input.dueOn();
        row.dueTime = time(input.dueTime(), row.dueOn);
        row.assignee = assignee(input.assignee(), me);
        if (input.threadId() != null) {
            InboxThreadEntity thread = inbox.visibleThread(input.threadId(), me);
            row.threadId = thread.id;
            row.partyType = thread.partyType;
            row.partyId = thread.partyId;
        }
        if (input.documentId() != null) {
            List<?> found = em.createNativeQuery("select customerid from sales_order where id = :id and deleted_at is null")
                    .setParameter("id", input.documentId()).getResultList();
            if (found.isEmpty()) throw new BusinessRuleException("Dit document bestaat niet meer.");
            row.documentId = input.documentId();
            if (row.partyId == null && found.get(0) instanceof Number customer) {
                row.partyType = InboxDirectory.CUSTOMER;
                row.partyId = customer.longValue();
            }
        }
        if (input.partyType() != null && !input.partyType().isBlank()) {
            String type = InboxService.partyType(input.partyType());
            if (input.partyId() == null || directory.party(type, input.partyId()) == null) {
                throw new BusinessRuleException("Deze relatie bestaat niet meer.");
            }
            row.partyType = type;
            row.partyId = input.partyId();
        }
        String source = input.source() == null || input.source().isBlank() ? InboxTaskEntity.MANUAL
                : input.source().strip().toUpperCase(Locale.ROOT);
        if (!SOURCE.matcher(source).matches()) throw new BusinessRuleException("Onbekende herkomst van de taak.");
        row.source = source;
        row.createdBy = me;
        row.createdAt = now;
        row.updatedAt = now;
        row.persist();
        /* A task given to a colleague: their phone hears it once this is stored. */
        if (row.assignee != null && !row.assignee.equals(me)) assigned.fire(new InboxPush.TaskAssigned(row.id, row.assignee, me));
        return dtos(List.of(row), me).get(0);
    }

    /** Changes only what the patch names: title, detail, dueOn, dueTime, assignee, done. */
    @Transactional
    public Task update(long id, Map<String, Object> patch) {
        String me = inbox.me();
        InboxTaskEntity row = InboxTaskEntity.findById(id);
        if (row == null) throw new NotFoundException("Taak", id);
        if (patch == null) patch = Map.of();
        LocalDate dueBefore = row.dueOn;
        String timeBefore = row.dueTime;
        String assigneeBefore = row.assignee;
        if (patch.containsKey("title")) row.title = title(text(patch.get("title")));
        if (patch.containsKey("detail")) row.detail = detail(text(patch.get("detail")));
        if (patch.containsKey("dueOn")) row.dueOn = date(patch.get("dueOn"));
        if (patch.containsKey("dueTime") || patch.containsKey("dueOn")) {
            row.dueTime = time(patch.containsKey("dueTime") ? text(patch.get("dueTime")) : row.dueTime, row.dueOn);
        }
        if (patch.containsKey("assignee")) {
            Object value = patch.get("assignee");
            row.assignee = value == null || text(value).isBlank() ? null : assignee(text(value), me);
        }
        if (patch.containsKey("done")) {
            boolean done = Boolean.TRUE.equals(patch.get("done"));
            if (done && row.doneAt == null) {
                row.doneAt = Instant.now();
                row.doneBy = me;
            } else if (!done) {
                row.doneAt = null;
                row.doneBy = null;
            }
        }
        if (!Objects.equals(dueBefore, row.dueOn) || !Objects.equals(timeBefore, row.dueTime)) row.remindedAt = null;
        if (row.assignee != null && !row.assignee.equals(assigneeBefore) && !row.assignee.equals(me) && row.doneAt == null) {
            assigned.fire(new InboxPush.TaskAssigned(row.id, row.assignee, me));
        }
        row.updatedAt = Instant.now();
        return dtos(List.of(row), me).get(0);
    }

    @Transactional
    public void delete(long id) {
        InboxTaskEntity row = InboxTaskEntity.findById(id);
        if (row == null) throw new NotFoundException("Taak", id);
        row.delete();
    }

    /**
     * The tasks whose hour has come and that nobody was reminded of: today's tasks whose hour (09:00 without one) has
     * passed. Marks them reminded; the caller sends.
     */
    @Transactional
    public List<InboxTaskEntity> takeDueReminders() {
        ZonedDateTime now = ZonedDateTime.now(InboxService.ZONE);
        List<InboxTaskEntity> due = new ArrayList<>();
        for (InboxTaskEntity row : InboxTaskEntity.<InboxTaskEntity>list(
                "doneAt is null and remindedAt is null and dueOn = ?1", now.toLocalDate())) {
            LocalTime hour = row.dueTime == null ? DEFAULT_HOUR : LocalTime.parse(row.dueTime);
            if (now.toLocalTime().isBefore(hour)) continue;
            row.remindedAt = now.toInstant();
            due.add(row);
        }
        return due;
    }

    /* ------------------------------------------------------------ shapes */

    @SuppressWarnings("unchecked")
    List<Task> dtos(List<InboxTaskEntity> rows, String me) {
        if (rows.isEmpty()) return List.of();
        Map<Long, String> subjects = new HashMap<>();
        List<Long> threadIds = rows.stream().map(row -> row.threadId).filter(Objects::nonNull).distinct().toList();
        if (!threadIds.isEmpty()) {
            List<Long> boxes = inbox.visibleMailboxes(me).stream().map(box -> box.id).toList();
            if (!boxes.isEmpty()) {
                for (InboxThreadEntity thread : InboxThreadEntity.<InboxThreadEntity>list("id in ?1 and mailboxId in ?2", threadIds, boxes)) {
                    subjects.put(thread.id, thread.subject);
                }
            }
        }
        Map<Long, String> numbers = new HashMap<>();
        List<Long> documentIds = rows.stream().map(row -> row.documentId).filter(Objects::nonNull).distinct().toList();
        if (!documentIds.isEmpty()) {
            for (Object[] row : (List<Object[]>) em.createNativeQuery(
                    "select id, number from sales_order where id in (:ids) and deleted_at is null").setParameter("ids", documentIds).getResultList()) {
                numbers.put(((Number) row[0]).longValue(), (String) row[1]);
            }
        }
        LocalDate today = LocalDate.now(InboxService.ZONE);
        List<Task> tasks = new ArrayList<>(rows.size());
        for (InboxTaskEntity row : rows) {
            InboxDtos.Party party = null;
            if (row.partyType != null && row.partyId != null) {
                InboxDirectory.Party found = directory.party(row.partyType, row.partyId);
                if (found != null) party = new InboxDtos.Party(found.type(), found.id(), found.name());
            }
            /* A conversation the caller may not see gives neither its subject nor a way in. */
            Long threadId = row.threadId != null && subjects.containsKey(row.threadId) ? row.threadId : null;
            Long documentId = row.documentId != null && numbers.containsKey(row.documentId) ? row.documentId : null;
            tasks.add(new Task(row.id, row.title, row.detail, row.dueOn, row.dueTime, row.assignee,
                    row.assignee == null ? null : names.displayNameFor(row.assignee), party, threadId,
                    threadId == null ? null : subjects.get(threadId), documentId,
                    documentId == null ? null : numbers.get(documentId), row.source, names.displayNameFor(row.createdBy),
                    row.createdAt, row.doneAt, row.doneBy == null ? null : names.displayNameFor(row.doneBy), due(row, today)));
        }
        return tasks;
    }

    private static String due(InboxTaskEntity row, LocalDate today) {
        if (row.doneAt != null) return "DONE";
        if (row.dueOn == null) return "NONE";
        if (row.dueOn.isBefore(today)) return "OVERDUE";
        if (row.dueOn.equals(today)) return "TODAY";
        return row.dueOn.isAfter(today.plusDays(7)) ? "LATER" : "SOON";
    }

    private static String title(String value) {
        String title = value == null ? "" : ThreadStore.oneLine(ThreadStore.safe(value));
        if (title.isEmpty()) throw new BusinessRuleException("Geef de taak een naam.");
        if (title.length() > 300) throw new BusinessRuleException("De naam van een taak mag hoogstens 300 tekens lang zijn.");
        return title;
    }

    private static String detail(String value) {
        if (value == null || value.isBlank()) return null;
        String detail = ThreadStore.safe(value).strip();
        if (detail.length() > 5_000) throw new BusinessRuleException("De toelichting mag hoogstens 5.000 tekens lang zijn.");
        return detail;
    }

    private static String time(String value, LocalDate day) {
        if (value == null || value.isBlank() || day == null) return null;
        String time = value.strip();
        if (!TIME.matcher(time).matches()) throw new BusinessRuleException("Geef het uur als 14:30.");
        return time;
    }

    private String assignee(String value, String me) {
        if (value == null || value.isBlank()) return me;
        String username = value.strip().toLowerCase(Locale.ROOT);
        if (!names.isStaffUsername(username)) throw new BusinessRuleException("Deze collega bestaat niet.");
        return username;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static LocalDate date(Object value) {
        if (value == null || String.valueOf(value).isBlank()) return null;
        try {
            return LocalDate.parse(String.valueOf(value).strip());
        } catch (DateTimeParseException invalid) {
            throw new BusinessRuleException("Geef de dag als 2026-12-31.");
        }
    }
}
