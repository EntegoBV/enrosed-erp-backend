package be.enrosed.inbox;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Round 9, version 4 (2026-12-10): broken letters ("GÃ¶nderen" for "Gönderen", "HakkÄ±nda" for "Hakkında", "â€“" for
 * "–"). Some mail programs (Outlook with a Gmail account, Turkish Windows) declare an old single-byte charset for bytes
 * that are UTF-8, and some send text that was read that way once already (double-encoded).
 *
 * decode: a part declared us-ascii, iso-8859-*, windows-125* (or a charset Java does not know) whose bytes hold a byte
 * of 0x80 or more and are valid UTF-8 (strict: no malformed or overlong sequence) is read as UTF-8. Genuine single-byte
 * text is almost never valid UTF-8 (an "é" in windows-1252 is one byte that no UTF-8 sequence allows), so it is read
 * as declared, as before. us-ascii text with such bytes that is no UTF-8 is read as windows-1252 (us-ascii has no
 * letter there; Java would give a replacement character for each).
 *
 * repair: text that holds UTF-8 read as windows-1252 or ISO-8859-1 (or windows-1254's Turkish letters) is read back,
 * but only when the WHOLE text is such text: every character above ASCII belongs to a complete, valid UTF-8 sequence
 * written in those charsets' characters, and the result holds fewer such sequences. Genuine text stays as it is
 * ("Café", "SÃO PAULO", a German "Ä", a Swedish "Å", a French "Â", a lone "Ã"): its first character outside such a
 * sequence stops the repair. A character windows-1252 does not have came out of the old read as U+FFFD; its sequence
 * becomes one U+FFFD (the letter is lost already), except "â€" + U+FFFD, which is the closing quote ” (E2 80 9D, by far
 * the most common one). Pure, never throws, linear in the text.
 */
public final class MailCharset {
    private MailCharset() {}

    private static final Pattern CHARSET = Pattern.compile("charset\\s*=\\s*[\"']?([^\"';\\s]+)", Pattern.CASE_INSENSITIVE);
    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");
    /** The byte each character of windows-1252, ISO-8859-1 and windows-1254's own letters stands for; -1: none. */
    private static final int[] BYTE_OF = new int[0x2200];

    static {
        java.util.Arrays.fill(BYTE_OF, -1);
        for (int value = 0; value < 0x100; value++) BYTE_OF[value] = value;
        for (int value = 0x80; value < 0xA0; value++) {
            char c = new String(new byte[] {(byte) value}, WINDOWS_1252).charAt(0);
            if (c != '\uFFFD' && c < BYTE_OF.length) BYTE_OF[c] = value;
        }
        /* windows-1254 / ISO-8859-9: the six Turkish letters in the places of Ð Ý Þ ð ý þ. */
        BYTE_OF['\u011E'] = 0xD0;
        BYTE_OF['\u0130'] = 0xDD;
        BYTE_OF['\u015E'] = 0xDE;
        BYTE_OF['\u011F'] = 0xF0;
        BYTE_OF['\u0131'] = 0xFD;
        BYTE_OF['\u015F'] = 0xFE;
    }

    /* ================================================================== decoding a part */

    /**
     * The text of a part's bytes (contentType: its Content-Type header, may be null), repaired when it was double-encoded.
     * html: the part is HTML (an "&nbsp;" may stand inside a broken letter, see repairHtml).
     */
    public static String decode(byte[] bytes, String contentType, boolean html) {
        if (bytes == null) return null;
        Charset charset = null;
        if (contentType != null) {
            Matcher matcher = CHARSET.matcher(contentType);
            if (matcher.find()) {
                try {
                    charset = Charset.forName(matcher.group(1).strip());
                } catch (RuntimeException unknown) {
                    charset = null;
                }
            }
        }
        String text;
        if (charset == null || StandardCharsets.UTF_8.equals(charset)) {
            /* No charset (or one Java does not know): UTF-8, as before. */
            text = new String(bytes, StandardCharsets.UTF_8);
        } else if (singleByte(charset) && high(bytes)) {
            String utf8 = strictUtf8(bytes);
            if (utf8 != null) text = utf8;
            else text = new String(bytes, StandardCharsets.US_ASCII.equals(charset) ? WINDOWS_1252 : charset);
        } else {
            text = new String(bytes, charset);
        }
        return html ? repairHtml(text) : repair(text);
    }

    /** us-ascii, ISO-8859-*, windows-125*: a charset of one byte per letter. */
    static boolean singleByte(Charset charset) {
        String name = charset.name().toLowerCase(Locale.ROOT);
        return name.equals("us-ascii") || name.startsWith("iso-8859-") || name.startsWith("windows-125")
                || name.startsWith("x-iso-8859-") || name.startsWith("x-windows-125");
    }

    private static boolean high(byte[] bytes) {
        for (byte value : bytes) if (value < 0) return true;
        return false;
    }

    /** The bytes as UTF-8, or null when they are not valid UTF-8 (malformed, overlong, a surrogate, too large). */
    static String strictUtf8(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException notUtf8) {
            return null;
        }
    }

    /* ================================================================== repairing text */

    /** Plain text read back when the whole of it is UTF-8 read as a single-byte charset (see the class); else as it is. */
    public static String repair(String text) {
        return repair(text, false);
    }

    /**
     * The same for HTML as the sanitiser writes it: a no-break space stands there as "&nbsp;", also where it was the
     * second byte of a broken letter ("Â&nbsp;" for a no-break space, "Ã&nbsp;" for "à").
     */
    public static String repairHtml(String html) {
        return repair(html, true);
    }

    private static String repair(String text, boolean html) {
        if (text == null || text.isEmpty()) return text;
        String current = text;
        for (int round = 0; round < 3; round++) {
            int before = markers(current, html);
            if (before == 0) return current;
            String back = undo(current, html);
            if (back == null || back.equals(current) || markers(back, html) >= before) return current;
            current = back;
        }
        return current;
    }

    /**
     * How many broken letters text holds: complete, valid UTF-8 sequences of two to four bytes written in the
     * characters of windows-1252 / ISO-8859-1 ("Ã¶", "Ä±", "â€“", "ðŸ˜Š"), and "â€" + U+FFFD. Genuine text has none:
     * "Café", "SÃO", "Äpfel", "Århus", "Âge" hold no lead character followed by its continuation characters. A sequence
     * with a no-break space in it ("Â" + no-break space, "Ã&nbsp;" for "à") is repaired with the others but never
     * counted: a genuine "Ã" or "Â" before a no-break space alone starts no repair.
     */
    static int markers(String text, boolean html) {
        if (text == null) return 0;
        int count = 0;
        int length = text.length();
        for (int index = 0; index < length; index++) {
            char c = text.charAt(index);
            if (c < 0xC2) continue;
            int lead = byteOf(c);
            int need = need(lead);
            if (need <= 0) continue;
            int[] sequence = new int[need + 1];
            sequence[0] = lead;
            int at = index + 1;
            boolean whole = true;
            boolean lost = false;
            for (int k = 1; k <= need; k++) {
                if (at >= length) {
                    whole = false;
                    break;
                }
                char next = text.charAt(at);
                if (next == '\uFFFD') {
                    lost = true;
                    sequence[k] = -1;
                    at++;
                    continue;
                }
                int value = byteOf(next);
                if (value < 0x80 || value > 0xBF || value == 0xA0) {
                    whole = false;
                    break;
                }
                sequence[k] = value;
                at++;
            }
            if (!whole) continue;
            if (lost ? lostFits(sequence) : codePoint(sequence) >= 0) {
                count++;
                index = at - 1;
            }
        }
        return count;
    }

    /**
     * The text read back: every character above ASCII must stand in a complete, valid UTF-8 sequence (else null).
     * Inside a sequence a no-break space may stand as "&nbsp;" (html) or, where the store made it a plain space, as a
     * space (plain text); a U+FFFD there makes the sequence one U+FFFD ("â€" + U+FFFD: ”). In HTML a no-break space
     * read back is written "&nbsp;", as the sanitiser writes it; in such plain text a space, and a letter whose last byte
     * was such a space keeps a space after it before a letter or digit (that text had joined the two spaces). A letter
     * the text was cut inside at its very end goes (Gmail's first words, a capped body).
     */
    static String undo(String text, boolean html) {
        int length = text.length();
        StringBuilder out = new StringBuilder(length);
        int index = 0;
        while (index < length) {
            char c = text.charAt(index);
            if (c < 0x80) {
                out.append(c);
                index++;
                continue;
            }
            int lead = byteOf(c);
            int need = need(lead);
            if (need <= 0) return null;
            int[] sequence = new int[need + 1];
            sequence[0] = lead;
            int at = index + 1;
            boolean lost = false;
            boolean spaceLast = false;
            for (int k = 1; k <= need; k++) {
                if (at >= length) {
                    /* The text was cut inside this letter (Gmail's first words, a capped body): the part goes. */
                    return out.toString();
                }
                char next = text.charAt(at);
                spaceLast = false;
                if (html && next == '&' && text.startsWith("&nbsp;", at)) {
                    sequence[k] = 0xA0;
                    at += 6;
                    continue;
                }
                if (!html && next == ' ') {
                    sequence[k] = 0xA0;
                    spaceLast = true;
                    at++;
                    continue;
                }
                if (next == '\uFFFD') {
                    lost = true;
                    sequence[k] = -1;
                    at++;
                    continue;
                }
                int value = byteOf(next);
                if (value < 0x80 || value > 0xBF) return null;
                sequence[k] = value;
                at++;
            }
            if (lost) {
                if (!lostFits(sequence)) return null;
                out.append(sequence.length == 3 && sequence[0] == 0xE2 && sequence[1] == 0x80 && sequence[2] == -1
                        ? '\u201D' : '\uFFFD');
            } else {
                int point = codePoint(sequence);
                if (point < 0) return null;
                if (html && point == 0xA0) {
                    /* In HTML a no-break space is written as the sanitiser writes it. */
                    out.append("&nbsp;");
                } else if (spaceLast && point == 0xA0) {
                    /* Text the store made from HTML wrote every no-break space as a space. */
                    out.append(' ');
                } else {
                    out.appendCodePoint(point);
                    /* That text also joined the space it made with the space after it ("Bien Ã vous" for "Bien à vous"):
                       before a letter or digit the space stays. */
                    if (spaceLast && at < length && Character.isLetterOrDigit(text.charAt(at))) out.append(' ');
                }
            }
            index = at;
        }
        return out.toString();
    }

    /**
     * A sequence with a lost byte (-1: a U+FFFD of the old read) whose known bytes can still be a valid sequence. The
     * second byte decides the overlong and surrogate cases of E0, ED, F0 and F4: lost there, it is no sequence.
     */
    private static boolean lostFits(int[] sequence) {
        int lead = sequence[0];
        int second = sequence[1];
        if (second < 0) return !(sequence.length >= 3 && (lead == 0xE0 || lead == 0xED || lead == 0xF0 || lead == 0xF4));
        if (lead == 0xE0 && second < 0xA0 || lead == 0xED && second > 0x9F) return false;
        if (lead == 0xF0 && second < 0x90 || lead == 0xF4 && second > 0x8F) return false;
        for (int k = 1; k < sequence.length; k++) if (sequence[k] != -1 && (sequence[k] < 0x80 || sequence[k] > 0xBF)) return false;
        return true;
    }

    /** The byte a character stands for in windows-1252 / ISO-8859-1 (and windows-1254's Turkish letters), or -1. */
    static int byteOf(char c) {
        return c < BYTE_OF.length ? BYTE_OF[c] : -1;
    }

    /** How many continuation bytes a lead byte needs (1 to 3), or -1 when the byte can start no sequence. */
    private static int need(int lead) {
        if (lead >= 0xC2 && lead <= 0xDF) return 1;
        if (lead >= 0xE0 && lead <= 0xEF) return 2;
        if (lead >= 0xF0 && lead <= 0xF4) return 3;
        return -1;
    }

    /** The code point of a complete sequence, or -1 when it is not valid UTF-8 (overlong, a surrogate, too large). */
    private static int codePoint(int[] sequence) {
        int lead = sequence[0];
        for (int k = 1; k < sequence.length; k++) if (sequence[k] < 0x80 || sequence[k] > 0xBF) return -1;
        switch (sequence.length) {
            case 2:
                return ((lead & 0x1F) << 6) | (sequence[1] & 0x3F);
            case 3: {
                if (lead == 0xE0 && sequence[1] < 0xA0) return -1;
                if (lead == 0xED && sequence[1] > 0x9F) return -1;
                return ((lead & 0x0F) << 12) | ((sequence[1] & 0x3F) << 6) | (sequence[2] & 0x3F);
            }
            case 4: {
                if (lead == 0xF0 && sequence[1] < 0x90) return -1;
                if (lead == 0xF4 && sequence[1] > 0x8F) return -1;
                return ((lead & 0x07) << 18) | ((sequence[1] & 0x3F) << 12) | ((sequence[2] & 0x3F) << 6) | (sequence[3] & 0x3F);
            }
            default:
                return -1;
        }
    }
}
