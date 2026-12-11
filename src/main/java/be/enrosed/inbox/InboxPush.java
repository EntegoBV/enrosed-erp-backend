package be.enrosed.inbox;

import be.enrosed.push.PushEntities.PushSubscriptionEntity;
import be.enrosed.push.WebPushNotifier;
import be.enrosed.shared.BusinessRuleException;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.TransactionPhase;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * The mail app's notifications on the phones that asked for them in the mail app itself (/mail-sw.js, app MAIL):
 * new mail in a conversation, and a follow-up task whose hour has come. Emre, 2026-12-07: "als aparte web app
 * kunnen toevoegen op android en ios, met meldingen voor mail".
 *
 * Who hears what: a mailbox of the team rings everyone's phone, a private one only its owner's; a conversation given
 * to someone rings only theirs. Each phone says what it wants (prefs): "mail" for every conversation, "known" for
 * the relations only (customers, suppliers, prospects and the ERP's contacts), "tasks" for reminders and tasks a
 * colleague gives, "digest" for the weekday morning overview. A conversation a colleague gives to someone rings that
 * someone's phone. Newsletters and other automatic mail never ring, unless they come from a relation.
 * Only phones that asked on this environment are rung (see WebPushNotifier.notifyDevices), and never a mail older
 * than a quarter of an hour: reading a mailbox in for the first time stays silent.
 */
@ApplicationScoped
public class InboxPush {
    private static final Logger LOG = Logger.getLogger(InboxPush.class);

    /** Fired by ThreadStore inside its transaction; heard here only once that transaction is in. */
    public record NewMail(long threadId, long messageId) {}

    /** A task was given to a colleague by someone else (InboxTasks). */
    public record TaskAssigned(long taskId, String to, String by) {}

    /** A conversation was given to a colleague by someone else (InboxService.assign). */
    public record ThreadAssigned(long threadId, String to, String by) {}

    @Inject WebPushNotifier push;
    @Inject InboxDirectory directory;
    @Inject InboxTasks tasks;
    @Inject InboxService inbox;
    @Inject be.enrosed.shared.security.AdminIdentityProvider names;
    @Inject jakarta.persistence.EntityManager em;

    @ConfigProperty(name = "enrosed.inbox.push.enabled", defaultValue = "true")
    boolean enabled;

    void onNewMail(@Observes(during = TransactionPhase.AFTER_SUCCESS) NewMail event) {
        if (!enabled) return;
        /* Off the sync's thread: a slow database or push service never holds the next mailbox up. */
        CompletableFuture.runAsync(() -> {
            try {
                QuarkusTransaction.requiringNew().run(() -> newMail(event));
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: melding voor gesprek %d niet verstuurd (%s)", event.threadId(), failure.getClass().getSimpleName());
            }
        });
    }

    private void newMail(NewMail event) {
        InboxThreadEntity thread = InboxThreadEntity.findById(event.threadId());
        InboxMessageEntity message = InboxMessageEntity.findById(event.messageId());
        if (thread == null || message == null || !InboxThreadEntity.CONVERSATION.equals(thread.kind)) return;
        InboxMailboxEntity mailbox = InboxMailboxEntity.findById(thread.mailboxId);
        if (mailbox == null) return;
        InboxDirectory.Party party = thread.partyId == null ? null : directory.party(thread.partyType, thread.partyId);
        boolean known = party != null;
        String who = known ? party.name() : thread.counterpartName;
        String subject = message.subject == null || message.subject.isBlank() ? thread.subject : message.subject.strip();
        /* Round 9 (be-clean C6): the mail's own words, as its row says them (no earlier mail, no lone greeting). */
        String words = MailChain.preview(message.ownText != null ? ChatClean.rowText(message) : message.snippet,
                ChatClean.mayHoldEarlier(message));
        String body = cut(words.isEmpty() ? subject : subject + " — " + words, 180);
        boolean team = InboxMailboxEntity.TEAM.equals(mailbox.visibility);
        String owner = mailbox.ownerUsername;
        String assignee = thread.assignee;
        List<PushSubscriptionEntity> phones = phones(phone -> {
            Set<String> prefs = prefs(phone);
            if (!(prefs.contains("mail") || (known && prefs.contains("known")))) return false;
            if (assignee != null) return assignee.equalsIgnoreCase(phone.username);
            return team ? phone.username != null : owner.equalsIgnoreCase(phone.username);
        });
        push.notifyDevices(phones, "mail", cut(who, 80), body, "/mail/" + thread.id, "mail-" + thread.id);
    }

    void onTaskAssigned(@Observes(during = TransactionPhase.AFTER_SUCCESS) TaskAssigned event) {
        if (!enabled) return;
        CompletableFuture.runAsync(() -> {
            try {
                QuarkusTransaction.requiringNew().run(() -> {
                    InboxTaskEntity task = InboxTaskEntity.findById(event.taskId());
                    if (task == null || task.doneAt != null) return;
                    InboxDirectory.Party party = task.partyId == null ? null : directory.party(task.partyType, task.partyId);
                    List<PushSubscriptionEntity> phones = phones(phone -> prefs(phone).contains("tasks") && event.to().equalsIgnoreCase(phone.username));
                    push.notifyDevices(phones, "task", "Taak van " + names.displayNameFor(event.by()),
                            cut(party == null ? task.title : task.title + " — " + party.name(), 180), "/mail/opvolgen?taak=" + task.id, "task-" + task.id);
                });
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: melding voor taak %d niet verstuurd (%s)", event.taskId(), failure.getClass().getSimpleName());
            }
        });
    }

    void onThreadAssigned(@Observes(during = TransactionPhase.AFTER_SUCCESS) ThreadAssigned event) {
        if (!enabled) return;
        CompletableFuture.runAsync(() -> {
            try {
                QuarkusTransaction.requiringNew().run(() -> {
                    InboxThreadEntity thread = InboxThreadEntity.findById(event.threadId());
                    if (thread == null) return;
                    InboxDirectory.Party party = thread.partyId == null ? null : directory.party(thread.partyType, thread.partyId);
                    List<PushSubscriptionEntity> phones = phones(phone -> {
                        Set<String> prefs = prefs(phone);
                        return (prefs.contains("mail") || prefs.contains("known")) && event.to().equalsIgnoreCase(phone.username);
                    });
                    push.notifyDevices(phones, "mail", "Gesprek van " + names.displayNameFor(event.by()),
                            cut((party == null ? thread.counterpartName : party.name()) + " — " + thread.subject, 180), "/mail/" + thread.id, "mail-" + thread.id);
                });
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: melding voor gesprek %d niet verstuurd (%s)", event.threadId(), failure.getClass().getSimpleName());
            }
        });
    }

    /**
     * Weekday mornings: one banner per person with what waits today (open conversations that are theirs or nobody's,
     * and their tasks of today and earlier); nobody hears "nothing".
     */
    @Scheduled(identity = "inbox-morning-digest", cron = "{enrosed.inbox.push.digest.cron}", timeZone = "Europe/Brussels",
            concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void morning() {
        if (!enabled) return;
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                java.util.Map<String, List<PushSubscriptionEntity>> byUser = new java.util.HashMap<>();
                for (PushSubscriptionEntity phone : phones(phone -> phone.username != null && prefs(phone).contains("digest"))) {
                    byUser.computeIfAbsent(phone.username.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).add(phone);
                }
                java.time.LocalDate today = java.time.LocalDate.now(InboxService.ZONE);
                for (java.util.Map.Entry<String, List<PushSubscriptionEntity>> entry : byUser.entrySet()) {
                    String user = entry.getKey();
                    List<Long> boxes = inbox.visibleMailboxes(user).stream().map(box -> box.id).toList();
                    long open = boxes.isEmpty() ? 0 : em.createQuery("select count(t) from InboxThreadEntity t where t.mailboxId in :ids "
                                    + "and t.kind = 'CONVERSATION' and " + InboxThreadEntity.SHOWN
                                    + " and (t.state = 'OPEN' or (t.state = 'WAITING' and t.followUpOn <= :today)) "
                                    + "and (t.assignee = :me or t.assignee is null)", Long.class)
                            .setParameter("ids", boxes).setParameter("today", today).setParameter("me", user).getSingleResult();
                    long due = tasks.dueCount(user);
                    if (open == 0 && due == 0) continue;
                    List<String> parts = new ArrayList<>();
                    if (open > 0) parts.add(open == 1 ? "1 gesprek open" : open + " gesprekken open");
                    if (due > 0) parts.add(due == 1 ? "1 taak voor vandaag" : due + " taken voor vandaag");
                    push.notifyDevices(entry.getValue(), "digest", "Vandaag", String.join(" · ", parts), due > 0 ? "/mail/opvolgen" : "/mail", "digest");
                }
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: ochtendoverzicht niet verstuurd (%s)", failure.getClass().getSimpleName());
        }
    }

    /** Every minute: the tasks whose hour has come ring the phone of who does them (everyone's when nobody does). */
    @Scheduled(identity = "inbox-task-reminders", every = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void remind() {
        if (!enabled) return;
        List<InboxTaskEntity> due;
        try {
            due = tasks.takeDueReminders();
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: herinneringen niet gelezen (%s)", failure.getClass().getSimpleName());
            return;
        }
        for (InboxTaskEntity task : due) {
            try {
                QuarkusTransaction.requiringNew().run(() -> {
                    InboxDirectory.Party party = task.partyId == null ? null : directory.party(task.partyType, task.partyId);
                    String body = cut(party == null ? task.title : task.title + " — " + party.name(), 180);
                    List<PushSubscriptionEntity> phones = phones(phone -> prefs(phone).contains("tasks") && phone.username != null
                            && (task.assignee == null || task.assignee.equalsIgnoreCase(phone.username)));
                    push.notifyDevices(phones, "task", "Opvolgen", body, "/mail/opvolgen?taak=" + task.id, "task-" + task.id);
                });
            } catch (RuntimeException failure) {
                LOG.warnf("Inbox: herinnering voor taak %d niet verstuurd (%s)", task.id, failure.getClass().getSimpleName());
            }
        }
    }

    /** "Testmelding": one banner on the phone that asks, to see that it works. */
    public void test(String endpoint) {
        String me = inbox.me();
        QuarkusTransaction.requiringNew().run(() -> {
            List<PushSubscriptionEntity> phones = phones(phone -> phone.endpoint.equals(endpoint)
                    && (phone.username == null || phone.username.equalsIgnoreCase(me)));
            if (phones.isEmpty()) throw new BusinessRuleException("Zet de meldingen op dit toestel eerst aan.");
            push.notifyDevices(phones, "mail-test", "Testmelding", "Zo ziet een nieuwe mail eruit op dit toestel.", "/mail", "mail-test");
        });
    }

    /** The mail app's phones of this environment that pass the question. */
    private static List<PushSubscriptionEntity> phones(Predicate<PushSubscriptionEntity> wanted) {
        List<PushSubscriptionEntity> found = new ArrayList<>();
        for (PushSubscriptionEntity phone : PushSubscriptionEntity.<PushSubscriptionEntity>list(
                "app = ?1 and environment = ?2", WebPushNotifier.APP_MAIL, WebPushNotifier.environment())) {
            if (wanted.test(phone)) found.add(phone);
        }
        return found;
    }

    private static Set<String> prefs(PushSubscriptionEntity phone) {
        if (phone.prefs == null || phone.prefs.isBlank()) return Set.of();
        Set<String> words = new java.util.HashSet<>();
        for (String word : phone.prefs.toLowerCase(Locale.ROOT).split("[,\\s]+")) if (!word.isEmpty()) words.add(word);
        return words;
    }

    private static String cut(String value, int max) {
        if (value == null) return "";
        String line = ThreadStore.oneLine(value);
        return line.length() <= max ? line : line.substring(0, max - 1) + "…";
    }
}
