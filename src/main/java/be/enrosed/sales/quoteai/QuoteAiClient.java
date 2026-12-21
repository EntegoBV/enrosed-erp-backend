package be.enrosed.sales.quoteai;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.BadRequestException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.StructuredMessage;
import com.anthropic.models.beta.messages.StructuredMessageCreateParams;
import com.anthropic.models.beta.messages.StructuredOutputConfig;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;

/**
 * The only class of "Versturen met AI" that knows Anthropic: one request, one plain-text answer (the extra words of a
 * quote mail). Model `claude-opus-5-5` by default with effort low; no temperature and no fallback models, as the other
 * AI features of this backend. 60 s and one retry. The key is the server's `ANTHROPIC_API_KEY`; without it, or with
 * `enrosed.sales.quote-ai.enabled=false`, nothing here is offered. A refusal, a cut-off or empty answer and every failure
 * become one calm Dutch 409; the log names the order, the model, the time and the token counts, never the content (the
 * cost record of every AI feature here).
 */
@ApplicationScoped
public class QuoteAiClient {
    private static final Logger LOG = Logger.getLogger(QuoteAiClient.class);
    private static final String ANTHROPIC_HOST = "api.anthropic.com";
    private static final String DEFAULT_MODEL = "claude-opus-5-5";
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    /* A few short paragraphs, plus the model's thinking over at most a dozen facts. */
    static final long MAX_TOKENS = 8000L;

    @ConfigProperty(name = "enrosed.sales.quote-ai.api-key") Optional<String> apiKey;
    @ConfigProperty(name = "enrosed.sales.quote-ai.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.sales.quote-ai.model", defaultValue = DEFAULT_MODEL) String model;
    @ConfigProperty(name = "enrosed.sales.quote-ai.effort", defaultValue = "low") String effort;
    @ConfigProperty(name = "enrosed.sales.quote-ai.base-url") Optional<String> baseUrl;

    private volatile AnthropicClient client;

    /** Any failure to get a usable answer; the service answers it with the one calm 409. */
    public static final class AiFailed extends RuntimeException {
        AiFailed() {
            super(null, null, false, false);
        }
    }

    /** What came back: the text, the model that served, the tokens and the time. */
    public record Reply(String text, String model, long inputTokens, long outputTokens, long millis) {}

    /** Whether the server has a key and the feature is on: without both the send sheet offers no AI. */
    public boolean available() {
        return enabled && apiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
    }

    /** The extra message for one quote; {@code orderId} only names the request in the log. */
    public Reply write(long orderId, String system, String user) {
        String wanted = model();
        MessageCreateParams params = MessageCreateParams.builder()
                .model(wanted)
                .maxTokens(MAX_TOKENS)
                .system(system)
                .addUserMessage(user)
                .outputConfig(BetaOutputConfig.builder().effort(effort()).build())
                .build();
        long started = System.nanoTime();
        BetaMessage message;
        try {
            message = client().beta().messages().create(params, RequestOptions.builder().timeout(TIMEOUT).build());
        } catch (BadRequestException failure) {
            LOG.warnf("Quote AI: message for %d refused as a bad request (%s)", orderId, failure.type().map(Object::toString).orElse("?"));
            throw new AiFailed();
        } catch (UnauthorizedException | PermissionDeniedException failure) {
            LOG.warnf("Quote AI: the key was refused (%d)", failure.statusCode());
            throw new AiFailed();
        } catch (com.anthropic.errors.NotFoundException failure) {
            LOG.warnf("Quote AI: model %s is not available for this key", wanted);
            throw new AiFailed();
        } catch (AnthropicServiceException failure) {
            LOG.warnf("Quote AI: message for %d failed with status %d (%s)", orderId, failure.statusCode(),
                    failure.type().map(Object::toString).orElse("?"));
            throw new AiFailed();
        } catch (AnthropicIoException failure) {
            LOG.warnf("Quote AI: message for %d got no answer (%s)", orderId, failure.getClass().getSimpleName());
            throw new AiFailed();
        } catch (RuntimeException failure) {
            LOG.warnf("Quote AI: message for %d failed (%s)", orderId, failure.getClass().getSimpleName());
            throw new AiFailed();
        }
        long millis = (System.nanoTime() - started) / 1_000_000;
        BetaStopReason stop;
        String served;
        long in;
        long out;
        String text;
        try {
            stop = message.stopReason().orElse(null);
            served = message.model().asString();
            in = message.usage().inputTokens();
            out = message.usage().outputTokens();
            text = String.join("", message.content().stream()
                    .flatMap(block -> block.text().stream()).map(block -> block.text()).toList());
        } catch (RuntimeException unreadable) {
            LOG.warnf("Quote AI: the answer for %d could not be read (%s)", orderId, unreadable.getClass().getSimpleName());
            throw new AiFailed();
        }
        if (served == null || served.isBlank()) served = wanted;
        LOG.infof("Quote AI: message for %d by %s in %d ms, %d in, %d out, stop %s", orderId, served, millis, in, out, stop);
        if (BetaStopReason.REFUSAL.equals(stop) || BetaStopReason.MAX_TOKENS.equals(stop)) throw new AiFailed();
        if (text == null || text.isBlank()) {
            LOG.warnf("Quote AI: the answer for %d by %s was empty", orderId, served);
            throw new AiFailed();
        }
        return new Reply(text.strip(), served, in, out, millis);
    }

    /** Separate, staff-only planning response. Its text is never used as the body of a mail. */
    QuoteAiService.Plan advise(long orderId, String system, String user) {
        try {
            StructuredMessageCreateParams<QuoteAiService.Plan> params = MessageCreateParams.builder()
                    .model(model()).maxTokens(MAX_TOKENS).system(system).addUserMessage(user)
                    .outputConfig(StructuredOutputConfig.<QuoteAiService.Plan>builder()
                            .effort(effort()).format(QuoteAiService.Plan.class).build()).build();
            StructuredMessage<QuoteAiService.Plan> result = client().beta().messages()
                    .create(params, RequestOptions.builder().timeout(TIMEOUT).build());
            var stop = result.stopReason().orElse(null);
            if (BetaStopReason.REFUSAL.equals(stop) || BetaStopReason.MAX_TOKENS.equals(stop)) throw new AiFailed();
            LOG.infof("Quote AI: advice for %d by %s, %d tokens in, %d out", orderId, result.model().asString(),
                    result.usage().inputTokens(), result.usage().outputTokens());
            return result.content().stream().flatMap(part -> part.text().stream()).map(part -> part.text()).findFirst()
                    .orElseThrow(AiFailed::new);
        } catch (RuntimeException failure) {
            LOG.warnf("Quote AI: no usable advice for %d (%s)", orderId, failure.getClass().getSimpleName());
            throw new AiFailed();
        }
    }

    String model() {
        return model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
    }

    /** low, medium, high, xhigh or max; anything else is low. */
    private BetaOutputConfig.Effort effort() {
        return switch (effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT)) {
            case "medium" -> BetaOutputConfig.Effort.MEDIUM;
            case "high" -> BetaOutputConfig.Effort.HIGH;
            case "xhigh" -> BetaOutputConfig.Effort.XHIGH;
            case "max" -> BetaOutputConfig.Effort.MAX;
            default -> BetaOutputConfig.Effort.LOW;
        };
    }

    private AnthropicClient client() {
        AnthropicClient existing = client;
        if (existing != null) return existing;
        synchronized (this) {
            if (client == null) {
                AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder().apiKey(apiKey.orElse("").strip())
                        .timeout(TIMEOUT).maxRetries(1);
                trustedBaseUrl().ifPresent(builder::baseUrl);
                client = builder.build();
            }
            return client;
        }
    }

    /**
     * Another address for the API is only taken when it is Anthropic's own host or this machine (a stand-in for looking
     * at what is sent): the key and the facts of a customer's quote go along with every request, and nowhere else.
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
        LOG.warn("Quote AI: enrosed.sales.quote-ai.base-url is neither Anthropic's host nor this machine; the default address is used");
        return Optional.empty();
    }
}
