package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static be.enrosed.inbox.CrmDtos.RenderedTemplate;
import static be.enrosed.inbox.CrmDtos.Template;
import static be.enrosed.inbox.CrmDtos.TemplateInput;

/**
 * The answers staff send often ("Sjablonen"). A template is one text, written in Dutch (Emre, 2026-12-07: "Die
 * sjablonen met al die talen lijst is ook raar"): used in a chat it is put in the other side's language by the fast
 * model, once per language, and that translation stays with the template until its text changes. A conversation
 * offers the ones about its topic first; the screen fills in {naam}, {bedrijf}, {nummer} and {ik}. The first time
 * anyone asks, a starting set is written (with its French, English and German texts as kept translations, in the
 * formal voice of the ERP's own mails); after that the list is the team's: what they remove stays removed.
 *
 * Before round 7 every language was a row of its own. Those rows are joined once, at start-up (collapse).
 */
@ApplicationScoped
public class InboxTemplates {
    private static final Logger LOG = Logger.getLogger(InboxTemplates.class);
    /** Not a topic a mail can have: the answer that asks after a quote, offered by the follow-up proposals. */
    public static final String REMINDER = "REMINDER";
    private static final Set<String> TOPICS = Set.of(InboxInsights.QUOTE, InboxInsights.ORDER, InboxInsights.INVOICE,
            InboxInsights.DELIVERY, InboxInsights.COMPLAINT, InboxInsights.SAMPLE, REMINDER);
    private static final int MAX_TEMPLATES = 200;
    private static final String DUTCH = "nl";
    /** inbox_setting: the rows per language were joined into one row per template. */
    static final String COLLAPSED = "templates_collapsed";

    @Inject InboxService inbox;
    @Inject InboxAi ai;
    @Inject ObjectMapper json;

    @Transactional
    public List<Template> list() {
        seedOnce();
        return InboxTemplateEntity.<InboxTemplateEntity>list("order by position, id").stream().map(InboxTemplates::dto).toList();
    }

    @Transactional
    public Template create(TemplateInput input) {
        if (input == null) throw new BusinessRuleException("Geef het sjabloon een naam en een tekst.");
        if (InboxTemplateEntity.count() >= MAX_TEMPLATES) throw new BusinessRuleException("Er zijn al 200 sjablonen. Ruim er eerst enkele op.");
        InboxTemplateEntity row = new InboxTemplateEntity();
        row.title = title(input.title());
        /* One text for every language: a language in the input is not kept. */
        row.language = null;
        row.topic = topic(input.topic());
        row.body = body(input.body());
        Integer last = InboxTemplateEntity.getEntityManager()
                .createQuery("select max(t.position) from InboxTemplateEntity t", Integer.class).getSingleResult();
        row.position = last == null ? 1 : last + 1;
        row.createdBy = inbox.me();
        row.updatedAt = Instant.now();
        row.persist();
        return dto(row);
    }

    @Transactional
    public Template update(long id, TemplateInput input) {
        InboxTemplateEntity row = InboxTemplateEntity.findById(id);
        if (row == null) throw new NotFoundException("Sjabloon", id);
        if (input == null) return dto(row);
        if (input.title() != null) row.title = title(input.title());
        if (input.body() != null) {
            String body = body(input.body());
            /* Another text: what was kept of the old one in other languages no longer says the same. */
            if (!body.equals(row.body)) row.translations = null;
            row.body = body;
        }
        /* The topic is part of every save from the form: empty means "elk onderwerp". A language in the input is not kept. */
        row.topic = topic(input.topic());
        row.updatedAt = Instant.now();
        return dto(row);
    }

    @Transactional
    public void delete(long id) {
        if (!InboxTemplateEntity.deleteById(id)) throw new NotFoundException("Sjabloon", id);
    }

    /* ---------------------------------------------------- in another language */

    /**
     * A template's text in a language: as written when Dutch is asked or the server has no key for Claude, the
     * translation kept earlier, else one made now on the fast route and kept. Claude is asked outside any
     * transaction; a question that fails says why in Dutch, like every other one.
     */
    public RenderedTemplate render(long id, String wanted) {
        String language = wanted == null || wanted.isBlank() ? DUTCH : InboxAi.languageCode(wanted);
        if (language == null) throw new BusinessRuleException("Onbekende taal.");
        record Source(String body, String kept) {}
        Source source = QuarkusTransaction.requiringNew().call(() -> {
            InboxTemplateEntity row = InboxTemplateEntity.findById(id);
            if (row == null) throw new NotFoundException("Sjabloon", id);
            return new Source(row.body, translations(row.translations).get(language));
        });
        if (DUTCH.equals(language) || !ai.available()) return new RenderedTemplate(source.body(), DUTCH, false);
        if (source.kept() != null) return new RenderedTemplate(source.kept(), language, true);
        String text = ai.templateIn(id, source.body(), language);
        keep(id, source.body(), language, text);
        return new RenderedTemplate(text, language, true);
    }

    /**
     * Kept for the next time, unless the template was rewritten or removed while Claude translated: this is then a
     * translation of the old text. The row is locked, so two languages made at the same moment both stay. Never
     * fails the answer.
     */
    private void keep(long id, String body, String language, String text) {
        try {
            QuarkusTransaction.requiringNew().run(() -> {
                InboxTemplateEntity row = InboxTemplateEntity.findById(id, LockModeType.PESSIMISTIC_WRITE);
                if (row == null || !row.body.equals(body)) return;
                Map<String, String> texts = translations(row.translations);
                texts.put(language, text);
                row.translations = toJson(texts);
            });
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: de vertaling van sjabloon %d is niet bewaard (%s)", id, failure.getClass().getSimpleName());
        }
    }

    /** inbox_template.translations as a map of language to text; anything unreadable counts as none. */
    private Map<String, String> translations(String stored) {
        Map<String, String> texts = new LinkedHashMap<>();
        if (stored == null || stored.isBlank()) return texts;
        try {
            Map<String, String> read = json.readValue(stored, new TypeReference<LinkedHashMap<String, String>>() {});
            if (read != null) {
                read.forEach((language, text) -> {
                    if (language != null && text != null && !text.isBlank()) texts.put(language, text);
                });
            }
        } catch (IOException | RuntimeException unreadable) {
            texts.clear();
        }
        return texts;
    }

    private String toJson(Map<String, String> texts) {
        if (texts.isEmpty()) return null;
        try {
            return json.writeValueAsString(texts);
        } catch (IOException impossible) {
            return null;
        }
    }

    private static Template dto(InboxTemplateEntity row) {
        return new Template(row.id, row.title, row.language, row.topic, row.body, row.position);
    }

    private static String title(String value) {
        String title = value == null ? "" : ThreadStore.oneLine(ThreadStore.safe(value));
        if (title.isEmpty()) throw new BusinessRuleException("Geef het sjabloon een naam.");
        if (title.length() > 120) throw new BusinessRuleException("De naam mag hoogstens 120 tekens lang zijn.");
        return title;
    }

    private static String body(String value) {
        String body = value == null ? "" : ThreadStore.safe(value).strip();
        if (body.isEmpty()) throw new BusinessRuleException("Schrijf de tekst van het sjabloon.");
        if (body.length() > 10_000) throw new BusinessRuleException("De tekst mag hoogstens 10.000 tekens lang zijn.");
        return body;
    }

    private static String topic(String value) {
        if (value == null || value.isBlank()) return null;
        String topic = value.strip().toUpperCase(Locale.ROOT);
        if (!TOPICS.contains(topic)) throw new BusinessRuleException("Onbekend onderwerp.");
        return topic;
    }

    /* ------------------------------------------- one row per template (round 7) */

    /**
     * Once, at start-up: the rows that share a title and a topic and differ in language become one template. The
     * Dutch row (or the one without a language) keeps its text, the other languages' texts become its kept
     * translations and their rows go. Never stops the start: a failure is one log line and the next start tries again.
     */
    void collapseOnce(@Observes StartupEvent start) {
        try {
            int joined = QuarkusTransaction.requiringNew().call(this::collapse);
            if (joined > 0) LOG.infof("Inbox: %d sjablonen in een andere taal zijn bij hun Nederlandse tekst gevoegd", joined);
        } catch (RuntimeException failure) {
            LOG.warnf("Inbox: de sjablonen per taal zijn niet samengevoegd (%s)", failure.getClass().getSimpleName());
        }
    }

    private int collapse() {
        if (InboxSettingEntity.findById(COLLAPSED) != null) return 0;
        InboxSettingEntity done = new InboxSettingEntity();
        done.name = COLLAPSED;
        done.value = Instant.now().toString();
        done.persist();
        int joined = 0;
        for (Map<String, InboxTemplateEntity> set : languageSets(InboxTemplateEntity.list("order by position, id"))) {
            InboxTemplateEntity keeper = set.containsKey(DUTCH) ? set.get(DUTCH) : set.values().iterator().next();
            Map<String, String> texts = translations(keeper.translations);
            for (Map.Entry<String, InboxTemplateEntity> entry : set.entrySet()) {
                InboxTemplateEntity row = entry.getValue();
                if (row != keeper) {
                    texts.put(entry.getKey(), row.body);
                    row.delete();
                    joined++;
                } else if (!DUTCH.equals(entry.getKey())) {
                    /* A set without a Dutch text: the text that stays is also that language's own version. */
                    texts.put(entry.getKey(), row.body);
                }
            }
            keeper.language = null;
            keeper.translations = toJson(texts);
        }
        return joined;
    }

    /**
     * Which rows are one template: per title and topic, sets of rows that each have another language (no language
     * counts as Dutch), in the order of the list. A second row in a language its set already has starts a set of its
     * own: two Dutch texts under one name are two templates, and nothing the team wrote is thrown away.
     */
    static List<Map<String, InboxTemplateEntity>> languageSets(List<InboxTemplateEntity> rows) {
        Map<String, List<Map<String, InboxTemplateEntity>>> byName = new LinkedHashMap<>();
        List<Map<String, InboxTemplateEntity>> all = new ArrayList<>();
        for (InboxTemplateEntity row : rows) {
            String language = row.language == null || row.language.isBlank() ? DUTCH : row.language.strip().toLowerCase(Locale.ROOT);
            String name = row.title.strip().toLowerCase(Locale.ROOT) + "|" + (row.topic == null ? "" : row.topic);
            List<Map<String, InboxTemplateEntity>> sets = byName.computeIfAbsent(name, ignored -> new ArrayList<>());
            Map<String, InboxTemplateEntity> set = sets.stream().filter(candidate -> !candidate.containsKey(language)).findFirst().orElse(null);
            if (set == null) {
                set = new LinkedHashMap<>();
                sets.add(set);
                all.add(set);
            }
            set.put(language, row);
        }
        return all;
    }

    /* ------------------------------------------------------------ the starting set */

    private static final Object SEED_LOCK = new Object();

    /** In a transaction of its own, one caller at a time: two first visitors must not both write the set. */
    private void seedOnce() {
        if (InboxSettingEntity.findById(InboxSettingEntity.TEMPLATES_SEEDED) != null) return;
        synchronized (SEED_LOCK) {
            QuarkusTransaction.requiringNew().run(this::seed);
        }
    }

    private void seed() {
        if (InboxSettingEntity.findById(InboxSettingEntity.TEMPLATES_SEEDED) != null) return;
        InboxSettingEntity done = new InboxSettingEntity();
        done.name = InboxSettingEntity.TEMPLATES_SEEDED;
        done.value = Instant.now().toString();
        done.persist();
        if (InboxTemplateEntity.count() > 0) return;
        int position = 0;
        Instant now = Instant.now();
        for (Starter starter : STARTING_SET) {
            InboxTemplateEntity row = new InboxTemplateEntity();
            row.title = starter.title();
            row.language = null;
            row.topic = starter.topic();
            row.body = nl(starter.nl());
            Map<String, String> texts = new LinkedHashMap<>();
            texts.put("fr", fr(starter.fr()));
            texts.put("en", en(starter.en()));
            texts.put("de", de(starter.de()));
            row.translations = toJson(texts);
            row.position = ++position;
            row.updatedAt = now;
            row.persist();
        }
    }

    private static String nl(String text) {
        return "Beste {naam},\n\n" + text + "\n\nMet vriendelijke groeten,\n{ik}";
    }

    private static String fr(String text) {
        return "Bonjour {naam},\n\n" + text + "\n\nCordialement,\n{ik}";
    }

    private static String en(String text) {
        return "Hello {naam},\n\n" + text + "\n\nKind regards,\n{ik}";
    }

    private static String de(String text) {
        return "Guten Tag {naam},\n\n" + text + "\n\nMit freundlichen Grüßen\n{ik}";
    }

    /** One answer of the starting set: its name (always Dutch: staff read it), its topic, and the message itself in four languages. */
    private record Starter(String title, String topic, String nl, String fr, String en, String de) {}

    private static final List<Starter> STARTING_SET = List.of(
            new Starter("Ontvangst bevestigen", null,
                    "Bedankt voor uw bericht. We bekijken het en komen er zo snel mogelijk op terug.",
                    "Merci pour votre message. Nous l'examinons et revenons vers vous dès que possible.",
                    "Thank you for your message. We are looking into it and will get back to you as soon as possible.",
                    "vielen Dank für Ihre Nachricht. Wir prüfen sie und melden uns so schnell wie möglich bei Ihnen."),
            new Starter("Offerte volgt", InboxInsights.QUOTE,
                    "Bedankt voor uw aanvraag. U ontvangt onze offerte zo snel mogelijk.",
                    "Merci pour votre demande. Vous recevrez notre offre dès que possible.",
                    "Thank you for your request. You will receive our quotation as soon as possible.",
                    "vielen Dank für Ihre Anfrage. Sie erhalten unser Angebot so schnell wie möglich."),
            new Starter("Offerte opvolgen", REMINDER,
                    "Hebt u onze offerte {nummer} goed ontvangen? Laat gerust weten als u vragen hebt of iets wilt aanpassen.",
                    "Avez-vous bien reçu notre offre {nummer} ? N'hésitez pas à nous contacter si vous avez des questions ou si vous souhaitez l'adapter.",
                    "Did you receive our quotation {nummer}? Please let us know if you have any questions or would like to change anything.",
                    "haben Sie unser Angebot {nummer} erhalten? Melden Sie sich gerne, wenn Sie Fragen haben oder etwas anpassen möchten."),
            new Starter("Bestelling bevestigen", InboxInsights.ORDER,
                    "Bedankt voor uw bestelling. We verwerken ze en houden u op de hoogte van de levering.",
                    "Merci pour votre commande. Nous la traitons et vous tenons informé de la livraison.",
                    "Thank you for your order. We are processing it and will keep you informed about the delivery.",
                    "vielen Dank für Ihre Bestellung. Wir bearbeiten sie und halten Sie über die Lieferung auf dem Laufenden."),
            new Starter("Levering nakijken", InboxInsights.DELIVERY,
                    "We kijken na waar uw levering staat en laten het u zo snel mogelijk weten.",
                    "Nous vérifions où en est votre livraison et vous tenons informé dès que possible.",
                    "We are checking where your delivery is and will let you know as soon as possible.",
                    "wir prüfen, wo sich Ihre Lieferung befindet, und melden uns so schnell wie möglich bei Ihnen."),
            new Starter("Klacht opnemen", InboxInsights.COMPLAINT,
                    "Het spijt ons dat er iets misliep. Kunt u ons een foto en het aantal bezorgen? Dan zoeken we meteen een oplossing.",
                    "Nous sommes désolés pour ce désagrément. Pourriez-vous nous envoyer une photo et la quantité concernée ? Nous cherchons une solution sans attendre.",
                    "We are sorry that something went wrong. Could you send us a photo and the quantity concerned? We will look for a solution right away.",
                    "es tut uns leid, dass etwas schiefgelaufen ist. Könnten Sie uns ein Foto und die betroffene Menge senden? Wir suchen umgehend nach einer Lösung."));
}
