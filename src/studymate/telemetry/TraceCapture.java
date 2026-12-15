package studymate.telemetry;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.ContextKey;
import io.opentelemetry.context.Scope;

public final class TraceCapture {
    private static final ContextKey<TraceCapture> CURRENT = ContextKey.named("studymate-input-trace");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String REDACTED = "[REDACTED]";
    private static final Pattern SENSITIVE_NAME = Pattern.compile(
            "authorization|cookie|(?:api|private)[_-]?key|token|secret|password|credential|kuma[_-]?key",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SECRET_VALUES = Pattern.compile(
            "\\bBearer\\s+[^\\s\"',;}]+|\\b(?:sk-|ghp_|github_pat_)[a-z0-9_-]+"
            + "|-----BEGIN [^-\\r\\n]*PRIVATE KEY-----[\\s\\S]*?-----END [^-\\r\\n]*PRIVATE KEY-----",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern CREDENTIAL_FIELDS = Pattern.compile(
            "(?:authorization|cookie|(?:api|private)[_-]?key|token|secret|password|credential|kuma[_-]?key)"
            + "[\"']?\\s*[:=]\\s*(?:\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s,;}]+)",
            Pattern.CASE_INSENSITIVE);

    private final Tracer tracer;
    private final List<String> secrets;

    public TraceCapture(Tracer tracer, String authorization) {
        this.tracer = tracer;
        List<String> values = new ArrayList<>();
        if (!authorization.isBlank()) {
            values.add(authorization);
            values.add(authorization.substring("Bearer ".length()));
        }
        System.getenv().forEach((key, value) -> {
            if (SENSITIVE_NAME.matcher(key).find() && !value.isBlank()) {
                values.add(value);
            }
        });
        secrets = values.stream().distinct().sorted((first, second) -> Integer.compare(second.length(), first.length())).toList();
    }

    public Scope openInput(Span invocation) {
        return Context.root().with(invocation).with(CURRENT, this).makeCurrent();
    }

    private String redact(String text) {
        for (String secret : secrets) {
            text = text.replace(secret, REDACTED);
        }
        text = SECRET_VALUES.matcher(text).replaceAll(REDACTED);
        return CREDENTIAL_FIELDS.matcher(text).replaceAll(REDACTED);
    }

    public static <T, E extends Exception> T tool(String name, Map<String, ?> arguments,
            Operation<T, E> operation, Function<T, ?> evidence) throws E {
        TraceCapture capture = Context.current().get(CURRENT);
        if (capture == null) {
            return operation.execute();
        }

        Span span = capture.tracer.spanBuilder("execute_tool " + name).startSpan();
        span.setAttribute("gen_ai.operation.name", "execute_tool");
        span.setAttribute("gen_ai.tool.name", name);
        try (Scope ignored = span.makeCurrent()) {
            span.setAttribute("gen_ai.tool.call.arguments", capture.encode(arguments));
            T result = operation.execute();
            span.setAttribute("gen_ai.tool.call.result", capture.encode(evidence.apply(result)));
            span.setStatus(StatusCode.OK);
            return result;
        } catch (Exception error) {
            failed(span, error);
            span.setAttribute("gen_ai.tool.call.result", capture.encode(Map.of("error", error.getClass().getSimpleName())));
            throw error;
        } finally {
            span.end();
        }
    }

    public static <T, E extends Exception> T responses(String model, String input, Operation<T, E> operation,
            Function<T, String> output) throws E {
        TraceCapture capture = Context.current().get(CURRENT);
        if (capture == null) {
            return operation.execute();
        }

        Span span = capture.tracer.spanBuilder("responses " + model).setSpanKind(SpanKind.CLIENT).startSpan();
        // KUMA 0.3.10 recognizes text_completion for a text-in/text-out model call.
        span.setAttribute("gen_ai.operation.name", "text_completion");
        span.setAttribute("gen_ai.provider.name", "openai");
        span.setAttribute("gen_ai.request.model", model);
        try (Scope ignored = span.makeCurrent()) {
            span.setAttribute("gen_ai.input.messages", capture.message("user", input));
            T result = operation.execute();
            String body = output.apply(result);
            if (!body.isEmpty()) {
                span.setAttribute("gen_ai.output.messages", capture.message("assistant", body));
            }
            span.setStatus(StatusCode.OK);
            return result;
        } catch (Exception error) {
            failed(span, error);
            throw error;
        } finally {
            span.end();
        }
    }

    public static void failed(Span span, Exception error) {
        span.setStatus(StatusCode.ERROR);
        span.addEvent("error." + error.getClass().getSimpleName());
    }

    private String message(String role, String content) {
        return encode(List.of(Map.of("role", role, "content", content)));
    }

    private String encode(Object data) {
        return sanitize(JSON.valueToTree(data)).toString();
    }

    private JsonNode sanitize(JsonNode node) {
        if (node.isTextual()) {
            return TextNode.valueOf(redact(node.textValue()));
        }
        if (node.isObject()) {
            ObjectNode safe = JSON.createObjectNode();
            node.fields().forEachRemaining(field -> safe.set(redact(field.getKey()),
                    SENSITIVE_NAME.matcher(field.getKey().toLowerCase(Locale.ROOT)).find()
                            ? TextNode.valueOf(REDACTED) : sanitize(field.getValue())));
            return safe;
        }
        if (node.isArray()) {
            ArrayNode safe = JSON.createArrayNode();
            node.forEach(item -> safe.add(sanitize(item)));
            return safe;
        }
        return node;
    }

    @FunctionalInterface
    public interface Operation<T, E extends Exception> {
        T execute() throws E;
    }
}
