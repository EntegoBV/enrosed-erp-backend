package be.enrosed.assistant;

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
 * The only class of the ERP AI that knows Anthropic: one request, one structured answer. Model `claude-opus-5-5` by
 * default with effort low; no temperature, and a fallback model only for Gedeeld (read). 60 s and one retry; reading order lines (a PDF or a
 * photo, up to 80 lines back) gets 90 s. The key is the server's `ANTHROPIC_API_KEY`, the same one the mail app, the
 * bank AI and Factuur lezen use; without it, or with `enrosed.ai.enabled=false`, nothing here is offered. A refusal, a
 * cut-off answer and every failure become one calm Dutch 409; the log names the kind, the model, the time and the token
 * counts, never the content.
 */
@ApplicationScoped
public class ErpAiClient {
    private static final Logger LOG = Logger.getLogger(ErpAiClient.class);
    private static final String ANTHROPIC_HOST = "api.anthropic.com";
    private static final String DEFAULT_MODEL = "claude-opus-5-5";
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    static final Duration ORDER_TIMEOUT = Duration.ofSeconds(90);
    /* One query of a few dozen tokens, plus the model's thinking. */
    static final long QUESTION_MAX_TOKENS = 4096L;
    /* At most five short bullets and a suggestion, plus the thinking over up to 30 KB of figures. */
    static final long EXPLAIN_MAX_TOKENS = 8000L;
    /* Up to 80 lines of about eighty tokens each, plus the thinking over a document. */
    static final long ORDER_MAX_TOKENS = 16000L;
    /* Only {@link #read} (Gedeeld) asks for a fallback model on a refusal; the older requests stay as they were. */
    static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";

    @ConfigProperty(name = "enrosed.ai.api-key") Optional<String> apiKey;
    @ConfigProperty(name = "enrosed.ai.enabled", defaultValue = "true") boolean enabled;
    @ConfigProperty(name = "enrosed.ai.model", defaultValue = DEFAULT_MODEL) String model;
    @ConfigProperty(name = "enrosed.ai.insight.model", defaultValue = "claude-haiku-5-5") String insightModel;
    @ConfigProperty(name = "enrosed.ai.effort", defaultValue = "low") String effort;
    @ConfigProperty(name = "enrosed.ai.base-url") Optional<String> baseUrl;

    private volatile AnthropicClient client;

    /** Any failure to get a usable answer; the service answers it with the one calm 409. */
    public static final class AiFailed extends RuntimeException {
        AiFailed() {
            super(null, null, false, false);
        }
    }

    /** What came back: the answer, the model that served, the tokens, the stop reason and the time. */
    public record Reply<T>(T answer, String model, long inputTokens, long outputTokens, String stop, long millis) {}

    /** Whether the server has a key and the feature is on: without both the screens offer none of it. */
    public boolean available() {
        return enabled && apiKey.map(String::strip).filter(key -> !key.isEmpty()).isPresent();
    }

    public Reply<ErpAiPrompts.Query> question(String user) {
        return ask("question", questionParams(model(), user), TIMEOUT);
    }

    public Reply<ErpAiPrompts.Explanation> explain(String user) {
        return ask("explain", explainParams(model(), user), TIMEOUT);
    }

    /** A small, aggregate-only customer summary. Same schema and numeric checks as the other explanations. */
    Reply<ErpAiPrompts.Explanation> customerExplanation(String user) {
        return ask("customer", explanation(insightModel, user, 2600L, ErpAiPrompts.CUSTOMER_SYSTEM), Duration.ofSeconds(30));
    }

    /** A single bounded search over public company sources. No ERP tools or file access. */
    public com.anthropic.models.messages.Message searchCompany(String searchModel, String system, String identifiers, int maxUses, boolean readPages) {
        if (!available() || maxUses < 1 || maxUses > 3) throw new AiFailed();
        var params = com.anthropic.models.messages.MessageCreateParams.builder()
                .model(searchModel).maxTokens(3000).system(system).addUserMessage(identifiers)
                .outputConfig(com.anthropic.models.messages.OutputConfig.builder()
                        .effort(com.anthropic.models.messages.OutputConfig.Effort.LOW).build())
                .addTool(com.anthropic.models.messages.WebSearchTool20250305.builder().maxUses(maxUses).build());
        if (readPages) {
            // Hosted retrieval. The ERP never connects to model-provided domains or exposes application tools.
            params.addTool(com.anthropic.models.messages.WebFetchTool20250910.builder()
                    .maxUses(2).maxContentTokens(4500).build());
        }
        try {
            return client().withOptions(options -> options.maxRetries(0)).messages().create(params.build(),
                    RequestOptions.builder().timeout(Duration.ofSeconds(58)).build());
        } catch (com.anthropic.errors.BadRequestException | com.anthropic.errors.PermissionDeniedException rejected) {
            if (!readPages) throw rejected;
            return searchCompany(searchModel, system, identifiers, maxUses, false);
        }
    }

    /** Only the cited public excerpts are available in this second, tool-free step. */
    public <T> T companyFacts(String searchModel, String system, String excerpts, Class<T> format) {
        if (!available()) throw new AiFailed();
        var params = MessageCreateParams.builder().model(searchModel).maxTokens(4400)
                .system(system).addUserMessage(excerpts)
                .outputConfig(StructuredOutputConfig.<T>builder().format(format)
                        .effort(BetaOutputConfig.Effort.LOW).build()).build();
        var reply = client().withOptions(options -> options.maxRetries(0)).beta().messages().create(params,
                RequestOptions.builder().timeout(Duration.ofSeconds(42)).build());
        if (!BetaStopReason.END_TURN.equals(reply.stopReason().orElse(null))) {
            LOG.warnf("Company facts %s incomplete: %s (%d tokens)", format.getSimpleName(),
                    reply.stopReason().map(Object::toString).orElse("unknown"), reply.usage().outputTokens());
            throw new AiFailed();
        }
        return reply.content().stream().flatMap(block -> block.text().stream()).map(block -> block.text())
                .findFirst().orElseThrow(AiFailed::new);
    }

    /** `bytes` and `mediaType` are null without a file; the type is one of PDF, JPEG, PNG, GIF, WEBP, sniffed from the bytes. */
    public Reply<ErpAiPrompts.OrderReading> orderLines(byte[] bytes, String mediaType, String user) {
        return ask("order-lines", orderParams(model(), bytes, mediaType, user), ORDER_TIMEOUT);
    }

    /**
     * One piece of a user message for {@link #read}: a text, or a file (application/pdf, image/jpeg, image/png,
     * image/gif or image/webp, sniffed from the bytes by the caller).
     */
    public record Part(String text, byte[] bytes, String mediaType) {
        public static Part text(String text) {
            return new Part(text, null, null);
        }

        public static Part file(byte[] bytes, String mediaType) {
            return new Part(null, bytes, mediaType);
        }
    }

    /**
     * Gedeeld (2026-12-18): one structured answer to a fixed system text (sent as a cached block) and one user message
     * of several parts (a document, up to ten pictures, then the text). Same key, model, effort and trusted address as
     * the rest of the ERP AI, 60 s and one retry; a request the model's safety check declines runs on the API's default
     * fallback model (beta server-side-fallback-2026-07-01), as Factuur lezen does. The log line names the kind, model,
     * time, tokens and stop reason, never the content; every failure is {@link AiFailed}.
     */
    public <T> Reply<T> read(String kind, String system, Class<T> answer, List<Part> parts, long maxTokens) {
        return ask(kind, readParams(model(), system, answer, parts, maxTokens), TIMEOUT);
    }

    /** The {@link #read} request as it leaves; package-visible for an offline look at the JSON. */
    <T> StructuredMessageCreateParams<T> readParams(String wanted, String system, Class<T> answer, List<Part> parts, long maxTokens) {
        List<BetaContentBlockParam> blocks = new ArrayList<>();
        for (Part part : parts) {
            if (part.bytes() == null) {
                blocks.add(BetaContentBlockParam.ofText(BetaTextBlockParam.builder().text(part.text()).build()));
                continue;
            }
            String data = Base64.getEncoder().encodeToString(part.bytes());
            blocks.add("application/pdf".equals(part.mediaType())
                    ? BetaContentBlockParam.ofDocument(BetaRequestDocumentBlock.builder()
                            .source(BetaBase64PdfSource.builder().data(data).build()).build())
                    : BetaContentBlockParam.ofImage(BetaImageBlockParam.builder()
                            .source(BetaBase64ImageSource.builder().data(data).mediaType(imageType(part.mediaType())).build()).build()));
        }
        return MessageCreateParams.builder()
                .model(wanted)
                .maxTokens(maxTokens)
                .systemOfBetaTextBlockParams(List.of(BetaTextBlockParam.builder()
                        .text(system)
                        .cacheControl(BetaCacheControlEphemeral.builder().build())
                        .build()))
                .addUserMessageOfContentBlockParams(blocks)
                .addBeta(FALLBACK_BETA)
                .fallbacksDefault()
                .outputConfig(StructuredOutputConfig.<T>builder().format(answer).effort(effort()).build())
                .build();
    }

    /** The question request as it leaves; package-visible for an offline look at the JSON. */
    StructuredMessageCreateParams<ErpAiPrompts.Query> questionParams(String wanted, String user) {
        return MessageCreateParams.builder()
                .model(wanted)
                .maxTokens(QUESTION_MAX_TOKENS)
                .system(ErpAiPrompts.QUESTION_SYSTEM)
                .addUserMessage(user)
                .outputConfig(StructuredOutputConfig.<ErpAiPrompts.Query>builder()
                        .format(ErpAiPrompts.Query.class).effort(effort()).build())
                .build();
    }

    /** The explain request as it leaves; package-visible for an offline look at the JSON. */
    StructuredMessageCreateParams<ErpAiPrompts.Explanation> explainParams(String wanted, String user) {
        return explanation(wanted, user, EXPLAIN_MAX_TOKENS, ErpAiPrompts.EXPLAIN_SYSTEM);
    }

    private StructuredMessageCreateParams<ErpAiPrompts.Explanation> explanation(String wanted, String user, long limit, String system) {
        return MessageCreateParams.builder()
                .model(wanted)
                .maxTokens(limit)
                .system(system)
                .addUserMessage(user)
                .outputConfig(StructuredOutputConfig.<ErpAiPrompts.Explanation>builder()
                        .format(ErpAiPrompts.Explanation.class).effort(effort()).build())
                .build();
    }

    /** The order request as it leaves: the document or image block first (when there is a file), then the text. */
    StructuredMessageCreateParams<ErpAiPrompts.OrderReading> orderParams(String wanted, byte[] bytes, String mediaType, String user) {
        List<BetaContentBlockParam> blocks = new ArrayList<>();
        if (bytes != null && mediaType != null) {
            String data = Base64.getEncoder().encodeToString(bytes);
            blocks.add("application/pdf".equals(mediaType)
                    ? BetaContentBlockParam.ofDocument(BetaRequestDocumentBlock.builder()
                            .source(BetaBase64PdfSource.builder().data(data).build()).build())
                    : BetaContentBlockParam.ofImage(BetaImageBlockParam.builder()
                            .source(BetaBase64ImageSource.builder().data(data).mediaType(imageType(mediaType)).build()).build()));
        }
        blocks.add(BetaContentBlockParam.ofText(user));
        return MessageCreateParams.builder()
                .model(wanted)
                .maxTokens(ORDER_MAX_TOKENS)
                .system(ErpAiPrompts.ORDER_SYSTEM)
                .addUserMessageOfContentBlockParams(blocks)
                .outputConfig(StructuredOutputConfig.<ErpAiPrompts.OrderReading>builder()
                        .format(ErpAiPrompts.OrderReading.class).effort(effort()).build())
                .build();
    }

    private <T> Reply<T> ask(String kind, StructuredMessageCreateParams<T> params, Duration timeout) {
        String wanted = params.rawParams().model().asString();
        long started = System.nanoTime();
        StructuredMessage<T> message;
        try {
            message = client().beta().messages().create(params, RequestOptions.builder().timeout(timeout).build());
        } catch (BadRequestException failure) {
            LOG.warnf("ERP AI: %s refused as a bad request (%s)", kind, failure.type().map(Object::toString).orElse("?"));
            throw new AiFailed();
        } catch (UnauthorizedException | PermissionDeniedException failure) {
            LOG.warnf("ERP AI: the key was refused (%d)", failure.statusCode());
            throw new AiFailed();
        } catch (com.anthropic.errors.NotFoundException failure) {
            LOG.warnf("ERP AI: model %s is not available for this key", wanted);
            throw new AiFailed();
        } catch (AnthropicServiceException failure) {
            LOG.warnf("ERP AI: %s failed with status %d (%s)", kind, failure.statusCode(), failure.type().map(Object::toString).orElse("?"));
            throw new AiFailed();
        } catch (AnthropicIoException failure) {
            LOG.warnf("ERP AI: %s got no answer (%s)", kind, failure.getClass().getSimpleName());
            throw new AiFailed();
        } catch (RuntimeException failure) {
            LOG.warnf("ERP AI: %s failed (%s)", kind, failure.getClass().getSimpleName());
            throw new AiFailed();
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
            LOG.warnf("ERP AI: the %s answer could not be read (%s)", kind, unreadable.getClass().getSimpleName());
            throw new AiFailed();
        }
        if (served == null || served.isBlank()) served = wanted;
        LOG.infof("ERP AI: %s by %s in %d ms, %d in, %d out, stop %s", kind, served, millis, in, out, stop);
        if (BetaStopReason.REFUSAL.equals(stop) || BetaStopReason.MAX_TOKENS.equals(stop)) throw new AiFailed();
        T answer;
        try {
            answer = message.content().stream().flatMap(block -> block.text().stream()).map(block -> block.text()).findFirst().orElse(null);
        } catch (RuntimeException unreadable) {
            LOG.warnf("ERP AI: the %s answer by %s could not be read (%s)", kind, served, unreadable.getClass().getSimpleName());
            throw new AiFailed();
        }
        if (answer == null) {
            LOG.warnf("ERP AI: the %s answer by %s was empty", kind, served);
            throw new AiFailed();
        }
        return new Reply<>(answer, served, in, out, String.valueOf(stop), millis);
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
     * at what is sent): the key, the figures and the customer's order go along with every request, and nowhere else.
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
        LOG.warn("ERP AI: enrosed.ai.base-url is neither Anthropic's host nor this machine; the default address is used");
        return Optional.empty();
    }
}
