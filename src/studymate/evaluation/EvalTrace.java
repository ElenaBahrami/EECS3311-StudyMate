package studymate.evaluation;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.fasterxml.jackson.databind.JsonNode;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import studymate.telemetry.TraceCapture;

final class EvalTrace implements AutoCloseable {
    private final CheckedExporter exporter;
    private final SdkTracerProvider provider;
    private final Tracer tracer;
    private final TraceCapture capture;

    private EvalTrace(SpanExporter delegate, String authorization) {
        exporter = new CheckedExporter(delegate);
        provider = SdkTracerProvider.builder()
                .setResource(Resource.create(Attributes.builder().put("service.name", "studymate").build()))
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
        tracer = provider.get("studymate.evaluation");
        capture = new TraceCapture(tracer, authorization);
    }

    static EvalTrace fromSettings(JsonNode settings) {
        return fromSettings(settings, config -> OtlpHttpSpanExporter.builder()
                .setEndpoint(config.endpoint())
                .addHeader("Authorization", config.authorization())
                .setTimeout(Duration.ofSeconds(3))
                .setComponentLoader(new KumaHttpAcknowledgement())
                .build());
    }

    static EvalTrace fromSettings(JsonNode settings, Function<Settings, SpanExporter> exporterFactory) {
        Settings config = Settings.parse(settings);
        return new EvalTrace(exporterFactory.apply(config), config.authorization());
    }

    String answer(String input, EvaluationSession session) {
        Span invocation = tracer.spanBuilder("invoke_agent studymate").setNoParent().startSpan();
        invocation.setAttribute("gen_ai.operation.name", "invoke_agent");
        // KUMA associates this trace with the input through the per-input OTLP lease.
        try (Scope ignored = capture.openInput(invocation)) {
            return session.answer(input);
        } catch (RuntimeException error) {
            TraceCapture.failed(invocation, error);
            throw error;
        } finally {
            invocation.end();
        }
    }

    boolean delivered() {
        boolean flushed = provider.forceFlush().join(4, TimeUnit.SECONDS).isSuccess();
        return !exporter.exports.isEmpty()
                && CompletableResultCode.ofAll(exporter.exports).join(4, TimeUnit.SECONDS).isSuccess()
                && flushed;
    }

    @Override
    public void close() {
        provider.close();
    }

    record Settings(String endpoint, String authorization) {
        private static Settings parse(JsonNode settings) {
            String endpoint = settings.path("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT").asText("");
            String protocol = settings.path("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL").asText("");
            String header = settings.path("OTEL_EXPORTER_OTLP_TRACES_HEADERS").asText("");
            URI uri = URI.create(endpoint);
            String prefix = "Authorization=Bearer ";
            if (!"http/protobuf".equals(protocol) || !header.startsWith(prefix)
                    || header.length() == prefix.length() || header.substring(prefix.length()).chars().anyMatch(c -> c <= 32 || c >= 127)
                    || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null
                    || uri.getFragment() != null || !"/v1/traces".equals(uri.getRawPath())) {
                throw new IllegalArgumentException("Invalid KUMA OTLP settings.");
            }
            return new Settings(endpoint, header.substring("Authorization=".length()));
        }

        @Override
        public String toString() {
            return "KUMA OTLP settings";
        }
    }

    private static final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;
        private final List<CompletableResultCode> exports = new ArrayList<>();

        private CheckedExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            CompletableResultCode result;
            try {
                result = delegate.export(spans);
            } catch (RuntimeException error) {
                result = CompletableResultCode.ofFailure();
            }
            exports.add(result);
            return result;
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }
}
