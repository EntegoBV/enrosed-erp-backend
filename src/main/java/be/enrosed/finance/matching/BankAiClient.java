package be.enrosed.finance.matching;

import be.enrosed.shared.BusinessRuleException;
import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.BadRequestException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.UnauthorizedException;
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
 * The only class of the bank matching that knows Anthropic: one question, one structured answer. Model
 * `claude-haiku-5-5` by default with effort low and room for 2,048 tokens (its thinking counts towards them); no
 * temperature and no fallback models (Haiku has none: a refusal stays a refusal). The key is the server's
 * `ANTHROPIC_API_KEY`, the same one the mail app uses; without it, or with `enrosed.finance.ai.enabled=false`, nothing
 * here is offered. Every failure becomes one calm Dutch 409; the log names the line, the model, the time and the
 * token counts, never the content.
 */
@ApplicationScoped
public class BankAiClient {
    private static final Logger LOG = Logger.getLogger(BankAiClient.class);
    private static final String ANTHROPIC_HOST = "api.anthropic.com";
    private static final String DEFAULT_MODEL = "claude-haiku-5-5";
    /* The answer itself is a few dozen tokens; the rest is room for the model's thinking. */
    private static final long MAX_TOKENS = 2048L;
    static final String FAILED = "De AI-dienst antwoordt niet. Probeer het later opnieuw.";

    @ConfigProperty(name = "enrosed.finance.ai.api-key") Optional<String> apiKey;
    @ConfigProperty(name = "enrosed.finance.ai.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.finance.ai.model", defaultValue = DEFAULT_MODEL) String model;
    @ConfigProperty(name = "enrosed.finance.ai.effort", defaultValue = "low") String effort;
    @ConfigProperty(name = "enrosed.finance.ai.base-url") Optional<String> baseUrl;

    private volatile AnthropicClient client;

    /** What came back: the pick (null when the model declined), whether it declined, the model that served, the tokens. */
    public record Reply(BankAiPrompt.Pick pick, boolean refused, String model, long inputTokens, long outputTokens) {}

    /** Whether the server has a key and the feature is on: without both the screens offer none of it. */
    public boolean available() {
        return enabled && apiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
    }

    public Reply ask(long lineId, String system, String user) {
        String wanted = model();
        long started = System.nanoTime();
        StructuredMessage<BankAiPrompt.Pick> message;
        try {
            StructuredMessageCreateParams<BankAiPrompt.Pick> params = MessageCreateParams.builder()
                    .model(wanted)
                    .maxTokens(MAX_TOKENS)
                    .system(system)
                    .addUserMessage(user)
                    .outputConfig(StructuredOutputConfig.<BankAiPrompt.Pick>builder().format(BankAiPrompt.Pick.class).effort(effort()).build())
                    .build();
            message = client().beta().messages().create(params);
        } catch (BadRequestException failure) {
            LOG.warnf("Bank AI: line %d refused as a bad request (%s)", lineId, failure.type().map(Object::toString).orElse("?"));
            throw failed();
        } catch (UnauthorizedException | PermissionDeniedException failure) {
            LOG.warnf("Bank AI: the key was refused (%d)", failure.statusCode());
            throw failed();
        } catch (com.anthropic.errors.NotFoundException failure) {
            LOG.warnf("Bank AI: model %s is not available for this key", wanted);
            throw failed();
        } catch (AnthropicServiceException failure) {
            LOG.warnf("Bank AI: line %d failed with status %d (%s)", lineId, failure.statusCode(), failure.type().map(Object::toString).orElse("?"));
            throw failed();
        } catch (AnthropicIoException failure) {
            LOG.warnf("Bank AI: line %d got no answer (%s)", lineId, failure.getClass().getSimpleName());
            throw failed();
        } catch (RuntimeException failure) {
            LOG.warnf("Bank AI: line %d failed (%s)", lineId, failure.getClass().getSimpleName());
            throw failed();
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
            LOG.warnf("Bank AI: the answer for line %d could not be read (%s)", lineId, unreadable.getClass().getSimpleName());
            throw failed();
        }
        if (served == null || served.isBlank()) served = wanted;
        LOG.infof("Bank AI: line %d by %s in %d ms, %d in, %d out, stop %s", lineId, served, millis, in, out, stop);
        if (BetaStopReason.REFUSAL.equals(stop)) return new Reply(null, true, served, in, out);
        if (BetaStopReason.MAX_TOKENS.equals(stop)) throw failed();
        BankAiPrompt.Pick pick;
        try {
            pick = message.content().stream().flatMap(block -> block.text().stream()).map(block -> block.text()).findFirst().orElse(null);
        } catch (RuntimeException unreadable) {
            LOG.warnf("Bank AI: the answer for line %d could not be read (%s)", lineId, unreadable.getClass().getSimpleName());
            throw failed();
        }
        if (pick == null) {
            LOG.warnf("Bank AI: the answer for line %d held no pick", lineId);
            throw failed();
        }
        return new Reply(pick, false, served, in, out);
    }

    private static BusinessRuleException failed() {
        return new BusinessRuleException(FAILED);
    }

    private String model() {
        return model == null || model.isBlank() ? DEFAULT_MODEL : model.strip();
    }

    /** low, medium or high; anything else is low. */
    private BetaOutputConfig.Effort effort() {
        return switch (effort == null ? "" : effort.strip().toLowerCase(Locale.ROOT)) {
            case "medium" -> BetaOutputConfig.Effort.MEDIUM;
            case "high" -> BetaOutputConfig.Effort.HIGH;
            default -> BetaOutputConfig.Effort.LOW;
        };
    }

    private AnthropicClient client() {
        AnthropicClient existing = client;
        if (existing != null) return existing;
        synchronized (this) {
            if (client == null) {
                AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder().apiKey(apiKey.orElse("").strip())
                        .timeout(Duration.ofSeconds(30)).maxRetries(1);
                trustedBaseUrl().ifPresent(builder::baseUrl);
                client = builder.build();
            }
            return client;
        }
    }

    /**
     * Another address for the API is only taken when it is Anthropic's own host or this machine (a stand-in for looking
     * at what is sent): the key goes along with every question, and it goes nowhere else.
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
        LOG.warn("Bank AI: enrosed.finance.ai.base-url is neither Anthropic's host nor this machine; the default address is used");
        return Optional.empty();
    }
}
