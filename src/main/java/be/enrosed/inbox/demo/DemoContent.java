package be.enrosed.inbox.demo;

import be.enrosed.inbox.ThreadStore;

import java.util.List;
import java.util.Locale;

/**
 * The mail of the example mailbox: conversations as a preserved-roses wholesaler gets them, in the language the
 * correspondent would write. {name} is the correspondent's name, {date} the attribution date of a quoted mail.
 * A date as a mail program writes it in a quoted header: {re:FORMAT} is the moment of the mail this one answers,
 * {ago:Nh:FORMAT} the moment N hours before this mail (for a mail that is in no mailbox); FORMAT is outlook-nl
 * ("vrijdag 5 december 2026 14:32"), gmail-nl ("vr 5 dec 2026 om 14:32"), iphone-nl ("5 dec 2026 om 14:32") or
 * gmail-en ("Fri, Dec 5, 2026 at 2:32 PM").
 */
final class DemoContent {
    private DemoContent() {}

    static final int MINUTE = 1;
    static final int HOUR = 60;
    static final int DAY = 24 * 60;

    /**
     * out = we wrote it. minutesAgo counts back from the moment the mailbox is made. otherName and otherEmail: someone
     * else of the correspondent's side wrote this one (a colleague who answers all), so one conversation can hold a
     * third person; null for the correspondent. answers: the number of the mail of the conversation this one answers
     * (1 = the first); 0 = the one right before it. It gives In-Reply-To, References and {re:…}.
     */
    record Mail(boolean out, int minutesAgo, String text, String html, String fileName, String fileType, boolean unread,
                String otherName, String otherEmail, int answers) {
        Mail(boolean out, int minutesAgo, String text, String html, String fileName, String fileType, boolean unread) {
            this(out, minutesAgo, text, html, fileName, fileType, unread, null, null, 0);
        }

        static Mail in(int minutesAgo, boolean unread, String text) {
            return new Mail(false, minutesAgo, text, null, null, null, unread);
        }

        static Mail ours(int minutesAgo, String text) {
            return new Mail(true, minutesAgo, text, null, null, null, false);
        }

        /** The same mail, written by another person of the correspondent's side. */
        Mail writtenBy(String name, String email) {
            return new Mail(out, minutesAgo, text, html, fileName, fileType, unread, name, email, answers);
        }

        /** The same mail, as the answer to mail number `number` of its conversation (1 = the first). */
        Mail answering(int number) {
            return new Mail(out, minutesAgo, text, html, fileName, fileType, unread, otherName, otherEmail, number);
        }
    }

    /**
     * role: CUSTOMER, SUPPLIER, PROSPECT, STRANGER_1, STRANGER_2, NOTIFICATION, or one of the four made-up people of
     * the mail-program shapes (R9_OUTLOOK, R9_IPHONE, R9_FORWARD, R9_PLAIN: their texts name them, so they are never
     * swapped for a relation of the directory).
     */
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
                                op deze mail worden niet gelezen.""")), "DONE", null, false),
                outlookAnswer(), iphoneAnswer(), forwardOfAForward(), answersBetweenTheLines());
    }

    /* The four shapes of the round 9 fixtures (work/mail-r9/fixtures: O01, A03, G16, X02), so a place without Google
       shows how earlier mails inside a mail come apart. Text and HTML as the mail program writes them. */

    /** O01: Outlook answers with its header block nested in a plain div; Anna's colleague Jan writes in between. */
    private static Conversation outlookAnswer() {
        String jan = "Jan Janssens";
        String janEmail = "jan.janssens@bloemenhuis-peeters.example";
        return new Conversation("R9_OUTLOOK", "NL", "Offerte Crystal Dome", List.of(
                Mail.in(2 * DAY + 3 * HOUR, false, """
                        Dag Emre,

                        Wat is jullie prijs voor 8 dozen Crystal Dome roze? Mijn collega Jan wil ze in de winkel zetten.

                        Groeten,
                        Anna"""),
                Mail.ours(2 * DAY, """
                        Beste Anna,

                        Voor 8 dozen kunnen we 2,80 per stuk doen, transport inbegrepen.

                        Met vriendelijke groet,
                        Enrosed"""),
                new Mail(false, DAY + 2 * HOUR, """
                        Dag Emre,

                        Anna is vandaag niet op kantoor. Kunnen jullie de 8 dozen ook in week 51 leveren?

                        Groeten,
                        Jan

                        Van: Enrosed <voorbeeld@enrosed.test>
                        Verzonden: {re:outlook-nl}
                        Aan: Anna Peeters <anna.peeters@bloemenhuis-peeters.example>
                        Onderwerp: Re: Offerte Crystal Dome

                        Beste Anna,

                        Voor 8 dozen kunnen we 2,80 per stuk doen, transport inbegrepen.

                        Met vriendelijke groet,
                        Enrosed""", OUTLOOK_HEAD + """
                        <div class="WordSection1">
                        <p class="MsoNormal"><span style="font-size:11.0pt">Dag Emre,<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt"><o:p>&nbsp;</o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt">Anna is vandaag niet op kantoor. Kunnen \
                        jullie de 8 dozen ook in week 51 leveren?<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt"><o:p>&nbsp;</o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt">Groeten,<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt">Jan<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt"><o:p>&nbsp;</o:p></span></p>
                        <div>
                        <div style="border:none;border-top:solid #E1E1E1 1.0pt;padding:3.0pt 0cm 0cm 0cm">
                        <p class="MsoNormal"><span lang="NL" style="font-size:11.0pt;font-family:&quot;Calibri&quot;,sans-serif">\
                        <b>Van:</b> Enrosed &lt;voorbeeld@enrosed.test&gt; <br>
                        <b>Verzonden:</b> {re:outlook-nl}<br>
                        <b>Aan:</b> Anna Peeters &lt;anna.peeters@bloemenhuis-peeters.example&gt;<br>
                        <b>Onderwerp:</b> Re: Offerte Crystal Dome<o:p></o:p></span></p>
                        </div>
                        </div>
                        <p class="MsoNormal"><o:p>&nbsp;</o:p></p>
                        <p class="MsoNormal">Beste Anna,</p><p class="MsoNormal">&nbsp;</p>
                        <p class="MsoNormal">Voor 8 dozen kunnen we 2,80 per stuk doen, transport inbegrepen.</p>
                        <p class="MsoNormal">&nbsp;</p><p class="MsoNormal">Met vriendelijke groet,<br>Enrosed</p>
                        </div>
                        </body>
                        </html>""", null, null, false).writtenBy(jan, janEmail).answering(2),
                new Mail(false, 3 * HOUR, """
                        Dag Emre,

                        Akkoord met 2,80.

                        Groeten,
                        Anna

                        Anna Peeters
                        Bloemenhuis Peeters
                        T +32 3 555 01 23
                        www.bloemenhuis-peeters.example<http://www.bloemenhuis-peeters.example/>

                        Van: Enrosed <voorbeeld@enrosed.test>
                        Verzonden: {re:outlook-nl}
                        Aan: Anna Peeters <anna.peeters@bloemenhuis-peeters.example>
                        Onderwerp: Re: Offerte Crystal Dome

                        Beste Anna,

                        Voor 8 dozen kunnen we 2,80 per stuk doen, transport inbegrepen.

                        Met vriendelijke groet,
                        Enrosed""", OUTLOOK_HEAD + """
                        <div class="WordSection1">
                        <p class="MsoNormal"><span style="font-size:11.0pt">Dag Emre,<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt"><o:p>&nbsp;</o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt">Akkoord met 2,80.<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt"><o:p>&nbsp;</o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt">Groeten,<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt">Anna<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt"><o:p>&nbsp;</o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:10.0pt;color:#1F4E79"><b>Anna Peeters</b><o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:9.0pt;color:#595959">Bloemenhuis Peeters<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:9.0pt;color:#595959">T +32 3 555 01 23<o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:9.0pt;color:#595959"><a href="http://www.bloemenhuis-peeters.example/">\
                        www.bloemenhuis-peeters.example</a><o:p></o:p></span></p>
                        <p class="MsoNormal"><span style="font-size:11.0pt"><o:p>&nbsp;</o:p></span></p>
                        <div>
                        <div style="border:none;border-top:solid #E1E1E1 1.0pt;padding:3.0pt 0cm 0cm 0cm">
                        <p class="MsoNormal"><span lang="NL" style="font-size:11.0pt;font-family:&quot;Calibri&quot;,sans-serif">\
                        <b>Van:</b> Enrosed &lt;voorbeeld@enrosed.test&gt; <br>
                        <b>Verzonden:</b> {re:outlook-nl}<br>
                        <b>Aan:</b> Anna Peeters &lt;anna.peeters@bloemenhuis-peeters.example&gt;<br>
                        <b>Onderwerp:</b> Re: Offerte Crystal Dome<o:p></o:p></span></p>
                        </div>
                        </div>
                        <p class="MsoNormal"><o:p>&nbsp;</o:p></p>
                        <p class="MsoNormal">Beste Anna,</p><p class="MsoNormal">&nbsp;</p>
                        <p class="MsoNormal">Voor 8 dozen kunnen we 2,80 per stuk doen, transport inbegrepen.</p>
                        <p class="MsoNormal">&nbsp;</p><p class="MsoNormal">Met vriendelijke groet,<br>Enrosed</p>
                        </div>
                        </body>
                        </html>""", null, null, true).answering(2)), "OPEN", null, false);
    }

    /** A03: iPhone Mail puts the attribution in a blockquote of its own and the earlier mail in a second one. */
    private static Conversation iphoneAnswer() {
        return new Conversation("R9_IPHONE", "NL", "Kerstpakket rozen", List.of(
                Mail.ours(5 * HOUR, """
                        Beste Sanne,

                        Voor je kerstpakketten kunnen we 12 dozen gemengde rozen leveren in week 51.

                        Met vriendelijke groet,
                        Enrosed"""),
                new Mail(false, 4 * HOUR, """
                        Top, dan nemen we er 12.

                        Groetjes,
                        Sanne

                        Verstuurd vanaf mijn iPhone

                        > Op {re:iphone-nl} heeft Enrosed <voorbeeld@enrosed.test> het volgende geschreven:
                        >\s
                        > ﻿Beste Sanne,
                        >\s
                        > Voor je kerstpakketten kunnen we 12 dozen gemengde rozen leveren in week 51.
                        >\s
                        > Met vriendelijke groet,
                        > Enrosed""", """
                        <html><head><meta http-equiv="content-type" content="text/html; charset=utf-8"></head><body dir="auto">\
                        <div dir="ltr"></div><div dir="ltr">Top, dan nemen we er 12.</div><div dir="ltr"><br></div>\
                        <div dir="ltr">Groetjes,</div><div dir="ltr">Sanne</div><div dir="ltr">\
                        <br id="lineBreakAtBeginningOfSignature"><div dir="ltr">Verstuurd vanaf mijn iPhone</div>\
                        <div dir="ltr"><br><blockquote type="cite">Op {re:iphone-nl} heeft Enrosed \
                        &lt;voorbeeld@enrosed.test&gt; het volgende geschreven:<br><br></blockquote></div>\
                        <blockquote type="cite"><div dir="ltr">﻿<p>Beste Sanne,</p><p>Voor je kerstpakketten kunnen \
                        we 12 dozen gemengde rozen leveren in week 51.</p><p>Met vriendelijke groet,<br>Enrosed</p></div>\
                        </blockquote></div></body></html>""", null, null, true)), "OPEN", null, false);
    }

    /** G16: Gmail forwards, without a note, a mail that itself quotes an earlier one; the forwarded file goes along. */
    private static Conversation forwardOfAForward() {
        return new Conversation("R9_FORWARD", "EN", "Fwd: Re: Production schedule batch 49", List.of(
                new Mail(false, 90 * MINUTE, """
                        ---------- Forwarded message ---------
                        From: Lily Chen <lily.chen@xiamen-flowers.example>
                        Date: {ago:30h:gmail-en}
                        Subject: Re: Production schedule batch 49
                        To: Ruben Maes <ruben@maes-logistics.example>


                        Dear Ruben,

                        Please see the schedule from our production below. The packing list is attached; loading is \
                        planned for 14 December.

                        Best regards,
                        Lily Chen

                        On {ago:54h:gmail-en} Wang Fang <
                        wang.fang@xiamen-flowers.example> wrote:

                        > Dear Lily,
                        >
                        > The red and pink roses for batch 49 are finished. The domes will be ready on 10 December.
                        >
                        > Wang Fang
                        > Production""", """
                        <div dir="ltr"><br><br><div class="gmail_quote gmail_quote_container"><div dir="ltr" \
                        class="gmail_attr">---------- Forwarded message ---------<br>From: <strong class="gmail_sendername" \
                        dir="auto">Lily Chen</strong> <span dir="auto">&lt;<a href="mailto:lily.chen@xiamen-flowers.example">\
                        lily.chen@xiamen-flowers.example</a>&gt;</span><br>Date: {ago:30h:gmail-en}<br>Subject: Re: Production \
                        schedule batch 49<br>To: Ruben Maes &lt;<a href="mailto:ruben@maes-logistics.example">\
                        ruben@maes-logistics.example</a>&gt;<br></div><br><br><div dir="ltr">Dear Ruben,<div><br></div>\
                        <div>Please see the schedule from our production below. The packing list is attached; loading is \
                        planned for 14 December.</div><div><br></div><div>Best regards,</div><div>Lily Chen</div></div><br>\
                        <div class="gmail_quote gmail_quote_container"><div dir="ltr" class="gmail_attr">On \
                        {ago:54h:gmail-en} Wang Fang &lt;<a href="mailto:wang.fang@xiamen-flowers.example">\
                        wang.fang@xiamen-flowers.example</a>&gt; wrote:<br></div><blockquote class="gmail_quote" \
                        style="margin:0px 0px 0px 0.8ex;border-left:1px solid rgb(204,204,204);padding-left:1ex">\
                        <div dir="ltr">Dear Lily,<div><br></div><div>The red and pink roses for batch 49 are finished. The \
                        domes will be ready on 10 December.</div><div><br></div><div>Wang Fang</div><div>Production</div>\
                        </div></blockquote></div></div></div>""", "Packing list batch 49.pdf", "application/pdf", true)),
                "OPEN", null, false);
    }

    /** X02: a plain-text answer typed between the quoted lines of our questions (nothing may be folded). */
    private static Conversation answersBetweenTheLines() {
        return new Conversation("R9_PLAIN", "NL", "Je bestelling", List.of(
                Mail.ours(26 * HOUR, """
                        Beste Wim,

                        Nog drie vragen voor je bestelling:

                        1. Welke kleur?
                        2. Hoeveel dozen?
                        3. Week 51 of 52?

                        Met vriendelijke groet,
                        Enrosed"""),
                Mail.in(20 * HOUR, true, """
                        Op {re:gmail-nl} schreef Enrosed <voorbeeld@enrosed.test>:
                        > Beste Wim,
                        >
                        > Nog drie vragen voor je bestelling:
                        >
                        > 1. Welke kleur?

                        Rood.

                        > 2. Hoeveel dozen?

                        Vier.

                        > 3. Week 51 of 52?

                        Week 51 graag.

                        Groeten,
                        Wim""")), "OPEN", null, false);
    }

    /** The head Outlook (Word) writes in front of every HTML mail, trimmed to the styles that matter. */
    private static final String OUTLOOK_HEAD = """
            <html xmlns:v="urn:schemas-microsoft-com:vml" xmlns:o="urn:schemas-microsoft-com:office:office" \
            xmlns:w="urn:schemas-microsoft-com:office:word" xmlns:m="http://schemas.microsoft.com/office/2004/12/omml" \
            xmlns="http://www.w3.org/TR/REC-html40">
            <head>
            <meta http-equiv="Content-Type" content="text/html; charset=utf-8">
            <meta name="Generator" content="Microsoft Word 15 (filtered medium)">
            <style><!--
            p.MsoNormal, li.MsoNormal, div.MsoNormal
            	{margin:0cm;
            	font-size:12.0pt;
            	font-family:"Aptos",sans-serif;}
            a:link, span.MsoHyperlink
            	{color:#467886;
            	text-decoration:underline;}
            div.WordSection1
            	{page:WordSection1;}
            --></style>
            </head>
            <body lang="NL-BE" link="#467886" vlink="#96607D" style="word-wrap:break-word">
            """;

    /** The strangers and the notification sender: invented, at .example domains that can never receive mail. */
    static String[] stranger(String role) {
        return switch (role) {
            case "STRANGER_1" -> new String[] {"Sophie Martin", "sophie.martin@maisonfleurie.example"};
            case "STRANGER_2" -> new String[] {"Jonas Becker", "j.becker@hochzeitsdeko-becker.example"};
            case "NOTIFICATION" -> new String[] {"Pakketdienst", "no-reply@track.pakketdienst.example"};
            case "SUPPLIER" -> new String[] {"Lily Chen", "lily.chen@xiamen-flowers.example"};
            case "PROSPECT" -> new String[] {"Bloemenhuis Vandamme", "info@bloemenhuis-vandamme.example"};
            case "R9_OUTLOOK" -> new String[] {"Anna Peeters", "anna.peeters@bloemenhuis-peeters.example"};
            case "R9_IPHONE" -> new String[] {"Sanne Wuyts", "sanne@bloemenatelier-sanne.example"};
            case "R9_FORWARD" -> new String[] {"Ruben Maes", "ruben@maes-logistics.example"};
            case "R9_PLAIN" -> new String[] {"Wim Kerckhove", "wim@kwekerij-kerckhove.example"};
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
