package studymate.evaluation;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import studymate.agent.ModelReply;
import studymate.repository.StudyRepository;

class EvalTelemetryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;

    @Test
    void eachInputUsesItsOwnSettingsAndSpansWhileRetainingSessionState() throws Exception {
        Path asset = Files.writeString(directory.resolve("notes.txt"), "Strategy uses interchangeable algorithms.");
        var exports = new ArrayList<RecordingExporter>();
        try (var repository = new StudyRepository("jdbc:sqlite::memory:")) {
            var session = new EvaluationSession(repository, (context, instructions) -> {
                if (instructions.startsWith("Classify")) {
                    String input = JSON.readTree(context).path("currentMessage").textValue();
                    return ModelReply.finalReply(input.startsWith("Import")
                            ? "{\"action\":\"IMPORT\",\"file\":\"notes.txt\"}"
                            : "{\"action\":\"SUMMARY\"}");
                }
                assertTrue(context.contains("interchangeable algorithms"));
                return ModelReply.finalReply("Strategy uses interchangeable algorithms.");
            }, new EvaluationAssets(asset.getParent()));
            String input = line("first", "Import notes.txt", settings("first-token"))
                    + line("second", "Summarize", settings("second-token"));
            var output = new ByteArrayOutputStream();
            EvalMain.runSession(new ByteArrayInputStream(input.getBytes(UTF_8)), output, session,
                    settings -> EvalTrace.fromSettings(settings, config -> {
                        int index = exports.size();
                        assertEquals(index == 0 ? "Bearer first-token" : "Bearer second-token", config.authorization());
                        assertEquals(index == 0 ? "http://localhost:4318/v1/traces" : "http://localhost:4319/v1/traces", config.endpoint());
                        var exporter = new RecordingExporter(true);
                        exports.add(exporter);
                        return exporter;
                    }));

            List<String> lines = output.toString(UTF_8).lines().toList();
            assertEquals(2, lines.size());
            for (String line : lines) {
                assertTrue(JSON.readTree(line).path("telemetry_export_ok").booleanValue());
            }
            assertTrue(JSON.readTree(lines.getLast()).path("output").textValue().contains("interchangeable algorithms"));

            var first = exports.getFirst();
            var second = exports.getLast();
            var firstRoot = first.span("invoke_agent studymate");
            var secondRoot = second.span("invoke_agent studymate");
            assertEquals("first", JSON.readTree(lines.getFirst()).path("id").asText());
            assertEquals("second", JSON.readTree(lines.getLast()).path("id").asText());
            assertEquals(1, firstRoot.getAttributes().size());
            assertEquals(1, secondRoot.getAttributes().size());
            assertNotEquals(firstRoot.getTraceId(), secondRoot.getTraceId());
            var imported = first.span("execute_tool import_material");
            assertEquals(firstRoot.getSpanId(), imported.getParentSpanId());
            assertEquals("notes.txt", JSON.readTree(attr(imported, "gen_ai.tool.call.arguments")).path("file").asText());
            assertEquals(1, JSON.readTree(attr(imported, "gen_ai.tool.call.result")).path("chunks").asInt());
            var summary = second.span("execute_tool summarise_materials");
            var retrieve = second.span("execute_tool retrieve");
            assertEquals(summary.getSpanId(), retrieve.getParentSpanId());
            assertEquals(secondRoot.getTraceId(), retrieve.getTraceId());
            assertTrue(attr(retrieve, "gen_ai.tool.call.result").contains("interchangeable algorithms"));
            assertEquals(3, second.spans.size(), "A fake model must not generate an OpenAI span");
            assertTrue(first.closed);
            assertTrue(second.closed);
        }
    }

    @Test
    void exportFailureReturnsActualAnswerAndDoesNotRepeatToolOrLeakErrorDetails() throws Exception {
        var exporter = new RecordingExporter(false);
        try (var repository = new StudyRepository("jdbc:sqlite::memory:")) {
            var session = new EvaluationSession(repository, (context, instructions) -> fail("Unexpected model call"),
                    new EvaluationAssets(null));
            String input = line("reject", "confirm revision", settings("first-token"));
            var output = new ByteArrayOutputStream();
            EvalMain.runSession(new ByteArrayInputStream(input.getBytes(UTF_8)), output, session,
                    settings -> EvalTrace.fromSettings(settings, config -> exporter));
            var response = JSON.readTree(output.toString(UTF_8));
            assertFalse(response.path("telemetry_export_ok").booleanValue());
            assertTrue(response.path("output").textValue().contains("no pending"));
            var failed = exporter.span("execute_tool confirm_revision");
            assertEquals(StatusCode.ERROR, failed.getStatus().getStatusCode());
            assertEquals("{\"error\":\"IllegalStateException\"}", attr(failed, "gen_ai.tool.call.result"));
            assertEquals(List.of("error.IllegalStateException"),
                    failed.getEvents().stream().map(event -> event.getName()).toList());
            assertTrue(failed.getEvents().getFirst().getAttributes().isEmpty());
            assertEquals(2, exporter.spans.size());
            assertTrue(exporter.closed);
        }
    }

    @Test
    void truthfulFlagRequiresEveryAsynchronousExportToSucceedBeforeResponse() throws Exception {
        RecordingExporter exporter = new RecordingExporter(true) {
            @Override
            public CompletableResultCode export(Collection<SpanData> spans) {
                super.export(spans);
                CompletableResultCode pending = new CompletableResultCode();
                Thread.ofVirtual().start(pending::succeed);
                return pending;
            }
        };
        var watched = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] bytes, int offset, int length) {
                assertTrue(exporter.closed, "Trace delivery and cleanup precede the protocol response");
                super.write(bytes, offset, length);
            }
        };
        try (var repository = new StudyRepository("jdbc:sqlite::memory:")) {
            var session = new EvaluationSession(repository, (context, prompt) -> fail("Unexpected model"),
                    new EvaluationAssets(null));
            String input = line("async", "", settings("first-token"));
            EvalMain.runSession(new ByteArrayInputStream(input.getBytes(UTF_8)), watched, session,
                    settings -> EvalTrace.fromSettings(settings, config -> exporter));
            assertTrue(JSON.readTree(watched.toString(UTF_8)).path("telemetry_export_ok").booleanValue());
        }
    }

    @Test
    void configuredAuthorizationAndCredentialPatternsAreRedactedFromRequestAndToolData() throws Exception {
        Files.writeString(directory.resolve("notes.txt"),
                "Strategy evidence. Authorization: Bearer bearer-example. api_key=\"unlabelled-api-value\" known-secret-value");
        var exporter = new RecordingExporter(true);
        try (var repository = new StudyRepository("jdbc:sqlite::memory:")) {
            var session = new EvaluationSession(repository, (context, instructions) -> {
                if (instructions.startsWith("Classify")) {
                    var input = JSON.readTree(context).path("currentMessage").asText();
                    return ModelReply.finalReply(input.startsWith("Import") ? "{\"action\":\"IMPORT\",\"file\":\"notes.txt\"}"
                            : "{\"action\":\"SUMMARY\"}");
                }
                return ModelReply.finalReply("echo: known-secret-value; password=other-password");
            }, new EvaluationAssets(directory));

            session.answer("Import notes.txt");
            try (var trace = EvalTrace.fromSettings(settings("known-secret-value"), config -> exporter)) {
                trace.answer("Summarize", session);
                assertTrue(trace.delivered());
            }
            String observed = exporter.spans.stream().map(span -> span.getAttributes().toString())
                    .reduce("", (left, right) -> left + right);
            for (String secret : List.of("known-secret-value", "bearer-example", "unlabelled-api-value", "other-password")) {
                assertFalse(observed.contains(secret), secret);
            }
            assertTrue(observed.contains("[REDACTED]"));
            assertTrue(observed.contains("Strategy evidence"));
        }
    }

    @Test
    void httpExporterRequiresFullKumaAcceptanceAndKeepsBearerOutOfThePayload() throws Exception {
        var received = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/traces", exchange -> {
            try (exchange) {
                String bearer = exchange.getRequestHeaders().getFirst("Authorization");
                byte[] payload = exchange.getRequestBody().readAllBytes();
                received.add(bearer + "\n" + new String(payload, UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "application/x-protobuf");
                if ("Bearer rejected-lease".equals(bearer)) {
                    // ExportTraceServiceResponse.partial_success.rejected_spans = 1.
                    byte[] partial = {0x0a, 0x02, 0x08, 0x01};
                    exchange.sendResponseHeaders(200, partial.length);
                    exchange.getResponseBody().write(partial);
                } else {
                    exchange.sendResponseHeaders(200, -1);
                }
            }
        });
        server.start();
        try (var repository = new StudyRepository("jdbc:sqlite::memory:")) {
            var session = new EvaluationSession(repository, (context, instructions) -> fail("Unexpected model"),
                    new EvaluationAssets(null));
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/traces";
            var accepted = settings("accepted-lease").put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", url);
            var rejected = settings("rejected-lease").put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", url);
            String input = line("request-accepted", "", accepted) + line("request-rejected", "", rejected);
            var output = new ByteArrayOutputStream();
            EvalMain.runSession(new ByteArrayInputStream(input.getBytes(UTF_8)), output, session);
            var lines = output.toString(UTF_8).lines().toList();
            assertTrue(JSON.readTree(lines.getFirst()).path("telemetry_export_ok").booleanValue());
            assertFalse(JSON.readTree(lines.getLast()).path("telemetry_export_ok").booleanValue());
            assertEquals(2, received.size());
            assertTrue(received.getFirst().startsWith("Bearer accepted-lease\n"));
            assertTrue(received.getLast().startsWith("Bearer rejected-lease\n"));
            String firstPayload = received.getFirst().split("\n", 2)[1];
            assertEquals("request-accepted", JSON.readTree(lines.getFirst()).path("id").asText());
            assertEquals("request-rejected", JSON.readTree(lines.getLast()).path("id").asText());
            assertTrue(firstPayload.contains("invoke_agent studymate"));
            assertFalse(firstPayload.contains("request-accepted"));
            assertFalse(firstPayload.contains("accepted-lease"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void invalidSettingsNeverConstructAnExporter() throws Exception {
        var config = settings("first-token");
        config.put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://user:secret@localhost:4318/v1/traces");
        try (var repository = new StudyRepository("jdbc:sqlite::memory:")) {
            var session = new EvaluationSession(repository, (context, instructions) -> fail("Unexpected model"),
                    new EvaluationAssets(null));
            var output = new ByteArrayOutputStream();
            String input = line("bad-settings", "", config);
            EvalMain.runSession(new ByteArrayInputStream(input.getBytes(UTF_8)), output, session,
                    settings -> EvalTrace.fromSettings(settings, ignored -> fail("Unsafe settings reached exporter")));
            assertEquals("bad-settings", JSON.readTree(output.toString(UTF_8)).path("id").asText());
            assertFalse(JSON.readTree(output.toString(UTF_8)).path("telemetry_export_ok").booleanValue());
        }
    }

    private static ObjectNode settings(String token) {
        return JSON.createObjectNode()
                .put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://localhost:"
                        + (token.equals("second-token") ? "4319" : "4318") + "/v1/traces")
                .put("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "http/protobuf")
                .put("OTEL_EXPORTER_OTLP_TRACES_HEADERS", "Authorization=Bearer " + token);
    }

    private static String line(String id, String input, JsonNode settings) throws Exception {
        return JSON.writeValueAsString(Map.of("id", id, "input", input, "otlp", settings)) + "\n";
    }

    private static String attr(SpanData span, String name) {
        return span.getAttributes().get(AttributeKey.stringKey(name));
    }

    private static class RecordingExporter implements SpanExporter {
        private final List<SpanData> spans = new ArrayList<>();
        private final boolean succeed;
        private boolean closed;

        RecordingExporter(boolean succeed) {
            this.succeed = succeed;
        }

        SpanData span(String name) {
            return spans.stream().filter(span -> name.equals(span.getName())).findFirst().orElseThrow();
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> batch) {
            spans.addAll(batch);
            return succeed ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            closed = true;
            return CompletableResultCode.ofSuccess();
        }
    }
}
