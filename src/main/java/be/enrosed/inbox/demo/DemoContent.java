package be.enrosed.inbox.demo;

import be.enrosed.inbox.ThreadStore;

import java.util.List;
import java.util.Locale;

/**
 * The mail of the example mailbox: conversations as a preserved-roses wholesaler gets them, in the language the
 * correspondent would write. {name} is the correspondent's name, {date} the attribution date of a quoted mail.
 */
final class DemoContent {
    private DemoContent() {}

    static final int MINUTE = 1;
    static final int HOUR = 60;
    static final int DAY = 24 * 60;

    /** out = we wrote it. minutesAgo counts back from the moment the mailbox is made. */
    record Mail(boolean out, int minutesAgo, String text, String html, String fileName, String fileType, boolean unread) {
        static Mail in(int minutesAgo, boolean unread, String text) {
            return new Mail(false, minutesAgo, text, null, null, null, unread);
        }

        static Mail ours(int minutesAgo, String text) {
            return new Mail(true, minutesAgo, text, null, null, null, false);
        }
    }

    /** role: CUSTOMER, SUPPLIER, PROSPECT, STRANGER_1, STRANGER_2 or NOTIFICATION. */
    record Conversation(String role, String language, String subject, List<Mail> mails, String state,
                        Integer followUpDays, boolean starred) {}

    static List<Conversation> conversations() {
        return List.of(
                new Conversation("CUSTOMER", "NL", "Offerteaanvraag Crystal Dome en steelrozen", List.of(
                        Mail.in(55 * MINUTE, true, """
                                Goedemiddag,

                                Kunnen jullie ons een offerte sturen voor 2 omdozen Crystal Dome roze en 3 omdozen \
                                steelrozen rood (40 cm)? Levering liefst in week 51, dan liggen ze op tijd in de winkel \
                                voor de kerstverkoop.

                                Alvast bedankt,
                                {name}""")), "OPEN", null, false),
                new Conversation("CUSTOMER", "FR", "Semaine de livraison de notre commande", List.of(
                        new Mail(false, 3 * HOUR, """
                                Bonjour,

                                Pourriez-vous nous confirmer la semaine de livraison de notre commande ? Nous avons besoin de :
                                - 2 cartons de roses éternelles rouges
                                - 1 carton de dômes en verre

                                Merci d'avance et bonne journée,
                                {name}""", """
                                <div style="font-family:Arial,sans-serif;font-size:14px">\
                                <p>Bonjour,</p>\
                                <p>Pourriez-vous nous confirmer la <b>semaine de livraison</b> de notre commande ? \
                                Nous avons besoin de :</p>\
                                <ul><li>2 cartons de <i>roses éternelles rouges</i></li><li>1 carton de dômes en verre</li></ul>\
                                <p>Merci d'avance et bonne journée,<br><span style="color:#b03a5b">{name}</span></p>\
                                </div>""", null, null, true)), "OPEN", null, false),
                new Conversation("CUSTOMER", "EN", "Price for 8 boxes of preserved roses", List.of(
                        Mail.ours(5 * DAY, """
                                Dear {name},

                                Thank you for the pleasant call. As promised: 5 boxes of preserved roses in mixed colours \
                                at EUR 2.95 per piece, transport to Rotterdam included. Delivery is possible in week 51.

                                Kind regards,
                                Enrosed"""),
                        Mail.in(3 * DAY, false, """
                                Hello,

                                Thanks for the offer. Could you do 2.75 per piece if we take 8 boxes instead of 5?

                                Best regards,
                                {name}"""),
                        Mail.ours(2 * DAY, """
                                Dear {name},

                                For 8 boxes we can offer EUR 2.80 per piece, transport included. That is our best price \
                                for this quantity.

                                Kind regards,
                                Enrosed"""),
                        new Mail(false, 6 * HOUR, """
                                Agreed, 2.80 for 8 boxes works for us. Please send the invoice and we will pay this week.

                                Best regards,
                                {name}

                                On {date}, Enrosed <voorbeeld@enrosed.test> wrote:
                                > Dear {name},
                                >
                                > For 8 boxes we can offer EUR 2.80 per piece, transport included. That is our best price
                                > for this quantity.
                                >
                                > Kind regards,
                                > Enrosed""", """
                                <div dir="ltr">Agreed, 2.80 for 8 boxes works for us. Please send the invoice and we will \
                                pay this week.<div><br></div><div>Best regards,<br>{name}</div></div><br>\
                                <div class="gmail_quote"><div dir="ltr" class="gmail_attr">On {date}, Enrosed \
                                &lt;voorbeeld@enrosed.test&gt; wrote:<br></div>\
                                <blockquote class="gmail_quote" style="margin:0 0 0 .8ex;border-left:1px solid #ccc;padding-left:1ex">\
                                <p>Dear {name},</p><p>For 8 boxes we can offer EUR 2.80 per piece, transport included. \
                                That is our best price for this quantity.</p><p>Kind regards,<br>Enrosed</p></blockquote></div>""",
                                null, null, true)), "OPEN", null, true),
                new Conversation("CUSTOMER", "DE", "Muster: Rosen in der Glaskuppel", List.of(
                        Mail.in(3 * DAY + 2 * HOUR, false, """
                                Guten Tag,

                                wir würden gerne zwei Muster der Rosen in der Glaskuppel (rosa und weiß) bestellen, \
                                bevor wir eine größere Menge ordern. Ist das möglich?

                                Mit freundlichen Grüßen
                                {name}"""),
                        Mail.ours(2 * DAY + 5 * HOUR, """
                                Guten Tag {name},

                                gerne. Wir schicken Ihnen diese Woche je ein Muster in Rosa und Weiß. Sagen Sie uns bitte \
                                Bescheid, wie sie Ihnen gefallen.

                                Mit freundlichen Grüßen
                                Enrosed""")), "WAITING", null, false),
                new Conversation("CUSTOMER", "NL", "Vraag over factuur", List.of(
                        Mail.in(2 * DAY + 3 * HOUR, false, """
                                Hallo,

                                Op de laatste factuur staan de transportkosten twee keer vermeld, volgens mij. Kunnen jullie \
                                dat even nakijken?

                                Groeten,
                                {name}"""),
                        Mail.ours(26 * HOUR, """
                                Dag {name},

                                Je hebt gelijk, de transportkosten stonden er twee keer op. We maken een creditnota en \
                                sturen die deze week door.

                                Met vriendelijke groet,
                                Enrosed""")), "WAITING", 3, false),
                new Conversation("CUSTOMER", "EN", "Order confirmation week 50", List.of(
                        Mail.in(27 * HOUR, false, """
                                Hi,

                                Please find our confirmation for the order we discussed: 4 boxes of the heart sticks and \
                                2 boxes of the pink half heart. Delivery in week 50 to our warehouse, as usual.

                                Could you confirm the delivery day?

                                Thanks,
                                {name}""")), "OPEN", null, false),
                new Conversation("CUSTOMER", "NL", "Bedankt voor de snelle levering", List.of(
                        Mail.in(9 * DAY + 4 * HOUR, false, """
                                Hallo,

                                De dozen zijn vanmorgen goed aangekomen. Bedankt voor de snelle levering!

                                Groetjes,
                                {name}"""),
                        Mail.ours(9 * DAY + 2 * HOUR, """
                                Dag {name},

                                Fijn om te horen! Veel succes met de verkoop.

                                Met vriendelijke groet,
                                Enrosed"""),
                        Mail.in(8 * DAY + 20 * HOUR, false, """
                                Dank je, tot de volgende bestelling.

                                {name}""")), "DONE", null, false),
                new Conversation("CUSTOMER", "FR", "Carton abîmé à la livraison", List.of(
                        new Mail(false, 2 * HOUR, """
                                Bonjour,

                                Un des cartons livrés hier était abîmé, voyez la photo en pièce jointe. Deux dômes \
                                sont fissurés. Pouvez-vous nous en renvoyer deux avec la prochaine livraison ?

                                Cordialement,
                                {name}""", null, "photo-carton.png", "image/png", true)), "OPEN", null, false),
                new Conversation("SUPPLIER", "EN", "B/L draft for container PO-2026-021", List.of(
                        new Mail(false, 22 * HOUR, """
                                Dear Enrosed team,

                                Please find attached the draft bill of lading for container PO-2026-021. The vessel leaves \
                                Xiamen on Friday; estimated arrival in Rotterdam is in about 32 days.

                                Please check the consignee details and confirm, then we release the original B/L.

                                Best regards,
                                {name}""", null, "BL-draft-PO-2026-021.pdf", "application/pdf", false)), "OPEN", null, false),
                new Conversation("SUPPLIER", "EN", "Production update preserved roses", List.of(
                        Mail.in(6 * DAY, false, """
                                Dear partner,

                                Production of the red and pink roses is finished; the domes will be ready next week. \
                                Shall we load everything in one container or ship the roses first?

                                Best regards,
                                {name}"""),
                        Mail.ours(5 * DAY + 3 * HOUR, """
                                Dear {name},

                                Thank you. Please load everything in one container when the domes are ready, and send us \
                                the packing list before loading.

                                Kind regards,
                                Enrosed""")), "WAITING", null, false),
                new Conversation("PROSPECT", "NL", "Catalogus Enrosed", List.of(
                        Mail.ours(7 * DAY, """
                                Goedendag,

                                Zoals beloofd sturen we u onze catalogus met preserved roses en glazen koepels. Laat \
                                gerust weten als u een staal wilt ontvangen.

                                Met vriendelijke groet,
                                Enrosed"""),
                        Mail.in(20 * HOUR, true, """
                                Goedendag,

                                Bedankt voor de catalogus. We hebben interesse in de Crystal Dome. Wat is de \
                                minimumbestelling en kunnen we eerst een staal krijgen?

                                Vriendelijke groeten,
                                {name}""")), "OPEN", null, false),
                new Conversation("STRANGER_1", "FR", "Demande de prix pour un mariage", List.of(
                        Mail.in(5 * HOUR, true, """
                                Bonjour,

                                Nous organisons un mariage en juin et cherchons 120 roses éternelles blanches sous cloche. \
                                Pouvez-vous nous faire une offre ?

                                Bien à vous,
                                {name}""")), "OPEN", null, false),
                new Conversation("STRANGER_2", "DE", "Anfrage konservierte Rosen", List.of(
                        Mail.in(10 * DAY, false, """
                                Hallo,

                                verkaufen Sie auch an Privatkunden? Ich suche drei Rosen in der Glaskuppel.

                                Viele Grüße
                                {name}"""),
                        Mail.ours(10 * DAY - 3 * HOUR, """
                                Hallo {name},

                                vielen Dank für Ihre Anfrage. Wir verkaufen nur an Wiederverkäufer; in unserem \
                                Webshop-Verzeichnis finden Sie Geschäfte in Ihrer Nähe.

                                Mit freundlichen Grüßen
                                Enrosed""")), "DONE", null, false),
                new Conversation("NOTIFICATION", "NL", "Uw zending is onderweg", List.of(
                        Mail.in(7 * HOUR, false, """
                                Goed nieuws: uw zending met 3 pakketten is onderweg en wordt morgen tussen 9:00 en 13:00 \
                                geleverd.

                                Volg uw zending via de link in deze mail. Dit bericht is automatisch verstuurd; antwoorden \
                                op deze mail worden niet gelezen.""")), "DONE", null, false));
    }

    /** The strangers and the notification sender: invented, at .example domains that can never receive mail. */
    static String[] stranger(String role) {
        return switch (role) {
            case "STRANGER_1" -> new String[] {"Sophie Martin", "sophie.martin@maisonfleurie.example"};
            case "STRANGER_2" -> new String[] {"Jonas Becker", "j.becker@hochzeitsdeko-becker.example"};
            case "NOTIFICATION" -> new String[] {"Pakketdienst", "no-reply@track.pakketdienst.example"};
            case "SUPPLIER" -> new String[] {"Lily Chen", "lily.chen@xiamen-flowers.example"};
            case "PROSPECT" -> new String[] {"Bloemenhuis Vandamme", "info@bloemenhuis-vandamme.example"};
            default -> new String[] {"Anna Peeters", "anna@bloemenpeeters.example"};
        };
    }

    /** One new conversation for "Laat een mail binnenkomen", in the customer's language. */
    static String[] newMail(String language) {
        return switch (language) {
            case "NL" -> new String[] {"Nieuwe bestelling voor de feestdagen", """
                    Goedemorgen,

                    We willen graag bijbestellen voor de feestdagen: 3 omdozen preserved roses rood en 1 omdoos \
                    Crystal Dome. Kan dat nog geleverd worden voor week 52?

                    Met vriendelijke groet,
                    {name}"""};
            case "FR" -> new String[] {"Nouvelle commande pour les fêtes", """
                    Bonjour,

                    Nous souhaitons recommander pour les fêtes : 3 cartons de roses éternelles rouges et 1 carton \
                    de Crystal Dome. Une livraison avant la semaine 52 est-elle encore possible ?

                    Cordialement,
                    {name}"""};
            case "DE" -> new String[] {"Nachbestellung für die Feiertage", """
                    Guten Morgen,

                    wir möchten für die Feiertage nachbestellen: 3 Kartons rote konservierte Rosen und 1 Karton \
                    Crystal Dome. Ist eine Lieferung vor Woche 52 noch möglich?

                    Mit freundlichen Grüßen
                    {name}"""};
            default -> new String[] {"New order for the holidays", """
                    Good morning,

                    We would like to reorder for the holidays: 3 boxes of red preserved roses and 1 box of the \
                    Crystal Dome. Is delivery before week 52 still possible?

                    Kind regards,
                    {name}"""};
        };
    }

    static String cannedAnswer(String language, String name) {
        String signed = name == null ? "" : "\n" + name;
        return switch (language) {
            case "FR" -> "Bonjour,\n\nMerci beaucoup pour votre réponse rapide. C'est parfait pour nous, nous attendons "
                    + "la confirmation.\n\nCordialement," + signed;
            case "DE" -> "Hallo,\n\nvielen Dank für die schnelle Antwort. Das passt für uns, wir warten auf die "
                    + "Bestätigung.\n\nMit freundlichen Grüßen" + signed;
            case "EN" -> "Hello,\n\nThank you for the quick reply. That works for us; we look forward to the "
                    + "confirmation.\n\nKind regards," + signed;
            default -> "Dag,\n\nDank je wel voor het snelle antwoord. Dat is voor ons in orde, we wachten op de "
                    + "bevestiging.\n\nMet vriendelijke groet," + signed;
        };
    }

    /** A rough guess from a few common words; Dutch when nothing else fits. */
    static String languageOf(String text) {
        String value = " " + (text == null ? "" : text.toLowerCase(Locale.ROOT)) + " ";
        if (value.contains("bonjour") || value.contains("merci") || value.contains("cordialement") || value.contains(" nous ")) return "FR";
        if (value.contains("guten") || value.contains("grüße") || value.contains("vielen") || value.contains(" wir ")
                || value.contains("hallo,\n\nverkaufen")) return "DE";
        if (value.contains("hello") || value.contains("dear ") || value.contains("regards") || value.contains(" the ")) return "EN";
        return "NL";
    }

    static String reSubject(String subject) {
        return ThreadStore.replySubject(subject);
    }
}
