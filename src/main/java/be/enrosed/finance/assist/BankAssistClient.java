package be.enrosed.finance.assist;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.RequestOptions;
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
 * The only class of the bank assist that knows Anthropic: one request, one structured answer. Model `claude-opus-5-5`
 * by default with effort low; no temperature and no fallback models. 30 s and one retry; a proposal request for many
 * lines gets a little longer, since its answer grows with every line. The key is the server's `ANTHROPIC_API_KEY`, the
 * same one the mail app, the bank AI and Factuur lezen use; without it, or with `enrosed.finance.assist.enabled=false`,
 * nothing here is offered. Every failure becomes one calm Dutch 409; the log names the kind, the model, the time and
 * the token counts, never the content.
 */
@ApplicationScoped
public class BankAssistClient {
    private static final Logger LOG = Logger.getLogger(BankAssistClient.class);
    private static final String ANTHROPIC_HOST = "api.anthropic.com";
    private static final String DEFAULT_MODEL = "claude-opus-5-5";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    /* Up to 25 proposals of about a hundred tokens each, plus the model's thinking. */
    static final long PROPOSALS_MAX_TOKENS = 16000L;
    /* One filter of a few dozen tokens, plus the model's thinking. */
    static final long QUESTION_MAX_TOKENS = 4096L;

    @ConfigProperty(name = "enrosed.finance.assist.api-key") Optional<String> apiKey;
    @ConfigProperty(name = "enrosed.finance.assist.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.finance.assist.model", defaultValue = DEFAULT_MODEL) String model;
    @ConfigProperty(name = "enrosed.finance.assist.effort", defaultValue = "low") String effort;
    @ConfigProperty(name = "enrosed.finance.assist.base-url") Optional<String> baseUrl;

    private volatile AnthropicClient client;

    /** Any failure to get a usable answer; the service answers it with the one calm 409. */
    public static final class AssistFailed extends RuntimeException {
        AssistFailed() {
            super(null, null, false, false);
        }
    }

    /** What came back: the answer, the model that served, the tokens, the stop reason and the time. */
    public record Reply<T>(T answer, String model, long inputTokens, long outputTokens, String stop, long millis) {}

    /** Whether the server has a key and the feature is on: without both the screens offer none of it. */
    public boolean available() {
        return enabled && apiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
    }

    /** Proposals for `lines` bank lines; the time allowed grows by 3 s a line from 30 s, at most 2 minutes. */
    public Reply<BankAssistPrompt.ProposalList> proposals(String user, int lines) {
        Duration timeout = TIMEOUT.plusSeconds(3L * Math.max(0, Math.min(lines, 30)));
        return ask("proposals", proposalParams(model(), user), timeout);
    }

    public Reply<BankAssistPrompt.Filter> question(String user) {
        return ask("question", questionParams(model(), user), TIMEOUT);
    }

    /** The proposal request as it leaves; package-visible for an offline look at the JSON. */
    StructuredMessageCreateParams<BankAssistPrompt.ProposalList> proposalParams(String wanted, String user) {
        return params(wanted, BankAssistPrompt.ProposalList.class, BankAssistPrompt.PROPOSALS_SYSTEM, user, PROPOSALS_MAX_TOKENS);
    }

    /** The question request as it leaves; package-visible for an offline look at the JSON. */
    StructuredMessageCreateParams<BankAssistPrompt.Filter> questionParams(String wanted, String user) {
        return params(wanted, BankAssistPrompt.Filter.class, BankAssistPrompt.QUESTION_SYSTEM, user, QUESTION_MAX_TOKENS);
    }

    private <T> StructuredMessageCreateParams<T> params(String wanted, Class<T> shape, String system, String user, long maxTokens) {
        return MessageCreateParams.builder()
                .model(wanted)
                .maxTokens(maxTokens)
                .system(system)
                .addUserMessage(user)
                .outputConfig(StructuredOutputConfig.<T>builder().format(shape).effort(effort()).build())
                .build();
    }

    private <T> Reply<T> ask(String kind, StructuredMessageCreateParams<T> params, Duration timeout) {
        String wanted = params.rawParams().model().asString();
        long started = System.nanoTime();
        StructuredMessage<T> message;
        try {
            message = client().beta().messages().create(params, RequestOptions.builder().timeout(timeout).build());
        } catch (BadRequestException failure) {
            LOG.warnf("Bank assist: %s refused as a bad request (%s)", kind, failure.type().map(Object::toString).orElse("?"));
            throw new AssistFailed();
        } catch (UnauthorizedException | PermissionDeniedException failure) {
            LOG.warnf("Bank assist: the key was refused (%d)", failure.statusCode());
            throw new AssistFailed();
        } catch (com.anthropic.errors.NotFoundException failure) {
            LOG.warnf("Bank assist: model %s is not available for this key", wanted);
            throw new AssistFailed();
        } catch (AnthropicServiceException failure) {
            LOG.warnf("Bank assist: %s failed with status %d (%s)", kind, failure.statusCode(), failure.type().map(Object::toString).orElse("?"));
            throw new AssistFailed();
        } catch (AnthropicIoException failure) {
            LOG.warnf("Bank assist: %s got no answer (%s)", kind, failure.getClass().getSimpleName());
            throw new AssistFailed();
        } catch (RuntimeException failure) {
            LOG.warnf("Bank assist: %s failed (%s)", kind, failure.getClass().getSimpleName());
            throw new AssistFailed();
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
            LOG.warnf("Bank assist: the %s answer could not be read (%s)", kind, unreadable.getClass().getSimpleName());
            throw new AssistFailed();
        }
        if (served == null || served.isBlank()) served = wanted;
        LOG.infof("Bank assist: %s by %s in %d ms, %d in, %d out, stop %s", kind, served, millis, in, out, stop);
        if (BetaStopReason.REFUSAL.equals(stop) || BetaStopReason.MAX_TOKENS.equals(stop)) throw new AssistFailed();
        T answer;
        try {
            answer = message.content().stream().flatMap(block -> block.text().stream()).map(block -> block.text()).findFirst().orElse(null);
        } catch (RuntimeException unreadable) {
            LOG.warnf("Bank assist: the %s answer by %s could not be read (%s)", kind, served, unreadable.getClass().getSimpleName());
            throw new AssistFailed();
        }
        if (answer == null) {
            LOG.warnf("Bank assist: the %s answer by %s was empty", kind, served);
            throw new AssistFailed();
        }
        return new Reply<>(answer, served, in, out, String.valueOf(stop), millis);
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
     * at what is sent): the key and the bank texts go along with every request, and they go nowhere else.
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
        LOG.warn("Bank assist: enrosed.finance.assist.base-url is neither Anthropic's host nor this machine; the default address is used");
        return Optional.empty();
    }
}
