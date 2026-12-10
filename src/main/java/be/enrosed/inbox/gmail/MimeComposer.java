package be.enrosed.inbox.gmail;

import be.enrosed.inbox.RemoteMail;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.util.ByteArrayDataSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.util.Date;
import java.util.List;
import java.util.Properties;

/** Builds the RFC 2822 message Gmail sends: text and HTML as alternatives, files around them, thread headers. */
public final class MimeComposer {
    private MimeComposer() {}

    private static final Session SESSION = Session.getInstance(new Properties());

    public static byte[] build(RemoteMail.Outgoing mail) {
        try {
            /* Round 9: a mail of the outbox leaves with the Message-ID the server gave it (found again in a sync). */
            MimeMessage message = mail.messageId() == null || mail.messageId().isBlank() ? new MimeMessage(SESSION)
                    : new OwnIdMessage(SESSION, oneLine(mail.messageId()));
            message.setFrom(new InternetAddress(mail.fromEmail(), mail.fromName(), "UTF-8"));
            message.setRecipients(Message.RecipientType.TO, addresses(mail.to()));
            if (!mail.cc().isEmpty()) message.setRecipients(Message.RecipientType.CC, addresses(mail.cc()));
            /* Gmail sends to the Bcc header's addresses and leaves it out of what the others receive. */
            if (!mail.bcc().isEmpty()) message.setRecipients(Message.RecipientType.BCC, addresses(mail.bcc()));
            message.setSubject(oneLine(mail.subject()), "UTF-8");
            message.setSentDate(new Date());
            if (mail.inReplyTo() != null && !mail.inReplyTo().isBlank()) {
                message.setHeader("In-Reply-To", oneLine(mail.inReplyTo()));
            }
            if (mail.references() != null && !mail.references().isBlank()) {
                message.setHeader("References", MimeUtility.fold(12, oneLine(mail.references())));
            }
            MimeMultipart alternative = new MimeMultipart("alternative");
            MimeBodyPart text = new MimeBodyPart();
            text.setText(mail.text(), "UTF-8", "plain");
            alternative.addBodyPart(text);
            MimeBodyPart html = new MimeBodyPart();
            html.setText(mail.html(), "UTF-8", "html");
            alternative.addBodyPart(html);
            if (mail.files() == null || mail.files().isEmpty()) {
                message.setContent(alternative);
            } else {
                MimeMultipart mixed = new MimeMultipart("mixed");
                MimeBodyPart body = new MimeBodyPart();
                body.setContent(alternative);
                mixed.addBodyPart(body);
                for (RemoteMail.File file : mail.files()) {
                    MimeBodyPart part = new MimeBodyPart();
                    part.setDataHandler(new jakarta.activation.DataHandler(
                            new ByteArrayDataSource(file.bytes(), file.mimeType())));
                    part.setFileName(MimeUtility.encodeText(file.fileName(), "UTF-8", null));
                    part.setDisposition(MimeBodyPart.ATTACHMENT);
                    mixed.addBodyPart(part);
                }
                message.setContent(mixed);
            }
            message.saveChanges();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            message.writeTo(out);
            return out.toByteArray();
        } catch (MessagingException | IOException failure) {
            throw new GmailException(GmailException.Code.FAILED);
        }
    }

    /**
     * A message whose Message-ID is ours: saveChanges() asks updateMessageID() for one, and without this jakarta.mail
     * writes a random one of its own (what every other mail still gets).
     */
    private static final class OwnIdMessage extends MimeMessage {
        private final String id;

        OwnIdMessage(Session session, String id) {
            super(session);
            this.id = id;
        }

        @Override
        protected void updateMessageID() throws MessagingException {
            setHeader("Message-ID", id);
        }
    }

    /** Nothing that goes into a header may carry a line break: it would start a header of its own. */
    static String oneLine(String value) {
        return value == null ? "" : value.replaceAll("[\\r\\n]+", " ").strip();
    }

    private static InternetAddress[] addresses(List<RemoteMail.Address> list) throws UnsupportedEncodingException {
        InternetAddress[] result = new InternetAddress[list.size()];
        for (int index = 0; index < list.size(); index++) {
            RemoteMail.Address address = list.get(index);
            result[index] = new InternetAddress(address.email(), address.name(), "UTF-8");
        }
        return result;
    }
}
