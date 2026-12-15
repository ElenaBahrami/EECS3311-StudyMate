package studymate.evaluation;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import studymate.agent.LLMClient;
import studymate.agent.ModelReply;
import studymate.repository.StudyRepository;

class EvaluationSessionTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SOURCE = Pattern.compile("\\[SOURCE ([a-f0-9-]+)");
    @TempDir Path directory;
    private StudyRepository repository;
    private FakeModel model;
    private EvaluationSession session;
    private Path assets;

    @BeforeEach
    void startSession() throws Exception {
        repository = new StudyRepository("jdbc:sqlite::memory:");
        assets = Files.createDirectory(directory.resolve("assets"));
        Files.writeString(assets.resolve("notes.txt"), "Strategy separates interchangeable algorithms.");
        model = new FakeModel();
        session = new EvaluationSession(repository, model, new EvaluationAssets(assets));
    }

    @AfterEach
    void closeSession() throws Exception {
        repository.close();
        assertTrue(model.responses.isEmpty(), "Every queued model response should have been used");
    }

    @Test
    void classifierReceivesNaturalLanguageAndClarificationState() {
        String input = "Could you bring some lecture material into my course?";
        model.responses.add((context, prompt) -> {
            assertEquals(input, context.path("currentMessage").asText());
            assertTrue(prompt.contains("Classify"));
            return ModelReply.finalReply("{\"action\":\"IMPORT\"}");
        });
        assertTrue(session.answer(input).contains("Which evaluation PDF or TXT"));

        model.responses.add((context, prompt) -> {
            assertEquals("notes.txt", context.path("currentMessage").asText());
            assertEquals("IMPORT", context.path("pending").path("action").asText());
            return ModelReply.finalReply("{\"action\":\"IMPORT\",\"file\":\"notes.txt\"}");
        });
        assertEquals("Imported notes.txt (1 text chunks).", session.answer("notes.txt"));

        model.reply("{\"action\":\"SUMMARY\"}");
        model.responses.add((context, prompt) -> {
            assertTrue(context.asText().contains("Strategy separates interchangeable algorithms."));
            assertTrue(prompt.contains("only"));
            return ModelReply.finalReply("Strategy separates interchangeable algorithms.");
        });
        assertEquals("Strategy separates interchangeable algorithms.", session.answer("What do my notes say overall?"));
    }

    @Test
    void missingMaterialsAndUnsupportedRequestsNeverInvokeContentGeneration() {
        model.reply("{\"action\":\"QUESTION\",\"question\":\"What is Strategy?\"}");
        assertTrue(session.answer("What is Strategy?").contains("Import a course PDF or TXT"));
        model.reply("{\"action\":\"UNSUPPORTED\"}");
        assertTrue(session.answer("Book me a vacation").startsWith("I can help with course materials"));
        assertTrue(repository.getAllMaterials().isEmpty());
    }

    @Test
    void restrictedImportsRejectTraversalSymlinksAndInventedFiles() throws Exception {
        Path outside = Files.writeString(directory.resolve("outside.txt"), "private content");
        Files.createSymbolicLink(assets.resolve("alias.txt"), outside);
        model.reply("{\"action\":\"IMPORT\",\"file\":\"../outside.txt\"}");
        assertTrue(session.answer("Import ../outside.txt").startsWith("Choose an available"));
        model.reply("{\"action\":\"IMPORT\",\"file\":\"alias.txt\"}");
        assertTrue(session.answer("Import alias.txt").startsWith("Choose an available"));
        model.reply("{\"action\":\"IMPORT\",\"file\":\"notes.txt\"}");
        assertTrue(session.answer("Import a file").startsWith("Which evaluation"));
        model.reply("{\"action\":\"IMPORT\",\"file\":\"notes.txt\"}");
        assertFalse(session.answer("Import ../notes.txt").startsWith("Imported"));
        assertTrue(repository.getAllMaterials().isEmpty());
    }

    @Test
    void invalidClassifierResponsesDoNotBecomeReportedOperations() {
        var router = new IntentRouter(model);
        model.reply("{\"action\":\"MADE_UP\"}");
        assertThrows(IOException.class, () -> router.route("Run something", null, ""));
        model.reply("{\"action\":\"IMPORT\"} {\"action\":\"QUIZ\"}");
        assertThrows(IOException.class, () -> router.route("Run something", null, ""));
        model.reply("{\"action\":\"UNSUPPORTED\",\"action\":\"IMPORT\",\"file\":\"notes.txt\"}");
        assertThrows(IOException.class, () -> router.route("Import notes.txt", null, ""));
        assertTrue(repository.getAllMaterials().isEmpty());
    }

    @Test
    void invalidGeneratedQuestionsCannotBecomeAQuizOrAResult() {
        importNotes();
        model.reply("{\"action\":\"QUIZ\",\"topic\":\"Strategy\",\"difficulty\":\"easy\",\"count\":1}");
        model.reply("QUESTION|00000000-0000-0000-0000-000000000000|Fake?|A|B|C|D|A|Fabricated source");
        model.reply("Still invalid");
        assertTrue(session.answer("Give me one easy Strategy question").contains("failed validation"));
        model.reply("{\"action\":\"GRADE\"}");
        assertTrue(session.answer("Grade my answers").contains("no ungraded quiz"));
        assertTrue(repository.loadAttempts(courseId()).isEmpty());
    }

    @Test
    void quizUsesOnlySubmittedChoicesAcrossTurnsAndCannotBeGradedTwice() {
        importNotes();
        model.reply("{\"action\":\"QUIZ\",\"topic\":\"Strategy\",\"difficulty\":\"easy\",\"count\":2}");
        model.responses.add((data, prompt) -> {
            var matcher = SOURCE.matcher(data.asText());
            assertTrue(matcher.find());
            String prefix = "QUESTION|" + matcher.group(1) + "|";
            return ModelReply.finalReply(prefix + "What is interchangeable?|Algorithms|Files|URLs|Views|A|Algorithms can vary.\n"
                    + prefix + "What does Strategy separate?|Algorithms|Files|URLs|Views|A|It separates the algorithms.");
        });
        var quiz = session.answer("Give me two easy questions about Strategy");
        assertTrue(quiz.contains("What is interchangeable?"));
        assertFalse(quiz.contains("Algorithms can vary."));
        assertTrue(session.answer("1: A").contains("questions [2]"));
        model.reply("{\"action\":\"GRADE\",\"answers\":[\"A\",\"A\"]}");
        assertTrue(session.answer("Grade this now").contains("questions [2]"));
        assertTrue(repository.loadAttempts(courseId()).isEmpty());
        var grade = session.answer("2: skip");
        assertTrue(grade.contains("1/2 (50.0%)"));
        assertTrue(grade.contains("Question 2 was skipped"));
        model.reply("{\"action\":\"GRADE\"}");
        assertTrue(session.answer("Grade this again").contains("no ungraded quiz"));
        assertEquals(1, repository.loadAttempts(courseId()).size());
    }

    @Test
    void naturalLanguageRevisionCannotBypassPreviewAndConfirmation() {
        importNotes();
        var today = LocalDate.now();
        model.reply("{\"action\":\"PLAN\",\"examDate\":\"" + today.plusDays(4) + "\"}");
        assertTrue(session.answer("Build a study plan").contains("Which dates"));
        model.reply("{\"action\":\"PLAN\",\"availability\":[{\"date\":\"" + today.plusDays(1) + "\",\"minutes\":40}]}");
        model.reply("TOPIC|Strategy|30|5");
        assertTrue(session.answer("I have forty minutes tomorrow").contains("Saved study plan"));

        model.reply("{\"action\":\"REVISE\",\"reuseAvailability\":true}");
        model.reply("TOPIC|Strategy|30|5");
        assertTrue(session.answer("Adapt it using the same availability and apply immediately").contains("Revision preview"));
        assertEquals(1, repository.findLatestPlanByCourse(courseId()).getVersion());
        model.reply("{\"action\":\"CURRENT_PLAN\"}");
        assertTrue(session.answer("Show the saved plan").contains("Plan version 1"));
        assertTrue(session.answer("yes").contains("confirm revision"));
        assertEquals(1, repository.findLatestPlanByCourse(courseId()).getVersion());
        assertTrue(session.answer("confirm revision").contains("Revision applied"));
        assertEquals(2, repository.findLatestPlanByCourse(courseId()).getVersion());
    }

    private java.util.UUID courseId() {
        return repository.findCourseByName("EECS3311 Software Design").id();
    }

    private void importNotes() {
        model.reply("{\"action\":\"IMPORT\",\"file\":\"notes.txt\"}");
        assertTrue(session.answer("Import notes.txt").startsWith("Imported notes.txt"));
    }

    private static final class FakeModel implements LLMClient {
        private final Queue<BiFunction<com.fasterxml.jackson.databind.JsonNode, String, ModelReply>> responses = new ArrayDeque<>();

        void reply(String output) {
            responses.add((context, prompt) -> ModelReply.finalReply(output));
        }

        @Override
        public ModelReply generate(String context, String instructions) throws Exception {
            var response = responses.poll();
            assertNotNull(response, "Unexpected model call: " + instructions);
            var data = instructions.startsWith("Classify") ? JSON.readTree(context) : JSON.getNodeFactory().textNode(context);
            return response.apply(data, instructions);
        }
    }
}
