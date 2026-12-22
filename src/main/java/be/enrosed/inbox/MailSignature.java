package be.enrosed.inbox;

import java.util.ArrayList;
import java.util.List;

/**
 * Round 9 (be-build.md 6.2 D6, D7): the signature block and the legal footer of a mail's own part. Pure, on the lines
 * MailChain read. Only what is clearly one is taken off; in doubt nothing (a signature that stays in the bubble is the
 * safe side). Never for automatic mail, INTERLEAVED or WHOLE (MailChain does not ask then), never when nothing of the
 * own words would remain (MailChain undoes it then).
 */
final class MailSignature {
    private MailSignature() {}

    /** A signature longer than this many lines is no signature (rule 2 and 3 limit; rule 4 has its own 2 to 15). */
    private static final int MAX_SIGNATURE_LINES = 20;
    /** A footer paragraph is at least this long (D7). */
    private static final int FOOTER_CHARS = 120;

    /**
     * What was found: the signature lines [signatureStart, signatureEnd) of the own part, the footer from footerStart to
     * the end, a "-- " line that belongs to neither (delimiter), the program's signature block when that was the find.
     */
    record Found(MailChain.Box box, int signatureStart, int signatureEnd, int footerStart, int delimiter) {
        static final Found NONE = new Found(null, -1, -1, -1, -1);

        boolean any() {
            return signatureStart >= 0 || footerStart >= 0;
        }

        /** Whether line index of the own part is left out of the own words. */
        boolean drops(int index) {
            return (signatureStart >= 0 && index >= signatureStart && index < signatureEnd)
                    || (footerStart >= 0 && index >= footerStart) || index == delimiter;
        }

        String signature(List<MailChain.Line> own) {
            if (signatureStart < 0) return null;
            String text = MailChain.render(own.subList(signatureStart, Math.min(signatureEnd, own.size())), NONE, false);
            return text.isBlank() ? null : text;
        }

        String footer(List<MailChain.Line> own) {
            if (footerStart < 0 || footerStart >= own.size()) return null;
            String text = MailChain.render(own.subList(footerStart, own.size()), NONE, false);
            return text.isBlank() ? null : text;
        }
    }

    /** The signature and footer of the own part (lines of the own part, the program's signature blocks of the whole HTML). */
    static Found find(List<MailChain.Line> own, List<MailChain.Box> boxes) {
        return find(own, boxes, false, null);
    }

    /**
     * emptyAllowed (round 9 fix, EE-6): the mail carries a file or passes a mail on, so it may hold no words of its
     * own at all (be-contract.md 3.1: ownText "" for "a forward without a note, a mail that is only files"). A
     * signature the mail program marks, a "-- " block or a device line then comes off also when nothing stands above
     * it: an answer of only a file from the app is not its signature "Enrosed · preserved roses …" in the bubble and
     * in the row. sender: the display name of the mail's From, or null; an unmarked block comes off under no words
     * only when its first line names the sender (bare(), review F1/R1).
     */
    static Found find(List<MailChain.Line> own, List<MailChain.Box> boxes, boolean emptyAllowed, String sender) {
        int end = own.size();
        int footer = footer(own, 2);
        int limit = footer >= 0 ? footer : end;
        Found signature = signature(own, boxes, limit, emptyAllowed, sender);
        if (footer >= 0) {
            /* A footer needs a signature or a contact line before it, or a closing and three marks: a last paragraph of
               the writer's own that says "vertrouwelijk en uitsluitend bestemd voor ons team" is not a disclaimer. */
            boolean signed = signature.signatureStart >= 0;
            boolean closed = false;
            for (int index = 0; index < footer && !signed; index++) {
                signed = MailWords.contactLine(own.get(index).text);
                closed |= MailWords.closing(own.get(index).text);
            }
            if (!signed && closed) {
                footer = footer(own, 3);
                limit = footer >= 0 ? footer : end;
                signature = signature(own, boxes, limit, emptyAllowed, sender);
            } else if (!signed) {
                footer = -1;
            }
            if (footer < 0) signature = signature(own, boxes, end, emptyAllowed, sender);
        }
        if (signature.signatureStart < 0 && footer < 0) return Found.NONE;
        return new Found(signature.box, signature.signatureStart, signature.signatureEnd, footer, signature.delimiter);
    }

    /* ------------------------------------------------------------------ the signature (D6) */

    private static Found signature(List<MailChain.Line> own, List<MailChain.Box> boxes, int limit,
                                   boolean emptyAllowed, String sender) {
        Found found = marked(own, boxes, limit, emptyAllowed);
        if (found != null) return found;
        found = delimited(own, limit, emptyAllowed);
        if (found != null) return found;
        found = device(own, limit, emptyAllowed);
        if (found != null) return found;
        found = contact(own, limit);
        if (found == null && emptyAllowed) found = bare(own, limit, sender);
        return found != null ? found : Found.NONE;
    }

    /** Rule 1: a block the sender's mail program marks as its signature (with a "-- " block right before it). */
    private static Found marked(List<MailChain.Line> own, List<MailChain.Box> boxes, int limit, boolean emptyAllowed) {
        if (boxes == null || boxes.isEmpty()) return null;
        List<MailChain.Box> inside = new ArrayList<>();
        for (MailChain.Box box : boxes) if (box.start() < limit && box.end() > box.start()) inside.add(box);
        for (int at = 0; at < inside.size(); at++) {
            MailChain.Box box = inside.get(at);
            if (!words(own, box.start(), Math.min(box.end(), limit))) continue;
            int start = box.start();
            int end = Math.min(box.end(), limit);
            /* A box before it without words ("-- ", Gmail's signature prefix) belongs to it. */
            for (int before = at - 1; before >= 0; before--) {
                MailChain.Box earlier = inside.get(before);
                if (earlier.end() < start - 1 || words(own, earlier.start(), Math.min(earlier.end(), limit))) break;
                start = Math.min(start, earlier.start());
            }
            for (int after = at + 1; after < inside.size(); after++) {
                MailChain.Box later = inside.get(after);
                if (later.start() > end + 1) break;
                end = Math.max(end, Math.min(later.end(), limit));
            }
            if (!emptyAllowed && !words(own, 0, start)) return null;
            return new Found(box, start, end, -1, -1);
        }
        return null;
    }

    /** Rule 2: a line that is "-- " or "--"; the signature is what follows it. */
    private static Found delimited(List<MailChain.Line> own, int limit, boolean emptyAllowed) {
        for (int index = limit - 1; index >= 0; index--) {
            String text = own.get(index).text.strip();
            if (!"--".equals(text)) continue;
            if ((!emptyAllowed && !words(own, 0, index)) || !words(own, index + 1, limit)) return null;
            if (count(own, index + 1, limit) > MAX_SIGNATURE_LINES) return null;
            return new Found(null, index + 1, limit, -1, index);
        }
        return null;
    }

    /**
     * Rule 3: device lines ("Verstuurd vanaf mijn iPhone", "Get Outlook for iOS") at the very end of the own part: the
     * last lines with text, nothing after them but another device line or a bare link (at most three lines together).
     */
    private static Found device(List<MailChain.Line> own, int limit, boolean emptyAllowed) {
        int found = -1;
        int seen = 0;
        for (int index = Math.min(limit, own.size()) - 1; index >= 0 && seen < 3; index--) {
            MailChain.Line line = own.get(index);
            if (line.blank()) continue;
            seen++;
            if (MailWords.deviceLine(line.text)) {
                found = index;
                continue;
            }
            if (!linkOnly(line.text)) break;
        }
        if (found < 0 || (!emptyAllowed && !words(own, 0, found))) return null;
        return new Found(null, found, limit, -1, -1);
    }

    /** A line that is only a link ("<https://aka.ms/o0ukef>", "https://…"): what a plain part writes under a device line. */
    private static boolean linkOnly(String line) {
        String text = line.strip();
        return text.length() <= 300 && text.matches("<?(?:https?://|www\\.)\\S+>?");
    }

    /**
     * Rule 4: contact lines under the closing. The last closing with a line before it; the closing and up to two short
     * name lines right under it stay; what follows (after a blank line or not) is the signature when it is 2 to 15
     * lines, none longer than 120 characters, at least one says how to reach someone, its first line is a name or a
     * contact line, and none is a sentence (an order, a delivery address typed under "Bedankt!", a P.S.) or counts or
     * prices goods ("10 dozen Rosa 24").
     */
    private static Found contact(List<MailChain.Line> own, int limit) {
        List<Integer> filled = new ArrayList<>();
        for (int index = 0; index < limit; index++) if (!own.get(index).blank()) filled.add(index);
        if (filled.size() < 3) return null;
        /* The design's "last 60 % of the lines" counts the signature too; a short mail with a long signature has its
           closing earlier than that. The closing only needs a line before it. */
        int from = 1;
        int closing = -1;
        for (int at = filled.size() - 1; at >= from; at--) {
            if (MailWords.closing(own.get(filled.get(at)).text)) {
                closing = at;
                break;
            }
        }
        if (closing < 0) return null;
        int at = closing + 1;
        int names = 0;
        while (at < filled.size() && names < 2 && filled.get(at).intValue() == filled.get(at - 1).intValue() + 1
                && MailWords.nameLine(own.get(filled.get(at)).text) && !MailWords.contactLine(own.get(filled.get(at)).text)) {
            names++;
            at++;
        }
        if (at >= filled.size()) return null;
        int lines = filled.size() - at;
        if (lines < 2 || lines > 15) return null;
        if (!signatureShape(own.get(filled.get(at)).text)) return null;
        boolean reach = false;
        for (int index = at; index < filled.size(); index++) {
            String text = own.get(filled.get(index)).text;
            if (text.length() > 120 || sentence(text) || goods(text)) return null;
            reach |= MailWords.contactLine(text);
        }
        if (!reach) return null;
        return new Found(null, filled.get(at), limit, -1, -1);
    }

    /**
     * Round 9 fix (EE-6, narrowed after the review F1/R1), only for a mail that carries a file or passes a mail on
     * (emptyAllowed): its own part is nothing but a signature block that no program marked and no closing introduces
     * (Outlook writes its signature under an empty forward or an answer of only a file). Only when the block's first
     * line names the sender as the From header does (MailWords.namesSender: "Griet Van den Groot" for "Griet Van den
     * Groot <griet@…>"): a short note above an unmarked signature ("Hierbij de factuur", "Ter info", "Zie bijlage.") is
     * the writer's own words and stays, and the signature under it stays with it (the safe side). Further: 2 to 15
     * lines, none a sentence, a closing, a question or longer than 120 characters, at least two that say how to reach
     * someone. Its words are then no words of the mail (the row shows the files or the subject); they stay in
     * signatureText.
     */
    private static Found bare(List<MailChain.Line> own, int limit, String sender) {
        if (sender == null || sender.isBlank()) return null;
        List<Integer> filled = new ArrayList<>();
        for (int index = 0; index < Math.min(limit, own.size()); index++) {
            if (!own.get(index).blank()) filled.add(index);
        }
        if (filled.size() < 2 || filled.size() > 15) return null;
        String first = own.get(filled.get(0)).text;
        if (!MailWords.nameLine(first) || MailWords.contactLine(first) || !MailWords.namesSender(first, sender)) return null;
        int reach = 0;
        for (int index : filled) {
            String text = own.get(index).text;
            if (text.length() > 120 || sentence(text) || goods(text) || MailWords.closing(text) || text.strip().endsWith("?")) {
                return null;
            }
            if (MailWords.contactLine(text)) reach++;
        }
        return reach >= 2 ? new Found(null, filled.get(0), limit, -1, -1) : null;
    }

    /** The first line of a signature block: a name ("Anna Peeters", "Bloemenhuis Peeters") or a contact line. */
    private static boolean signatureShape(String first) {
        return MailWords.nameLine(first) || MailWords.contactLine(first);
    }

    private static final java.util.regex.Pattern POSTSCRIPT = java.util.regex.Pattern.compile("(?i)^p\\.?\\s?s\\b.*");

    /** "10 dozen", "5x", "3 cartons": a number and what it counts. No "st" or "box": those stand in addresses. */
    private static final java.util.regex.Pattern QUANTITY = java.util.regex.Pattern.compile(
            "(?iu)(?<![\\p{L}\\d.,/+-])\\d{1,3}(?:[. ]?\\d{3})?\\s?(?:x|×|(?:om)?do(?:os|zen)|kartons?|cartons?|kisten|stuks?|stk|stück"
                    + "|bossen|bosjes|pallets?|paletten|palettes?|colli|displays?|sets?|pcs|pieces|boxes|bo[iî]tes?|pi[eè]ces?"
                    + "|cajas?|piezas|unidades|scatole|pezzi|caixas?|peças|sztuk[ai]?|karton(?:y|ów)|adet|kutu)(?![\\p{L}\\d])");
    private static final java.util.regex.Pattern PRICE = java.util.regex.Pattern.compile("(?iu)€\\s?\\d|\\d\\s?€|\\d\\s?euro?(?!\\p{L})");
    /** "SARL au capital de 10 000 €" is a company's own line. */
    private static final java.util.regex.Pattern CAPITAL = java.util.regex.Pattern.compile("(?iu)capital|kapita");

    /** A line that counts or prices goods: an order under the closing, never how to reach someone. */
    static boolean goods(String line) {
        return QUANTITY.matcher(line).find() || PRICE.matcher(line).find() && !CAPITAL.matcher(line).find();
    }

    /**
     * A line that is the writer's sentence, never a signature's: a "PS" or "P.S.", or three or more lower-case words
     * with an end mark ("Graag 5 dozen wit leveren op:", "Bel me op 0475 12 34 56 als het niet lukt.").
     */
    static boolean sentence(String line) {
        String text = line.strip();
        if (POSTSCRIPT.matcher(text).matches()) return true;
        if (!(text.endsWith(".") || text.endsWith("!") || text.endsWith("?") || text.endsWith(":") || text.endsWith("。")
                || text.endsWith("？") || text.endsWith("！") || text.endsWith("："))) return false;
        int words = 0;
        for (String token : text.split("\\s+")) {
            String bare = token.replaceAll("^[\\p{Punct}\\p{IsPunctuation}]+|[\\p{Punct}\\p{IsPunctuation}]+$", "");
            if (bare.length() >= 2 && bare.codePoints().allMatch(Character::isLetter)
                    && bare.equals(bare.toLowerCase(java.util.Locale.ROOT))) words++;
        }
        return words >= 3;
    }

    /* ------------------------------------------------------------------ the footer (D7) */

    /**
     * Whole paragraphs at the very end of the own part: the first of 120 characters or more that holds marksNeeded
     * marker phrases of one language (two; three where only a closing stands before it), and the paragraphs after it
     * when each holds at least one. Never when no own words would remain before it. The line where it starts, or -1.
     */
    static int footer(List<MailChain.Line> own, int marksNeeded) {
        List<int[]> paragraphs = new ArrayList<>();
        int start = -1;
        for (int index = 0; index < own.size(); index++) {
            boolean blank = own.get(index).blank();
            if (!blank && start < 0) start = index;
            if (blank && start >= 0) {
                paragraphs.add(new int[] {start, index});
                start = -1;
            }
        }
        if (start >= 0) paragraphs.add(new int[] {start, own.size()});
        int found = -1;
        for (int at = paragraphs.size() - 1; at >= 0; at--) {
            int[] paragraph = paragraphs.get(at);
            String text = MailChain.render(own.subList(paragraph[0], paragraph[1]), Found.NONE, false);
            int marks = MailWords.footerMarks(text);
            if (marks < 1) break;
            if (marks >= marksNeeded && text.length() >= FOOTER_CHARS) found = paragraph[0];
        }
        if (found < 0 || !words(own, 0, found)) return -1;
        return found;
    }

    /* ------------------------------------------------------------------ under the quote */

    /** What the writer's lines under a quote are when they are not answers: a signature, a sign-off, or neither. */
    enum Under { SIGNATURE, SIGNOFF, NEITHER }

    /**
     * The lines with text that stand under a quote at the writer's own level. underQuestion: the quoted line right
     * above them asks something ("> Wat is het leveradres?"): then a block of contact lines is the answer, not a
     * signature. In doubt NEITHER (the caller shows the mail whole, INTERLEAVED).
     */
    static Under under(List<MailChain.Line> lines, boolean underQuestion) {
        if (lines.isEmpty()) return Under.SIGNATURE;
        String first = lines.get(0).text.strip();
        if ("--".equals(first) && lines.size() <= MAX_SIGNATURE_LINES) return Under.SIGNATURE;
        if (MailWords.deviceLine(first) && lines.size() <= 3) return Under.SIGNATURE;
        if (MailWords.closing(first) && lines.size() <= 3) {
            boolean names = true;
            for (int index = 1; index < lines.size(); index++) names &= MailWords.nameLine(lines.get(index).text);
            if (names) return Under.SIGNOFF;
        }
        if (lines.size() <= 8 && !underQuestion && signatureShape(first)) {
            boolean reach = false;
            for (MailChain.Line line : lines) {
                String text = line.text.strip();
                if (text.length() > 80 || text.endsWith("?") || sentence(text)) return Under.NEITHER;
                reach |= MailWords.contactLine(text) || MailWords.deviceLine(text);
            }
            if (reach) return Under.SIGNATURE;
        }
        return Under.NEITHER;
    }

    /* ------------------------------------------------------------------ helpers */

    /** Whether lines [from, to) of the own part hold words. */
    private static boolean words(List<MailChain.Line> own, int from, int to) {
        for (int index = Math.max(0, from); index < Math.min(to, own.size()); index++) {
            if (MailChain.hasWords(own.get(index).text)) return true;
        }
        return false;
    }

    private static int count(List<MailChain.Line> own, int from, int to) {
        int count = 0;
        for (int index = Math.max(0, from); index < Math.min(to, own.size()); index++) if (!own.get(index).blank()) count++;
        return count;
    }
}
