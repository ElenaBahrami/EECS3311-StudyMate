package studymate.agent;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;

import studymate.telemetry.TraceCapture;

class OpenAIAdapterTraceTest {
    @Test
    void recordsActualResponsesSdkCallAgainstLoopbackFixture() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var observed = new AtomicReference<String>();
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                observed.set(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
                byte[] response = """
                        {"output":[{"type":"message","id":"msg_fixture","role":"assistant","status":"completed",
                          "content":[{"type":"output_text","text":"A response from the local fixture.","annotations":[]}]}]}
                        """.getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        var spans = new ArrayList<SpanData>();
        SpanExporter exporter = new SpanExporter() {
            @Override
            public CompletableResultCode export(Collection<SpanData> batch) {
                spans.addAll(batch);
                return CompletableResultCode.ofSuccess();
            }
            @Override
            public CompletableResultCode flush() {
                return CompletableResultCode.ofSuccess();
            }
            @Override
            public CompletableResultCode shutdown() {
                return CompletableResultCode.ofSuccess();
            }
        };
        var client = OpenAIOkHttpClient.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .apiKey("fixture-api-key").maxRetries(0).build();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()) {
            var tracer = provider.get("fixture");
            var capture = new TraceCapture(tracer, "Bearer fixture-otel-secret");
            var root = tracer.spanBuilder("fixture root").startSpan();
            try (var scope = capture.openInput(root)) {
                var adapter = new OpenAIAdapter(client);
                String result = TraceCapture.tool("example", Map.of("prompt", "fixture-otel-secret"),
                        () -> adapter.generate("Course notes. fixture-otel-secret", "Summarize"),
                        ModelReply::getFinalPayload).getFinalPayload();
                assertEquals("A response from the local fixture.", result);
            } finally {
                root.end();
            }

            var json = new ObjectMapper();
            assertEquals("gpt-6-astra", json.readTree(observed.get()).path("model").textValue());
            assertTrue(observed.get().contains("fixture-otel-secret"), "Only the trace copy should be redacted");
            assertEquals(3, spans.size());
            var model = spans.stream().filter(span -> span.getName().startsWith("responses ")).findFirst().orElseThrow();
            var tool = spans.stream().filter(span -> span.getName().equals("execute_tool example")).findFirst().orElseThrow();
            assertEquals(tool.getSpanId(), model.getParentSpanId());
            assertEquals(root.getSpanContext().getTraceId(), model.getTraceId());
            assertEquals(StatusCode.OK, model.getStatus().getStatusCode());
            assertEquals("text_completion", model.getAttributes().get(AttributeKey.stringKey("gen_ai.operation.name")));
            var inputs = json.readTree(model.getAttributes().get(AttributeKey.stringKey("gen_ai.input.messages")));
            assertTrue(inputs.get(0).path("content").textValue().contains("Course notes. [REDACTED]"));
            var outputs = json.readTree(model.getAttributes().get(AttributeKey.stringKey("gen_ai.output.messages")));
            assertEquals("A response from the local fixture.", outputs.get(0).path("content").textValue());
            assertFalse(spans.toString().contains("fixture-api-key"));
            assertFalse(spans.toString().contains("fixture-otel-secret"));
        } finally {
            client.close();
            server.stop(0);
        }
    }
}
