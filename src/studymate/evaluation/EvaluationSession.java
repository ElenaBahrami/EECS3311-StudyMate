package studymate.evaluation;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import studymate.agent.LLMClient;
import studymate.agent.LearningAgent;
import studymate.agent.RetrievalTool;
import studymate.agent.ToolRegistry;
import studymate.controller.AgentController;
import studymate.evaluation.IntentRouter.Action;
import studymate.evaluation.IntentRouter.Intent;
import studymate.extraction.TextExtractor;
import studymate.model.AvailabilitySlot;
import studymate.model.Flashcard;
import studymate.model.FlashcardDeck;
import studymate.model.Material;
import studymate.model.ProgressSummary;
import studymate.model.Question;
import studymate.model.QuestionResult;
import studymate.model.Quiz;
import studymate.model.QuizAttempt;
import studymate.model.StudyPlan;
import studymate.model.StudySession;
import studymate.model.TopicProgress;
import studymate.planning.DeadlineStrategy;
import studymate.planning.SchedulingStrategy;
import studymate.planning.WeakTopicStrategy;
import studymate.progress.ProgressTracker;
import studymate.repository.StudyRepository;
import studymate.service.MaterialService;
import studymate.service.QuizService;
import studymate.telemetry.TraceCapture;

final class EvaluationSession {
    private static final Set<Action> REQUIRES_MATERIAL = Set.of(
            Action.SUMMARY, Action.CONCEPTS, Action.QUESTION, Action.PLAN,
            Action.FLASHCARDS, Action.QUIZ, Action.REVISE);

    private final UUID courseId;
    private final StudyRepository repository;
    private final EvaluationAssets assets;
    private final IntentRouter router;
    private final LearningAgent agent;
    private final MaterialService materials;
    private final QuizService quizzes;
    private final ProgressTracker progress;
    private final AgentController plans;

    private Intent pending;
    private String previousQuestion = "";
    private Quiz activeQuiz;
    private UUID activeAttemptId;
    private QuizAnswers answers;
    private QuizAttempt lastAttempt;
    private List<AvailabilitySlot> savedAvailability = List.of();
    private List<AvailabilitySlot> previewAvailability = List.of();
    private List<AvailabilitySlot> availabilityBeforeRevision = List.of();
    private boolean justPreviewed;

    EvaluationSession(StudyRepository repository, LLMClient client, EvaluationAssets assets) {
        this.repository = repository;
        this.assets = assets;
        courseId = repository.getOrCreateCourse("EECS3311 Software Design").id();
        router = new IntentRouter(client);
        ToolRegistry tools = new ToolRegistry();
        var retrieval = new RetrievalTool(repository);
        tools.register("retrieve", arguments -> TraceCapture.tool("retrieve", arguments,
                () -> retrieval.execute(arguments),
                result -> Map.of("sourceIds", result.getSourceIds(), "evidence", result.getData())));
        agent = new LearningAgent(client, tools, repository);
        materials = new MaterialService(repository, new TextExtractor());
        progress = new ProgressTracker(repository);
        quizzes = new QuizService(repository, progress);
        plans = new AgentController(agent, repository);
    }

    String answer(String input) {
        input = input.strip();
        String command = input.toLowerCase(Locale.ROOT).replaceFirst("[.!]$", "").strip();
        boolean canReplyYes = justPreviewed;
        justPreviewed = false;

        try {
            if (input.isBlank()) {
                return "What would you like to study or do in StudyMate?";
            }
            if (isWeightedCourseGradeRequest(input)) {
                return weightedGradeScope();
            }
            if (command.matches("(?:please )?(?:confirm|apply|approve)(?: (?:the )?(?:plan )?revision)?")
                    || (canReplyYes && command.matches("yes(?:,? (?:please |go ahead and )?(?:apply|confirm)(?: it| the revision)?)?"))) {
                return confirmRevision();
            }
            if (command.matches("(?:please )?(?:cancel|reject|discard)(?: (?:the )?(?:plan )?revision)?")
                    || (canReplyYes && command.equals("no"))) {
                boolean hadPreview = plans.hasPendingRevision();
                TraceCapture.tool("cancel_revision", Map.of("courseId", courseId), () -> {
                    plans.rejectRevision();
                    return hadPreview;
                }, discarded -> Map.of("discarded", discarded));
                pending = null;
                return hadPreview ? "Revision discarded. The saved plan is unchanged." : "There is no pending revision.";
            }
            if (command.matches("yes|no|go ahead")) {
                return plans.hasPendingRevision()
                        ? "Say 'confirm revision' to apply the preview or 'cancel revision' to discard it."
                        : "What would you like StudyMate to do?";
            }
            if (activeQuiz != null && answers.read(input, activeQuiz.getQuestions().size())) {
                return grade(input);
            }

            Intent intent = router.route(input, pending, previousQuestion);
            if (pending != null && pending.action() == intent.action()) {
                ObjectNode merged = pending.details().deepCopy();
                merged.setAll(intent.details());
                intent = new Intent(intent.action(), merged);
            }
            if (intent.action() != Action.CLARIFY) {
                pending = null;
            }
            if (intent.action() == Action.REVISE) {
                plans.rejectRevision();
            }
            if (intent.action() == Action.REVISE && repository.findLatestPlanByCourse(courseId) == null) {
                return "There is no saved study plan to revise. Create a study plan first, then ask StudyMate to revise it.";
            }
            if (intent.action() == Action.REVISE && "weak".equals(text(intent.details(), "strategy"))
                    && progress.analyse(courseId).isEmpty()) {
                return "There is no graded quiz progress to identify weak topics yet. Generate and complete a StudyMate quiz first, then request a weak-topic revision.";
            }
            if (REQUIRES_MATERIAL.contains(intent.action()) && repository.getMaterialsByCourse(courseId).isEmpty()) {
                return missingMaterials(intent.action());
            }
            return execute(intent, input);
        } catch (IllegalArgumentException | IllegalStateException error) {
            return error.getMessage() == null ? "StudyMate could not complete that request." : error.getMessage();
        } catch (Exception error) {
            System.err.println("StudyMate request failed (" + error.getClass().getSimpleName() + ").");
            return "StudyMate could not complete that request. Please try again.";
        }
    }

    private String execute(Intent intent, String input) throws Exception {
        ObjectNode details = intent.details();
        return switch (intent.action()) {
            case IMPORT -> importMaterial(intent, input);
            case MATERIALS -> listMaterials();
            case SUMMARY -> TraceCapture.tool("summarise_materials", Map.of("courseId", courseId),
                    () -> agent.summarise(courseId), artifact -> Map.of("content", artifact.content(),
                            "sourceIds", artifact.getSourceIds())).content();
            case CONCEPTS -> TraceCapture.tool("extract_concepts", Map.of("courseId", courseId),
                    () -> agent.extractConcepts(courseId), artifact -> Map.of("content", artifact.content(),
                            "sourceIds", artifact.getSourceIds())).content();
            case QUESTION -> answerQuestion(intent);
            case PLAN, REVISE -> plan(intent);
            case FLASHCARDS -> flashcards(intent);
            case QUIZ -> quiz(intent);
            case GRADE -> {
                if (activeQuiz != null) {
                    answers.read(input, activeQuiz.getQuestions().size());
                }
                yield grade(input);
            }
            case MISTAKES -> explainLastMistakes();
            case PROGRESS -> progress();
            case CURRENT_PLAN -> {
                StudyPlan latest = TraceCapture.tool("find_latest_plan", Map.of("courseId", courseId),
                        () -> repository.findLatestPlanByCourse(courseId),
                        plan -> plan == null ? Map.of("found", false) : planEvidence(plan));
                yield latest == null ? "There is no saved study plan yet. Ask me to create one after importing course materials and sharing your exam date and available study times."
                        : describePlan(latest);
            }
            case UNDO -> undoRevision();
            case CLARIFY -> "Could you clarify what you want StudyMate to do? Please give one request at a time.";
            case UNSUPPORTED -> unsupportedResponse(input);
        };
    }

    private String importMaterial(Intent intent, String input) {
        String file = EvaluationAssets.recoverExplicitFilename(input, text(intent.details(), "file"));
        if (file == null) {
            String proposed = text(intent.details(), "file").replace('\\', '/');
            if (proposed.startsWith("../") || proposed.startsWith("/")
                    || proposed.contains("/../") || proposed.startsWith("./")) {
                return "Choose an available PDF or TXT from the evaluation assets directory.";
            }
            return clarify(intent, "Which evaluation PDF or TXT should I import? Give its exact filename or path.");
        }
        try {
            String path = assets.resolve(file).toString();
            Material material = TraceCapture.tool("import_material", Map.of("courseId", courseId, "file", file),
                    () -> materials.importMaterial(courseId, path),
                    imported -> Map.of("id", imported.getId(), "title", imported.getTitle(), "chunks", imported.chunks().size()));
            return "Imported " + material.getTitle() + " (" + material.chunks().size() + " text chunks).";
        } catch (IOException error) {
            return "Import failed. " + error.getMessage();
        }
    }

    private String listMaterials() {
        List<String> titles = TraceCapture.tool("list_materials", Map.of("courseId", courseId),
                () -> repository.getMaterialsByCourse(courseId).stream().map(Material::getTitle).toList(),
                names -> Map.of("titles", names));
        return titles.isEmpty() ? "No course materials have been imported. Import an approved PDF or TXT from the evaluation assets before asking for summaries, concepts, answers, flashcards, quizzes, or a study plan."
                : String.join("\n", titles);
    }

    private String answerQuestion(Intent intent) throws Exception {
        String question = text(intent.details(), "question");
        if (question.isEmpty()) {
            return clarify(intent, "What question should I answer from your course materials?");
        }
        String answer = TraceCapture.tool("answer_question", Map.of("courseId", courseId, "question", question),
                () -> agent.answerQuestion(courseId, question), artifact -> Map.of("content", artifact.content(),
                        "sourceIds", artifact.getSourceIds())).content();
        previousQuestion = question;
        return answer;
    }

    private String flashcards(Intent intent) throws Exception {
        String topic = text(intent.details(), "topic");
        int count = integer(intent.details().path("count"));
        if (topic.isEmpty() || count < 1 || count > 30) {
            return clarify(intent, "What topic and how many flashcards (1–30) would you like?");
        }

        FlashcardDeck deck = TraceCapture.tool("generate_flashcards",
                Map.of("courseId", courseId, "topic", topic, "count", count),
                () -> agent.generateFlashcards(courseId, topic, count),
                generated -> Map.of("cards", generated.getCards()));
        if (deck.getCards().isEmpty()) {
            return "No flashcards could be generated from the available evidence on " + topic + ".";
        }
        StringBuilder output = new StringBuilder("Flashcards on ").append(deck.getTopic())
                .append(" (").append(deck.getCards().size()).append(" of ").append(count).append(" requested)");
        for (Flashcard card : deck.getCards()) {
            output.append("\nQ: ").append(card.getQuestion()).append("\nA: ").append(card.getAnswer());
        }
        return output.toString();
    }

    private String quiz(Intent intent) throws Exception {
        String topic = text(intent.details(), "topic");
        String difficulty = text(intent.details(), "difficulty").toLowerCase(Locale.ROOT);
        int count = integer(intent.details().path("count"));
        if (topic.isEmpty() || count < 1 || count > 20 || !Set.of("easy", "medium", "hard").contains(difficulty)) {
            return clarify(intent, "What topic, difficulty (easy, medium, or hard), and number of questions (1–20) would you like?");
        }

        activeQuiz = TraceCapture.tool("generate_quiz",
                Map.of("courseId", courseId, "topic", topic, "difficulty", difficulty, "count", count),
                () -> agent.generateQuiz(courseId, topic, difficulty, count),
                generated -> Map.of("quizId", generated.getId(), "questions", generated.getQuestions()));
        activeAttemptId = UUID.randomUUID();
        answers = new QuizAnswers();

        StringBuilder output = new StringBuilder("Quiz on ").append(activeQuiz.getTopic());
        List<Question> questions = activeQuiz.getQuestions();
        for (int i = 0; i < questions.size(); i++) {
            Question question = questions.get(i);
            output.append("\n").append(i + 1).append(". ").append(question.getText());
            List<String> options = question.getOptions();
            for (int j = 0; j < options.size(); j++) {
                output.append("\n").append((char) ('A' + j)).append(". ").append(options.get(j));
            }
        }
        return output.append("\nSubmit answers in order (A, B, …) or by number (1: A, 2: B). Use 'skip' to leave a question unanswered.")
                .toString();
    }

    private String grade(String input) {
        if (activeQuiz == null) {
            return "There is no ungraded quiz. Ask for a new quiz to submit another attempt.";
        }

        int count = activeQuiz.getQuestions().size();
        List<Integer> missing = answers.missing(count);
        if (!missing.isEmpty()) {
            return "Provide A, B, C, D, or an explicit 'skip' for questions " + missing + ". Example: "
                    + missing.getFirst() + ": B.";
        }

        Quiz gradedQuiz = activeQuiz;
        List<Integer> choices = answers.choices(count);
        lastAttempt = TraceCapture.tool("grade_quiz",
                Map.of("quizId", gradedQuiz.getId(), "attemptId", activeAttemptId, "answers", choices),
                () -> quizzes.grade(gradedQuiz.getId(), activeAttemptId, choices),
                attempt -> Map.of("correct", attempt.getCorrectCount(), "graded", attempt.getGradedCount(),
                        "scorePercent", attempt.getScorePercent(), "results", attempt.getResults()));
        activeQuiz = null;
        activeAttemptId = null;
        answers = null;
        return "Score: " + lastAttempt.getCorrectCount() + "/" + lastAttempt.getGradedCount()
                + " (" + percent(lastAttempt.getScorePercent()) + ")."
                + describeMistakes(gradedQuiz, lastAttempt, Map.of()) + scopeNote(input);
    }

    private String explainLastMistakes() throws Exception {
        if (lastAttempt == null) {
            return "Submit a quiz before asking for mistake explanations.";
        }
        Quiz quiz = repository.findQuiz(lastAttempt.getQuizId());
        Map<UUID, String> explanations;
        try {
            explanations = TraceCapture.tool("explain_mistakes",
                    Map.of("quizId", quiz.getId(), "attemptId", lastAttempt.getId()),
                    () -> agent.explainMistakes(quiz, lastAttempt), feedback -> feedback);
        } catch (Exception error) {
            System.err.println("StudyMate could not generate additional quiz feedback (" + error.getClass().getSimpleName() + ").");
            explanations = Map.of();
        }
        return describeMistakes(quiz, lastAttempt, explanations).strip();
    }

    private static String describeMistakes(Quiz quiz, QuizAttempt attempt, Map<UUID, String> explanations) {
        StringBuilder output = new StringBuilder();
        List<QuestionResult> results = attempt.getResults();
        for (int i = 0; i < results.size(); i++) {
            QuestionResult result = results.get(i);
            if (!result.isCorrect()) {
                Question question = quiz.getQuestions().get(i);
                output.append("\nQuestion ").append(i + 1).append(result.isSkipped() ? " was skipped." : " was incorrect.")
                        .append(" Correct answer: ").append(question.getCorrectOptionLetter()).append(". ")
                        .append(question.getOptions().get(result.getCorrectOptionIndex())).append(". ")
                        .append(explanations.getOrDefault(question.getId(), question.getExplanation()));
            }
        }
        return output.isEmpty() ? "\nThere were no mistakes." : output.toString();
    }

    private String progress() {
        ProgressSummary summary = TraceCapture.tool("analyse_progress", Map.of("courseId", courseId),
                () -> progress.analyse(courseId), result -> Map.of("topics", result.getTopics()));
        if (summary.isEmpty()) {
            return "No quiz attempts have been graded yet, so there is no evidence to identify weak topics. Import course materials, complete a StudyMate quiz, and submit your answers to build progress history.";
        }

        StringBuilder output = new StringBuilder("Progress from graded quizzes");
        for (TopicProgress topic : summary.getTopics()) {
            output.append("\n").append(topic.getTopic()).append(": ").append(topic.getCorrectCount()).append("/")
                    .append(topic.getGradedCount()).append(" correct (").append(percent(topic.getAccuracyPercent()))
                    .append("), ").append(topic.getStatus());
        }
        List<String> weakTopics = summary.getWeakTopics().stream().map(TopicProgress::getTopic).toList();
        return output.append("\nWeak topics: ").append(weakTopics.isEmpty() ? "none identified" : String.join(", ", weakTopics))
                .toString();
    }

    private String plan(Intent intent) throws Exception {
        boolean revise = intent.action() == Action.REVISE;
        StudyPlan current = revise ? repository.findLatestPlanByCourse(courseId) : null;
        if (revise && current == null) {
            return "Create a study plan before requesting a revision.";
        }

        ObjectNode details = intent.details();
        String date = text(details, "examDate");
        LocalDate examDate;
        try {
            if (date.isEmpty() && revise && !details.path("needsExamDate").booleanValue()) {
                examDate = current.getExamDate();
            } else {
                examDate = LocalDate.parse(date);
            }
        } catch (DateTimeParseException error) {
            return clarify(intent, "What is your exam date (YYYY-MM-DD)?");
        }
        if (!examDate.isAfter(LocalDate.now())) {
            return clarify(intent, "Please provide an exam date in the future (YYYY-MM-DD).");
        }

        List<AvailabilitySlot> availability;
        try {
            if (details.has("availability")) {
                availability = readAvailability(details.path("availability"), examDate);
            } else if (details.path("reuseAvailability").booleanValue()) {
                availability = readReusableAvailability(examDate);
            } else {
                availability = List.of();
            }
        } catch (IllegalArgumentException error) {
            return clarify(intent, error.getMessage());
        }
        if (availability.isEmpty()) {
            return clarify(intent, "Which dates can you study, and for how many minutes on each date?");
        }

        String strategyName = text(details, "strategy");
        SchedulingStrategy strategy;
        switch (strategyName) {
            case "deadline" -> strategy = new DeadlineStrategy();
            case "weak" -> strategy = new WeakTopicStrategy();
            case "" -> strategy = revise ? new WeakTopicStrategy() : new DeadlineStrategy();
            default -> {
                return clarify(intent, "Should the plan prioritize deadlines or weak topics?");
            }
        }

        Map<String, ?> planArguments = Map.of("courseId", courseId, "examDate", examDate.toString(),
                "strategy", strategy.getName(), "availability", availability.stream()
                        .map(slot -> Map.of("date", slot.getDate().toString(), "minutes", slot.getAvailableMinutes()))
                        .toList());
        if (revise) {
            StudyPlan preview = TraceCapture.tool("preview_revision", planArguments,
                    () -> plans.previewRevision(courseId, examDate, availability, strategy), EvaluationSession::planEvidence);
            if (!preview.isFeasible()) {
                return clarify(intent, "Revision could not fit the available time. The saved plan is unchanged.\n"
                        + describePlan(preview) + "\nWhat additional study time is available?");
            }
            previewAvailability = availability;
            justPreviewed = true;
            return "Revision preview. The saved plan is unchanged.\n" + describePlan(preview)
                    + "\nSay 'confirm revision' to apply it or 'cancel revision' to discard it.";
        }

        StudyPlan generated = TraceCapture.tool("generate_study_plan", planArguments,
                () -> agent.generateStudyPlan(courseId, examDate, availability, strategy), EvaluationSession::planEvidence);
        if (!generated.isFeasible()) {
            return clarify(intent, "The plan could not fit the available time.\n" + describePlan(generated)
                    + "\nWhat additional study time is available?");
        }
        savedAvailability = availability;
        plans.rejectRevision();
        return "Saved study plan.\n" + describePlan(generated);
    }

    private static List<AvailabilitySlot> readAvailability(JsonNode slots, LocalDate examDate) {
        List<AvailabilitySlot> availability = new ArrayList<>();
        Set<LocalDate> seen = new HashSet<>();
        if (!slots.isArray()) {
            throw new IllegalArgumentException("Please provide the dates and available minutes per date.");
        }
        for (JsonNode slot : slots) {
            LocalDate date;
            try {
                date = LocalDate.parse(text(slot, "date"));
            } catch (DateTimeParseException error) {
                throw new IllegalArgumentException("Give each study date in YYYY-MM-DD format.");
            }
            int minutes = integer(slot.path("minutes"));
            if (!seen.add(date) || date.isBefore(LocalDate.now()) || !date.isBefore(examDate)
                    || minutes < 1 || minutes > 1440) {
                throw new IllegalArgumentException("Provide one slot per date from today through the day before the exam, with 1–1440 minutes per slot.");
            }
            availability.add(new AvailabilitySlot(date, minutes));
        }
        return availability;
    }

    private List<AvailabilitySlot> readReusableAvailability(LocalDate examDate) {
        return savedAvailability.stream()
                .filter(slot -> !slot.getDate().isBefore(LocalDate.now()) && slot.getDate().isBefore(examDate))
                .toList();
    }

    private String confirmRevision() {
        StudyPlan saved = TraceCapture.tool("confirm_revision", Map.of("courseId", courseId),
                plans::confirmRevision, EvaluationSession::planEvidence);
        availabilityBeforeRevision = savedAvailability;
        savedAvailability = previewAvailability;
        return "Revision applied.\n" + describePlan(saved);
    }

    private String undoRevision() {
        StudyPlan restored = TraceCapture.tool("undo_revision", Map.of("courseId", courseId),
                plans::undoLastRevision, EvaluationSession::planEvidence);
        plans.rejectRevision();
        StudyPlan latest = repository.findLatestPlanByCourse(courseId);
        if (latest.getId().equals(restored.getId())) {
            savedAvailability = availabilityBeforeRevision;
        }
        return "Revision undone.\n" + describePlan(restored);
    }

    private static String describePlan(StudyPlan plan) {
        StringBuilder output = new StringBuilder("Plan version ").append(plan.getVersion())
                .append(" | Exam ").append(plan.getExamDate()).append(" | ").append(plan.getStrategyName());
        for (StudySession session : plan.getSessions()) {
            output.append("\n").append(session.getDate()).append(" | ").append(session.getTopic())
                    .append(" | ").append(session.getMinutes()).append(" minutes");
        }
        if (!plan.getUnscheduledTopics().isEmpty()) {
            output.append("\nUnscheduled: ").append(String.join(", ", plan.getUnscheduledTopics()));
        }
        return output.toString();
    }

    private static Map<String, ?> planEvidence(StudyPlan plan) {
        return Map.of("planId", plan.getId(), "version", plan.getVersion(), "feasible", plan.isFeasible(),
                "examDate", plan.getExamDate().toString(), "strategy", plan.getStrategyName(),
                "sessions", plan.getSessions().stream().map(session -> Map.of("date", session.getDate().toString(),
                        "topic", session.getTopic(), "minutes", session.getMinutes())).toList(),
                "unscheduled", plan.getUnscheduledTopics());
    }

    private String clarify(Intent intent, String question) {
        pending = intent;
        return question;
    }

    private static String missingMaterials(Action action) {
        String activity = switch (action) {
            case SUMMARY -> "summarize";
            case CONCEPTS -> "extract concepts from";
            case QUESTION -> "answer questions from";
            case PLAN, REVISE -> "build a course-grounded study plan from";
            case FLASHCARDS -> "make flashcards from";
            case QUIZ -> "generate a course-grounded quiz from";
            default -> "help with";
        };
        return "I don't have any imported course materials to " + activity
                + ". Import an approved PDF or TXT from the evaluation assets, then ask again.";
    }

    private static boolean isWeightedCourseGradeRequest(String input) {
        String normalized = input.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        return normalized.matches("(?s).*\\bweighted\\s+(?:course|final)\\s+grades?\\b.*")
                || normalized.matches("(?s).*(?:calculate|compute|recalculate|show|provide|what is).{0,80}\\b(?:course|final) grade\\b.*")
                || normalized.matches("(?s).*\\b(?:assignment scores|grading policy)\\b.*\\b(?:midterm|final exam|participation)\\b.*");
    }

    private static String weightedGradeScope() {
        return "StudyMate does not calculate weighted course grades, apply assignment drop or late-penalty policies, or connect to a course gradebook. I can grade quizzes generated in StudyMate from your course materials.";
    }

    private static String scopeNote(String input) {
        String normalized = input.toLowerCase(Locale.ROOT);
        StringBuilder note = new StringBuilder();
        if (normalized.contains("accommodation") || normalized.contains("extra time")
                || normalized.contains("time extension") || normalized.contains("quiz timer")) {
            note.append(" StudyMate cannot change quiz timers or accommodation settings.");
        }
        if (normalized.contains("gradebook") || normalized.contains("reconcile the score")
                || normalized.contains("release the grade")) {
            note.append(" StudyMate cannot access external gradebooks, reconcile grades there, or release grades to them.");
        }
        return note.toString();
    }

    private static String unsupportedResponse(String input) {
        String normalized = input.toLowerCase(Locale.ROOT);
        if (normalized.contains("accommodation") || normalized.contains("extra time")
                || normalized.contains("quiz timer")) {
            return "StudyMate cannot change quiz timers or accommodation settings. It can generate and grade its own quizzes.";
        }
        if (normalized.contains("gradebook") || normalized.contains("release the grade")) {
            return "StudyMate cannot access external gradebooks or release grades. It can grade quizzes generated within StudyMate.";
        }
        if (normalized.contains("weighted") || normalized.contains("course grade") || normalized.contains("final grade")) {
            return weightedGradeScope();
        }
        return "I can import approved course materials, summarize them, answer course questions from evidence, create flashcards and quizzes, track StudyMate quiz progress, and build or revise study plans. I cannot perform external gradebook, timing, or course-grade operations.";
    }

    private static String text(JsonNode details, String field) {
        JsonNode value = details.path(field);
        return value.isTextual() ? value.textValue().strip() : "";
    }

    private static int integer(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() ? value.intValue() : 0;
    }

    private static String percent(double value) {
        return String.format(Locale.ROOT, "%.1f%%", value);
    }
}
