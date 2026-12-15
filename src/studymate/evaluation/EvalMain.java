package studymate.evaluation;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.function.Function;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import studymate.Main;
import studymate.agent.LLMClient;
import studymate.agent.ModelReply;
import studymate.agent.OpenAIAdapter;
import studymate.repository.StudyRepository;

public final class EvalMain {

    private EvalMain() {}

    public static void main(String[] args) {
        if (args.length != 1 || !"--eval-session".equals(args[0])) {
            Main.main(args);
            return;
        }

        OutputStream protocolOutput = System.out;
        System.setOut(System.err);
        String assetsDirectory = System.getenv("STUDYMATE_EVAL_ASSETS");
        try (StudyRepository repository = new StudyRepository("jdbc:sqlite::memory:")) {
            Path root = assetsDirectory == null || assetsDirectory.isBlank() ? null : Path.of(assetsDirectory);
            EvaluationSession session = new EvaluationSession(repository, lazyModel(), new EvaluationAssets(root));
            runSession(System.in, protocolOutput, session);
        } catch (Exception error) {
            System.err.println("Evaluation failed. Check Agent execution and Trace export.");
            System.exit(1);
        }
    }

    static void runSession(InputStream input, OutputStream output, EvaluationSession session) throws IOException {
        runSession(input, output, session, EvalTrace::fromSettings);
    }

    static void runSession(InputStream input, OutputStream output, EvaluationSession session,
                           Function<JsonNode, EvalTrace> openTrace) throws IOException {
        ObjectMapper json = new ObjectMapper().enable(
                DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
        try (BufferedReader in = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            PrintWriter out = new PrintWriter(output, true, StandardCharsets.UTF_8);
            String line;
            while ((line = in.readLine()) != null) {
                JsonNode request = json.readTree(line);
                JsonNode id = request.path("id");
                if (!id.isTextual() || !request.path("input").isTextual() || !request.path("otlp").isObject()) {
                    throw new IllegalArgumentException("Expected string id and input fields and an otlp object");
                }

                String answer;
                boolean delivered = false;
                EvalTrace trace = tryOpenTrace(openTrace, request.path("otlp"));
                if (trace == null) {
                    answer = session.answer(request.path("input").textValue());
                } else {
                    try {
                        answer = trace.answer(request.path("input").textValue(), session);
                        delivered = verifyDelivery(trace);
                    } finally {
                        try {
                            trace.close();
                        } catch (RuntimeException error) {
                            System.err.println("Trace exporter cleanup failed.");
                        }
                    }
                }
                if (!delivered) {
                    System.err.println("Trace export incomplete; returning the actual answer.");
                }
                String response = json.writeValueAsString(json.createObjectNode()
                        .put("id", id.textValue())
                        .put("output", answer)
                        .put("telemetry_export_ok", delivered));
                out.println(response);
                if (out.checkError()) {
                    throw new IllegalStateException("Response pipe closed");
                }
            }
        }
    }

    private static EvalTrace tryOpenTrace(Function<JsonNode, EvalTrace> openTrace, JsonNode settings) {
        try {
            return openTrace.apply(settings);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static boolean verifyDelivery(EvalTrace trace) {
        try {
            return trace.delivered();
        } catch (RuntimeException error) {
            return false;
        }
    }

    private static LLMClient lazyModel() {
        return new LLMClient() {
            private OpenAIAdapter adapter;

            @Override
            public ModelReply generate(String context, String instructions) throws Exception {
                if (adapter == null) {
                    adapter = new OpenAIAdapter();
                }
                return adapter.generate(context, instructions);
            }
        };
    }
}
