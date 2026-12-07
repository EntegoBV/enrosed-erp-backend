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
 * customers, suppliers and prospects only, "tasks" for reminders. Newsletters and other automatic mail never ring.
 * Only phones that asked on this environment are rung (see WebPushNotifier.notifyDevices), and never a mail older
 * than a quarter of an hour: reading a mailbox in for the first time stays silent.
 */
@ApplicationScoped
public class InboxPush {
    private static final Logger LOG = Logger.getLogger(InboxPush.class);

    /** Fired by ThreadStore inside its transaction; heard here only once that transaction is in. */
    public record NewMail(long threadId, long messageId) {}

    @Inject WebPushNotifier push;
    @Inject InboxDirectory directory;
    @Inject InboxTasks tasks;
    @Inject InboxService inbox;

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
        String words = message.snippet == null ? "" : message.snippet.strip();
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
