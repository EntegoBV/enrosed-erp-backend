package be.enrosed.inbox;

import be.enrosed.shared.BusinessRuleException;
import be.enrosed.shared.NotFoundException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static be.enrosed.inbox.CrmDtos.Template;
import static be.enrosed.inbox.CrmDtos.TemplateInput;

/**
 * The answers staff send often ("Sjablonen"), per language. A conversation offers the ones in its language, the
 * ones about its topic first; the screen fills in {naam}, {bedrijf}, {nummer} and {ik}. The first time anyone asks,
 * a starting set is written (Dutch, French, English, German, in the formal voice of the ERP's own mails); after that
 * the list is the team's: what they remove stays removed.
 */
@ApplicationScoped
public class InboxTemplates {
    /** Not a topic a mail can have: the answer that asks after a quote, offered by the follow-up proposals. */
    public static final String REMINDER = "REMINDER";
    private static final Set<String> TOPICS = Set.of(InboxInsights.QUOTE, InboxInsights.ORDER, InboxInsights.INVOICE,
            InboxInsights.DELIVERY, InboxInsights.COMPLAINT, InboxInsights.SAMPLE, REMINDER);
    private static final Set<String> LANGUAGES = Set.of("nl", "fr", "en", "de", "es", "pl", "pt", "tr", "el");
    private static final int MAX_TEMPLATES = 200;

    @Inject InboxService inbox;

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
        row.language = language(input.language());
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
        if (input.body() != null) row.body = body(input.body());
        /* Language and topic are part of every save from the form: empty means "elke taal" / "elk onderwerp". */
        row.language = language(input.language());
        row.topic = topic(input.topic());
        row.updatedAt = Instant.now();
        return dto(row);
    }

    @Transactional
    public void delete(long id) {
        if (!InboxTemplateEntity.deleteById(id)) throw new NotFoundException("Sjabloon", id);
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

    private static String language(String value) {
        if (value == null || value.isBlank()) return null;
        String language = value.strip().toLowerCase(Locale.ROOT);
        if (!LANGUAGES.contains(language)) throw new BusinessRuleException("Onbekende taal.");
        return language;
    }

    private static String topic(String value) {
        if (value == null || value.isBlank()) return null;
        String topic = value.strip().toUpperCase(Locale.ROOT);
        if (!TOPICS.contains(topic)) throw new BusinessRuleException("Onbekend onderwerp.");
        return topic;
    }

    /* ------------------------------------------------------------ the starting set */

    private static final Object SEED_LOCK = new Object();

    /** In a transaction of its own, one caller at a time: two first visitors must not both write the set. */
    private void seedOnce() {
        if (InboxSettingEntity.findById(InboxSettingEntity.TEMPLATES_SEEDED) != null) return;
        synchronized (SEED_LOCK) {
            io.quarkus.narayana.jta.QuarkusTransaction.requiringNew().run(this::seed);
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
        for (String[] template : STARTING_SET) {
            InboxTemplateEntity row = new InboxTemplateEntity();
            row.title = template[0];
            row.language = template[1];
            row.topic = template[2];
            row.body = template[3];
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

    /** Title (always Dutch: staff read it), language, topic, text. */
    private static final String[][] STARTING_SET = {
            {"Ontvangst bevestigen", "nl", null, nl("Bedankt voor uw bericht. We bekijken het en komen er zo snel mogelijk op terug.")},
            {"Offerte volgt", "nl", InboxInsights.QUOTE, nl("Bedankt voor uw aanvraag. U ontvangt onze offerte zo snel mogelijk.")},
            {"Offerte opvolgen", "nl", REMINDER, nl("Hebt u onze offerte {nummer} goed ontvangen? Laat gerust weten als u vragen hebt of iets wilt aanpassen.")},
            {"Bestelling bevestigen", "nl", InboxInsights.ORDER, nl("Bedankt voor uw bestelling. We verwerken ze en houden u op de hoogte van de levering.")},
            {"Levering nakijken", "nl", InboxInsights.DELIVERY, nl("We kijken na waar uw levering staat en laten het u zo snel mogelijk weten.")},
            {"Klacht opnemen", "nl", InboxInsights.COMPLAINT, nl("Het spijt ons dat er iets misliep. Kunt u ons een foto en het aantal bezorgen? Dan zoeken we meteen een oplossing.")},

            {"Ontvangst bevestigen", "fr", null, fr("Merci pour votre message. Nous l'examinons et revenons vers vous dès que possible.")},
            {"Offerte volgt", "fr", InboxInsights.QUOTE, fr("Merci pour votre demande. Vous recevrez notre offre dès que possible.")},
            {"Offerte opvolgen", "fr", REMINDER, fr("Avez-vous bien reçu notre offre {nummer} ? N'hésitez pas à nous contacter si vous avez des questions ou si vous souhaitez l'adapter.")},
            {"Bestelling bevestigen", "fr", InboxInsights.ORDER, fr("Merci pour votre commande. Nous la traitons et vous tenons informé de la livraison.")},
            {"Levering nakijken", "fr", InboxInsights.DELIVERY, fr("Nous vérifions où en est votre livraison et vous tenons informé dès que possible.")},
            {"Klacht opnemen", "fr", InboxInsights.COMPLAINT, fr("Nous sommes désolés pour ce désagrément. Pourriez-vous nous envoyer une photo et la quantité concernée ? Nous cherchons une solution sans attendre.")},

            {"Ontvangst bevestigen", "en", null, en("Thank you for your message. We are looking into it and will get back to you as soon as possible.")},
            {"Offerte volgt", "en", InboxInsights.QUOTE, en("Thank you for your request. You will receive our quotation as soon as possible.")},
            {"Offerte opvolgen", "en", REMINDER, en("Did you receive our quotation {nummer}? Please let us know if you have any questions or would like to change anything.")},
            {"Bestelling bevestigen", "en", InboxInsights.ORDER, en("Thank you for your order. We are processing it and will keep you informed about the delivery.")},
            {"Levering nakijken", "en", InboxInsights.DELIVERY, en("We are checking where your delivery is and will let you know as soon as possible.")},
            {"Klacht opnemen", "en", InboxInsights.COMPLAINT, en("We are sorry that something went wrong. Could you send us a photo and the quantity concerned? We will look for a solution right away.")},

            {"Ontvangst bevestigen", "de", null, de("vielen Dank für Ihre Nachricht. Wir prüfen sie und melden uns so schnell wie möglich bei Ihnen.")},
            {"Offerte volgt", "de", InboxInsights.QUOTE, de("vielen Dank für Ihre Anfrage. Sie erhalten unser Angebot so schnell wie möglich.")},
            {"Offerte opvolgen", "de", REMINDER, de("haben Sie unser Angebot {nummer} erhalten? Melden Sie sich gerne, wenn Sie Fragen haben oder etwas anpassen möchten.")},
            {"Bestelling bevestigen", "de", InboxInsights.ORDER, de("vielen Dank für Ihre Bestellung. Wir bearbeiten sie und halten Sie über die Lieferung auf dem Laufenden.")},
            {"Levering nakijken", "de", InboxInsights.DELIVERY, de("wir prüfen, wo sich Ihre Lieferung befindet, und melden uns so schnell wie möglich bei Ihnen.")},
            {"Klacht opnemen", "de", InboxInsights.COMPLAINT, de("es tut uns leid, dass etwas schiefgelaufen ist. Könnten Sie uns ein Foto und die betroffene Menge senden? Wir suchen umgehend nach einer Lösung.")},
    };
}
