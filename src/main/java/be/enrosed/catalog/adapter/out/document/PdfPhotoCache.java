package be.enrosed.catalog.adapter.out.document;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The product photos of the sales and purchase PDFs as the PDF draws them (a data URI), by the photo's storage key and
 * the way it is drawn (2026-12-18). A storage key never changes its bytes (a new upload gets a new key, a sha256 key is
 * its own content) and the drawing is a pure function of the bytes, so a document gets exactly the picture it would make
 * itself; it skips reading the original (often several MB) and decoding it at full size. A quote with six products made
 * six full-resolution decodes per render: about 40 % of the PDF's time. Bounded by size, least recently used first;
 * only a picture that was made is kept, a failure is tried again next time.
 */
@ApplicationScoped
public class PdfPhotoCache {
    static final long MAX_CHARS = 8L * 1024 * 1024;
    private final Map<String, String> pictures = new LinkedHashMap<>(64, .75f, true);
    private long chars;

    /** The picture kept under this key, else the one {@code make} gives (kept when it is not empty). */
    public String get(String key, Supplier<String> make) {
        String known = known(key);
        if (known != null) return known;
        String made = make.get();
        if (made != null && !made.isEmpty()) keep(key, made);
        return made;
    }

    private synchronized String known(String key) {
        return pictures.get(key);
    }

    private synchronized void keep(String key, String picture) {
        if (picture.length() > MAX_CHARS / 8) return;
        String previous = pictures.put(key, picture);
        if (previous != null) chars -= previous.length();
        chars += picture.length();
        for (Iterator<String> oldest = pictures.values().iterator(); chars > MAX_CHARS && oldest.hasNext(); ) {
            chars -= oldest.next().length();
            oldest.remove();
        }
    }
}
