package be.enrosed.finance.reading;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.BadRequestException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.beta.messages.BetaBase64ImageSource;
import com.anthropic.models.beta.messages.BetaBase64PdfSource;
import com.anthropic.models.beta.messages.BetaCacheControlEphemeral;
import com.anthropic.models.beta.messages.BetaContentBlockParam;
import com.anthropic.models.beta.messages.BetaImageBlockParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaRequestDocumentBlock;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.BetaTextBlockParam;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.StructuredMessage;
import com.anthropic.models.beta.messages.StructuredMessageCreateParams;
import com.anthropic.models.beta.messages.StructuredOutputConfig;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The only class of invoice reading that knows Anthropic: one document, one structured answer. Model
 * `claude-opus-5-5` by default with effort medium and room for 16,000 tokens (its thinking counts towards them, and a
 * long invoice with sixty lines needs several thousand for the answer alone); 120 s per request, one retry. A request
 * the model's safety check declines runs on the API's default fallback model (beta server-side-fallback-2026-07-01).
 * The system text is fixed and sent as a cached block; what changes per reading follows the document. The key is the server's `ANTHROPIC_API_KEY`, the same one the mail app and the bank AI
 * use; without it, or with `enrosed.finance.reading.enabled=false`, nothing here is offered. Every failure becomes the
 * one calm Dutch 409; the log names the kind, the model, the time and the token counts, never the content.
 */
@ApplicationScoped
public class InvoiceReadingClient {
    private static final Logger LOG = Logger.getLogger(InvoiceReadingClient.class);
    private static final String ANTHROPIC_HOST = "api.anthropic.com";
    private static final String DEFAULT_MODEL = "claude-opus-5-5";
    /* A full answer with sixty lines is a few thousand tokens; the rest is room for the model's thinking. */
    static final long MAX_TOKENS = 16_000L;
    static final String DEFAULT_EFFORT = "medium";
    static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";
    private static final Duration TIMEOUT = Duration.ofSeconds(170);
    /** A failure within this time is worth one more try. */
    private static final long QUICK_FAILURE_SECONDS = 20;

    @ConfigProperty(name = "enrosed.finance.reading.api-key") Optional<String> apiKey;
    @ConfigProperty(name = "enrosed.finance.reading.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.finance.reading.model", defaultValue = DEFAULT_MODEL) String model;
    @ConfigProperty(name = "enrosed.finance.reading.effort", defaultValue = DEFAULT_EFFORT) String effort;
    @ConfigProperty(name = "enrosed.finance.reading.base-url") Optional<String> baseUrl;

    private volatile AnthropicClient client;

    /** Any failure to get a usable reading; the resource answers it with the one calm 409. */
    public static final class ReadingFailed extends RuntimeException {
        ReadingFailed() {
            super(null, null, false, false);
        }
    }

    /** What came back: the reading, the model that served, the tokens and the stop reason (for the log line). */
    public record Reply(InvoiceReadingPrompt.Reading reading, String model, long inputTokens, long outputTokens, String stop,
                        long millis) {}

    /** Whether the server has a key and the feature is on: without both the screens offer none of it. */
    public boolean available() {
        return enabled && apiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
    }

    /**
     * `mediaType` is one of application/pdf, image/jpeg, image/png, image/gif, image/webp, sniffed from the bytes;
     * `context` the user text after the document; `repair` null, or the findings of the server's checks for the one
     * repair round. `most` is the time in all; `again`: a quick failure (busy, a lost connection) is tried once more
     * within it, never a call that ran out of time.
     */
    public Reply read(byte[] bytes, String mediaType, String context, String repair, Duration most, boolean again) {
        String wanted = model();
        long started = System.nanoTime();
        StructuredMessage<InvoiceReadingPrompt.Reading> message;
        try {
            message = send(params(wanted, bytes, mediaType, context, repair), started, most, again);
        } catch (BadRequestException failure) {
            LOG.warnf("Invoice reading: refused as a bad request (%s)", failure.type().map(Object::toString).orElse("?"));
            throw new ReadingFailed();
        } catch (UnauthorizedException | PermissionDeniedException failure) {
            LOG.warnf("Invoice reading: the key was refused (%d)", failure.statusCode());
            throw new ReadingFailed();
        } catch (com.anthropic.errors.NotFoundException failure) {
            LOG.warnf("Invoice reading: model %s is not available for this key", wanted);
            throw new ReadingFailed();
        } catch (AnthropicServiceException failure) {
            LOG.warnf("Invoice reading: failed with status %d (%s)", failure.statusCode(), failure.type().map(Object::toString).orElse("?"));
            throw new ReadingFailed();
        } catch (AnthropicIoException failure) {
            LOG.warnf("Invoice reading: got no answer (%s)", failure.getClass().getSimpleName());
            throw new ReadingFailed();
        } catch (RuntimeException failure) {
            LOG.warnf("Invoice reading: failed (%s)", failure.getClass().getSimpleName());
            throw new ReadingFailed();
        }
        long millis = (System.nanoTime() - started) / 1_000_000;
        BetaStopReason stop;
        String served;
        long in;
        long out;
        try {
            stop = message.stopReason().orElse(null);
            served = message.model().asString();
            in = message.usage().inputTokens();
            out = message.usage().outputTokens();
        } catch (RuntimeException unreadable) {
            LOG.warnf("Invoice reading: the answer could not be read (%s)", unreadable.getClass().getSimpleName());
            throw new ReadingFailed();
        }
        if (served == null || served.isBlank()) served = wanted;
        if (BetaStopReason.REFUSAL.equals(stop) || BetaStopReason.MAX_TOKENS.equals(stop)) {
            LOG.infof("Invoice reading: - by %s in %d ms, %d in, %d out, stop %s", served, millis, in, out, stop);
            throw new ReadingFailed();
        }
        InvoiceReadingPrompt.Reading reading;
        try {
            reading = message.content().stream().flatMap(block -> block.text().stream()).map(block -> block.text()).findFirst().orElse(null);
        } catch (RuntimeException unreadable) {
            LOG.warnf("Invoice reading: the answer by %s could not be read (%s), stop %s", served, unreadable.getClass().getSimpleName(), stop);
            throw new ReadingFailed();
        }
        if (reading == null || reading.kind() == null || reading.kind().isBlank()) {
            LOG.warnf("Invoice reading: the answer by %s held no reading, stop %s", served, stop);
            throw new ReadingFailed();
        }
        return new Reply(reading, served, in, out, String.valueOf(stop), millis);
    }

    private StructuredMessage<InvoiceReadingPrompt.Reading> send(StructuredMessageCreateParams<InvoiceReadingPrompt.Reading> params, long started,
                                                                 Duration most, boolean again) {
        for (boolean last = !again; ; last = true) {
            Duration left = most.minusNanos(System.nanoTime() - started);
            try {
                return client().beta().messages().create(params, RequestOptions.builder().timeout(left).build());
            } catch (AnthropicServiceException | AnthropicIoException failure) {
                int status = failure instanceof AnthropicServiceException service ? service.statusCode() : 0;
                boolean passing = status == 0 || status == 408 || status == 409 || status == 429 || status >= 500;
                long spent = Duration.ofNanos(System.nanoTime() - started).toSeconds();
                if (last || !passing || spent > QUICK_FAILURE_SECONDS) throw failure;
                LOG.infof("Invoice reading: tried once more after %d s (%s)", spent, status == 0 ? "no answer" : String.valueOf(status));
                try {
                    Thread.sleep(1_500);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }

    /**
     * The request as it leaves: the fixed system text as one cached block, then one user message with the document
     * block, our details with his lists and the task, and in a repair round the findings; package-visible for an
     * offline look at the JSON.
     */
    StructuredMessageCreateParams<InvoiceReadingPrompt.Reading> params(String wanted, byte[] bytes, String mediaType, String context,
                                                                       String repair) {
        String data = Base64.getEncoder().encodeToString(bytes);
        BetaContentBlockParam document = "application/pdf".equals(mediaType)
                ? BetaContentBlockParam.ofDocument(BetaRequestDocumentBlock.builder()
                        .source(BetaBase64PdfSource.builder().data(data).build()).build())
                : BetaContentBlockParam.ofImage(BetaImageBlockParam.builder()
                        .source(BetaBase64ImageSource.builder().data(data).mediaType(imageType(mediaType)).build()).build());
        List<BetaContentBlockParam> user = new ArrayList<>();
        user.add(document);
        user.add(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(context).build()));
        if (repair != null) user.add(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(repair).build()));
        return MessageCreateParams.builder()
                .model(wanted)
                .maxTokens(MAX_TOKENS)
                .systemOfBetaTextBlockParams(List.of(BetaTextBlockParam.builder()
                        .text(InvoiceReadingPrompt.system())
                        .cacheControl(BetaCacheControlEphemeral.builder().build())
                        .build()))
                .addUserMessageOfContentBlockParams(user)
                /* A reading the strong model's safety check declines is run on a fallback model by the API itself. */
                .addBeta(FALLBACK_BETA)
                .fallbacksDefault()
                .outputConfig(StructuredOutputConfig.<InvoiceReadingPrompt.Reading>builder()
                        .format(InvoiceReadingPrompt.Reading.class).effort(effort()).build())
                .build();
    }

    private static BetaBase64ImageSource.MediaType imageType(String mediaType) {
        return switch (mediaType) {
            case "image/png" -> BetaBase64ImageSource.MediaType.IMAGE_PNG;
            case "image/gif" -> BetaBase64ImageSource.MediaType.IMAGE_GIF;
            case "image/webp" -> BetaBase64ImageSource.MediaType.IMAGE_WEBP;
            default -> BetaBase64ImageSource.MediaType.IMAGE_JPEG;
        };
    }

    String model() {
        return model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
    }

    /** low, medium, high, xhigh or max; anything else is medium. */
    private BetaOutputConfig.Effort effort() {
        return switch (effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT)) {
            case "low" -> BetaOutputConfig.Effort.LOW;
            case "high" -> BetaOutputConfig.Effort.HIGH;
            case "xhigh" -> BetaOutputConfig.Effort.XHIGH;
            case "max" -> BetaOutputConfig.Effort.MAX;
            default -> BetaOutputConfig.Effort.MEDIUM;
        };
    }

    private AnthropicClient client() {
        AnthropicClient existing = client;
        if (existing != null) return existing;
        synchronized (this) {
            if (client == null) {
                AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder().apiKey(apiKey.orElse("").strip())
                        .timeout(TIMEOUT).maxRetries(0);
                trustedBaseUrl().ifPresent(builder::baseUrl);
                client = builder.build();
            }
            return client;
        }
    }

    /**
     * Another address for the API is only taken when it is Anthropic's own host or this machine (a stand-in for looking
     * at what is sent): the key and the document go along with every reading, and they go nowhere else.
     */
    private Optional<String> trustedBaseUrl() {
        Optional<String> wanted = baseUrl.map(String::strip).filter(value -> !value.isEmpty());
        if (wanted.isEmpty()) return wanted;
        try {
            URI uri = URI.create(wanted.get());
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            boolean local = "http".equals(uri.getScheme()) && (host.equals("127.0.0.1") || host.equals("localhost"));
            boolean anthropic = "https".equals(uri.getScheme()) && host.equals(ANTHROPIC_HOST);
            if (local || anthropic) return wanted;
        } catch (IllegalArgumentException malformed) {
            /* falls through to the warning */
        }
        LOG.warn("Invoice reading: enrosed.finance.reading.base-url is neither Anthropic's host nor this machine; the default address is used");
        return Optional.empty();
    }
}
