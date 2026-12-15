package studymate.evaluation;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import studymate.repository.StudyRepository;

class EvaluationProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FIRST = "{\"id\":\"révision-l📚\",\"input\":\"\",\"otlp\":{}}";
    private static final String SECOND = "{\"id\":\"002\",\"input\":\"confirm revision\",\"otlp\":{}}";

    @Test
    void emitsExactlyOneFlushedUtf8JsonLinePerRequestAndPreservesId() throws Exception {
        var output = new FlushTrackingOutput();
        run(FIRST + "\r\n" + SECOND, output);
        var lines = output.toString(UTF_8).lines().toList();
        assertEquals(2, lines.size());
        assertEquals(List.of(1L, 2L), output.flushedLineCounts.stream().distinct().toList());
        assertTrue(output.toString(UTF_8).endsWith("\n"));
        var first = JSON.readTree(lines.getFirst());
        var second = JSON.readTree(lines.getLast());
        assertEquals("révision-l📚", first.path("id").textValue());
        assertEquals("002", second.path("id").textValue());
        assertTrue(first.path("output").asText().contains("What would you like"));
        assertTrue(second.path("output").asText().contains("no pending"));
        assertEquals(3, first.size());
        assertEquals(JSON.getNodeFactory().booleanNode(false), first.path("telemetry_export_ok"));
    }

    @Test
    void cleanEofProducesNoExtraResponse() throws Exception {
        var output = new ByteArrayOutputStream();
        run("", output);
        assertEquals(0, output.size());
    }

    @ParameterizedTest
    @MethodSource("malformedRequests")
    void malformedRequestAbortsWithoutAnErrorEnvelopeOrProcessingLaterLines(String line) throws Exception {
        var output = new ByteArrayOutputStream();
        Exception failure = assertThrows(Exception.class,
                () -> run(FIRST + "\n" + line + "\n" + SECOND + "\n", output));
        assertTrue(failure instanceof IOException || failure instanceof IllegalArgumentException);
        var lines = output.toString(UTF_8).lines().toList();
        assertEquals(1, lines.size());
        assertEquals("révision-l📚", JSON.readTree(lines.getFirst()).path("id").textValue());
    }

    @Test
    void mainExitsOneForMalformedInputAndZeroForEof() throws Exception {
        assertLauncher("", 0);
        assertLauncher("not JSON\n", 1);
    }

    private static Stream<String> malformedRequests() {
        return Stream.of("", "not JSON", "null", "[]", "{}",
                "{\"id\":1,\"input\":\"\",\"otlp\":{}}",
                "{\"id\":\"abc\",\"input\":\"\",\"otlp\":[]}",
                "{\"id\":\"abc\",\"id\":\"def\",\"input\":\"\",\"otlp\":{}}",
                FIRST + " {}");
    }

    private static void run(String input, ByteArrayOutputStream output) throws Exception {
        try (var repository = new StudyRepository("jdbc:sqlite::memory:")) {
            var session = new EvaluationSession(repository, (context, instructions) -> fail("Unexpected model call"),
                    new EvaluationAssets(null));
            EvalMain.runSession(new ByteArrayInputStream(input.getBytes(UTF_8)), output, session);
        }
    }

    private static void assertLauncher(String input, int exitCode) throws IOException, InterruptedException {
        String executable = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        String java = Path.of(System.getProperty("java.home"), "bin", executable).toString();
        var builder = new ProcessBuilder(java, "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                EvalMain.class.getName(), "--eval-session");
        builder.environment().remove("OPENAI_API_KEY");
        builder.environment().remove("STUDYMATE_EVAL_ASSETS");
        Process process = builder.start();
        try {
            try (var stdin = process.getOutputStream()) {
                stdin.write(input.getBytes(UTF_8));
            }
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Evaluation process did not exit");
            assertEquals(exitCode, process.exitValue());
            assertEquals("", new String(process.getInputStream().readAllBytes(), UTF_8));
            if (exitCode == 1) {
                assertTrue(new String(process.getErrorStream().readAllBytes(), UTF_8).contains("Evaluation failed."));
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static final class FlushTrackingOutput extends ByteArrayOutputStream {
        private final java.util.ArrayList<Long> flushedLineCounts = new java.util.ArrayList<>();

        @Override
        public void flush() {
            flushedLineCounts.add(toString(UTF_8).chars().filter(ch -> ch == '\n').count());
        }
    }
}
