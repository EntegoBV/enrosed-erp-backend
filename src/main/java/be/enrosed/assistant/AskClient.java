package be.enrosed.assistant;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.BadRequestException;
import com.anthropic.errors.OverloadedException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.models.EnforcedSpendLimitReachedException;
import com.anthropic.models.beta.messages.BetaMessageParam;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaTool;
import com.anthropic.models.beta.messages.BetaToolChoice;
import com.anthropic.models.beta.messages.BetaToolChoiceAuto;
import com.anthropic.models.beta.messages.BetaToolChoiceNone;
import com.anthropic.models.beta.messages.BetaToolUnion;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.StructuredMessage;
import com.anthropic.models.beta.messages.StructuredMessageCreateParams;
import com.anthropic.models.beta.messages.StructuredOutputConfig;
import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The only class of "Vraag Enrosed" that knows Anthropic: one round of the conversation, with the read-only tools and
 * the answer in a fixed shape. The key, model, effort and base-url rule of the ERP AI (ErpAiClient): the server's
 * `ANTHROPIC_API_KEY`, `claude-opus-5-5` with effort low, the address only Anthropic's own host or this machine. A
 * question the model's safety check declines is run on a fallback model by the API itself (as the mail's drafts). No
 * retry but of a connection lost at once: every round gets what is left of the question's 45 seconds. Every failure becomes {@link Failed}
 * with one Dutch sentence; the log names the kind, the model, the time and the token counts, never the content.
 */
@ApplicationScoped
public class AskClient {
    private static final Logger LOG = Logger.getLogger(AskClient.class);
    private static final String ANTHROPIC_HOST = "api.anthropic.com";
    private static final String DEFAULT_MODEL = "claude-opus-5-5";
    private static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";
    /* A short answer in a fixed shape, plus the model's thinking over a few tool results. */
    static final long MAX_TOKENS = 8_000L;
    private static final Duration LOST_AT_ONCE = Duration.ofSeconds(1);

    static final String FAILED = "Vraag Enrosed kon dit nu niet beantwoorden. Probeer het opnieuw.";
    static final String BUSY = "Claude heeft het even te druk. Probeer het over een minuut opnieuw.";
    static final String KEY = "De AI-sleutel wordt geweigerd. Kijk ANTHROPIC_API_KEY op de server na.";
    static final String MONEY = "De limiet van het AI-account is bereikt. Kijk het na in de Anthropic Console.";
    static final String SLOW = "Dat duurde te lang. Stel de vraag wat korter of preciezer.";

    @ConfigProperty(name = "enrosed.ai.api-key") Optional<String> apiKey;
    @ConfigProperty(name = "enrosed.ai.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.ai.model", defaultValue = DEFAULT_MODEL) String model;
    @ConfigProperty(name = "enrosed.ai.effort", defaultValue = "low") String effort;
    @ConfigProperty(name = "enrosed.ai.base-url") Optional<String> baseUrl;

    private volatile AnthropicClient client;

    /** A round that gave no usable answer: the HTTP status for the app (409 or 429) and the sentence it shows. */
    public static final class Failed extends RuntimeException {
        final int status;

        Failed(int status, String sentence) {
            super(sentence, null, false, false);
            this.status = status;
        }
    }

    public boolean available() {
        return enabled && apiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
    }

    String model() {
        return model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
    }

    /**
     * The request of one round: the conversation so far, the tools, and the answer's shape. last: no more tool calls
     * (tool choice none), so the model answers with what it has.
     */
    StructuredMessageCreateParams<AskPrompts.Reply> params(List<BetaMessageParam> messages, List<BetaTool> tools, boolean last) {
        return MessageCreateParams.builder()
                .model(model())
                .maxTokens(MAX_TOKENS)
                .system(AskPrompts.SYSTEM)
                .messages(messages)
                .tools(tools.stream().map(BetaToolUnion::ofBetaTool).toList())
                .toolChoice(last ? BetaToolChoice.ofNone(BetaToolChoiceNone.builder().build())
                        : BetaToolChoice.ofAuto(BetaToolChoiceAuto.builder().build()))
                .addBeta(FALLBACK_BETA)
                .fallbacksDefault()
                .outputConfig(StructuredOutputConfig.<AskPrompts.Reply>builder().format(AskPrompts.Reply.class).effort(effort()).build())
                .build();
    }

    /** One round within the time left. */
    StructuredMessage<AskPrompts.Reply> round(StructuredMessageCreateParams<AskPrompts.Reply> params, Duration left) {
        try {
            return send(params, left);
        } catch (EnforcedSpendLimitReachedException failure) {
            LOG.warn("Vraag Enrosed: refused, the account's spend limit is reached");
            throw new Failed(409, MONEY);
        } catch (BadRequestException failure) {
            LOG.warnf("Vraag Enrosed: refused as a bad request (%s)", failure.type().map(Object::toString).orElse("?"));
            throw new Failed(409, FAILED);
        } catch (UnauthorizedException | PermissionDeniedException failure) {
            LOG.warnf("Vraag Enrosed: the key was refused (%d)", failure.statusCode());
            throw new Failed(409, KEY);
        } catch (com.anthropic.errors.NotFoundException failure) {
            LOG.warnf("Vraag Enrosed: model %s is not available for this key", model());
            throw new Failed(409, FAILED);
        } catch (RateLimitException | OverloadedException failure) {
            LOG.warnf("Vraag Enrosed: turned away, too busy (%d)", failure.statusCode());
            throw new Failed(429, BUSY);
        } catch (AnthropicServiceException failure) {
            LOG.warnf("Vraag Enrosed: failed with status %d (%s)", failure.statusCode(), failure.type().map(Object::toString).orElse("?"));
            throw new Failed(failure.statusCode() == 529 ? 429 : 409, failure.statusCode() == 529 ? BUSY : FAILED);
        } catch (AnthropicIoException failure) {
            LOG.warnf("Vraag Enrosed: got no answer in time (%s)", failure.getClass().getSimpleName());
            throw new Failed(409, SLOW);
        } catch (RuntimeException failure) {
            LOG.warnf("Vraag Enrosed: the round failed (%s)", failure.getClass().getSimpleName());
            throw new Failed(409, FAILED);
        }
    }

    /**
     * A connection kept from an earlier question may be closed by the other side since: that fails at once, before
     * anything was read, and is tried once more on a new one. A round that ran out of time is not.
     */
    private StructuredMessage<AskPrompts.Reply> send(StructuredMessageCreateParams<AskPrompts.Reply> params, Duration left) {
        long started = System.nanoTime();
        try {
            return client().beta().messages().create(params, RequestOptions.builder().timeout(left).build());
        } catch (AnthropicIoException failure) {
            Duration spent = Duration.ofNanos(System.nanoTime() - started);
            if (spent.compareTo(LOST_AT_ONCE) > 0) throw failure;
            return client().beta().messages().create(params, RequestOptions.builder().timeout(left.minus(spent)).build());
        }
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
                        .timeout(Duration.ofSeconds(45)).maxRetries(0);
                trustedBaseUrl().ifPresent(builder::baseUrl);
                client = builder.build();
            }
            return client;
        }
    }

    /**
     * Another address for the API is only taken when it is Anthropic's own host or this machine (a stand-in for looking
     * at what is sent): the key, the question and what the tools read go along with every round, and nowhere else.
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
        LOG.warn("Vraag Enrosed: enrosed.ai.base-url is neither Anthropic's host nor this machine; the default address is used");
        return Optional.empty();
    }
}
