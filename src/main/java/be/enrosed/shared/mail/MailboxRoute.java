package be.enrosed.shared.mail;

import java.util.List;

/**
 * The connected mailbox the ERP's customer mail leaves through (Mail › Mailboxen › "Offertes en facturen"), so the
 * mail stands in the mail app as a conversation with the customer and the customer's answer lands in it. Emre,
 * 2026-12-07: "Ja, uitwerken op test" to sending ERP mail through the connected Gmail.
 *
 * Implemented by the inbox. The sales mailer offers every customer document mail here first (quote, invoice and
 * credit note, cancellation, the website order mails); a login invitation never comes here (its one-time link must
 * not be kept). Without a chosen mailbox, or one that cannot take the mail now, the answer is false and the caller
 * sends the way it always did.
 */
public interface MailboxRoute {

    record Attachment(String fileName, byte[] content, String contentType) {}

    /**
     * What the ERP would send anyway: the same addresses, subject, HTML body and files. to and cc may hold several
     * addresses separated by ";" or ","; ERP customer mails leave bcc empty. documentId and customerId tie the mail to its
     * sales document and customer (null when the sender does not know them: then the number is looked up);
     * awaitAnswer: the conversation waits for the customer (a quote), otherwise it stands as handled until they answer.
     */
    record Outgoing(String to, String cc, String bcc, String subject, String html, List<Attachment> attachments,
                    Long documentId, Long customerId, String documentNumber, boolean awaitAnswer) {}

    /**
     * Sends through the chosen mailbox. True when the mail left that way; false when no mailbox is chosen or it cannot
     * take the mail now (not connected; testMode and not the example mailbox), so the caller sends it itself. Throws a
     * BusinessRuleException when the chosen mailbox was tried and failed: the caller must not send it a second time.
     *
     * @param testMode the mailer is in mock mode (development, the test environment): only the example mailbox, which
     *                 never sends anything out, may take the mail.
     */
    boolean send(Outgoing mail, boolean testMode);

    /**
     * The external transport accepted this exact customer mail. Store its copy in Mail without sending anything.
     * messageId is the provider's RFC Message-ID when available. Never called for mock mail or internal copies.
     */
    void recordSent(Outgoing mail, String from, String messageId);
}
