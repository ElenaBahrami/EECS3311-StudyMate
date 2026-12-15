package studymate;

import static org.junit.jupiter.api.Assertions.*;
import static studymate.RepositoryRetrievalTest.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import studymate.model.ProgressSummary;
import studymate.model.Question;
import studymate.model.Quiz;
import studymate.progress.ProgressTracker;
import studymate.repository.StudyRepository;
import studymate.service.QuizService;

class QuizProgressTest {
    private StudyRepository repository;
    private ProgressTracker tracker;
    private QuizService service;
    private UUID course;
    private Quiz quiz;

    @BeforeEach
    void createQuiz() {
        repository = memory();
        tracker = new ProgressTracker(repository);
        service = new QuizService(repository, tracker);
        course = repository.getOrCreateCourse("Design").id();
        UUID source = saveNotes(repository, course, "strategy", "Strategy").chunks().getFirst().getId();
        var options = List.of("Algorithm", "UI", "Index", "Queue");
        quiz = repository.saveQuiz(new Quiz(course, "Strategy", "easy", 3, List.of(
                new Question("Which option names a procedure?", options, 0, "An algorithm is a procedure.", source),
                new Question("Which option names a presentation layer?", options, 1, "A UI presents information.", source),
                new Question("Which option supports lookup?", options, 2, "An index supports lookup.", source))));
    }

    @AfterEach
    void closeRepository() throws Exception {
        repository.close();
    }

    @Test
    void scoresCorrectIncorrectAndSkippedAnswersAndPersistsResults() {
        var attempt = service.grade(quiz.getId(), UUID.randomUUID(), Arrays.asList(0, 0, null));
        assertEquals(1, attempt.getCorrectCount());
        assertEquals(3, attempt.getGradedCount());
        assertEquals(100.0 / 3, attempt.getScorePercent(), 0.000001);
        var results = repository.findAttempt(attempt.getId()).getResults();
        assertTrue(results.get(0).isCorrect());
        assertFalse(results.get(1).isCorrect());
        assertEquals(0, results.get(1).getSelectedOptionIndex());
        assertEquals(1, results.get(1).getCorrectOptionIndex());
        assertTrue(results.get(2).isSkipped());
        assertNull(results.get(2).getSelectedOptionIndex());
    }

    @Test
    void allCorrectAnswersEarnFullCredit() {
        var attempt = service.grade(quiz.getId(), UUID.randomUUID(), List.of(0, 1, 2));
        assertEquals(100.0, attempt.getScorePercent());
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 4})
    void outOfRangeOptionDoesNotPersistAnAttempt(int option) {
        UUID id = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> service.grade(quiz.getId(), id, List.of(0, option, 2)));
        assertNull(repository.findAttempt(id));
        assertTrue(tracker.analyse(course).isEmpty());
    }

    @Test
    void wrongAnswerCountAndUnknownQuizAreRejectedBeforeWriting() {
        UUID id = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> service.grade(quiz.getId(), id, List.of(0, 1)));
        assertThrows(IllegalArgumentException.class, () -> service.grade(UUID.randomUUID(), id, List.of(0, 1, 2)));
        assertNull(repository.findAttempt(id));
    }

    @Test
    void gradingNotifiesObserversAfterCommitAndReplayDoesNotDoubleCount() {
        var observed = new ArrayList<ProgressSummary>();
        UUID attemptId = UUID.randomUUID();
        tracker.addListener(summary -> {
            assertNotNull(repository.findAttempt(attemptId));
            observed.add(summary);
        });
        service.grade(quiz.getId(), attemptId, List.of(1, 0, 0));
        service.grade(quiz.getId(), attemptId, List.of(1, 0, 0));
        assertEquals(1, observed.size());
        assertEquals(1, repository.loadAttempts(course).size());
        var weak = observed.getFirst().getWeakTopics().getFirst();
        assertEquals("Strategy", weak.getTopic());
        assertEquals(0, weak.getCorrectCount());
        assertEquals(3, weak.getGradedCount());
        assertEquals("WEAK", weak.getStatus());
    }

    @Test
    void progressAggregatesAttemptsAndKeepsCoursesSeparate() {
        UUID other = repository.getOrCreateCourse("Other").id();
        assertTrue(tracker.analyse(course).isEmpty());
        service.grade(quiz.getId(), UUID.randomUUID(), List.of(1, 0, 0));
        service.grade(quiz.getId(), UUID.randomUUID(), List.of(0, 1, 2));
        var aggregate = tracker.record(course).getTopics().getFirst();
        assertEquals(3, aggregate.getCorrectCount());
        assertEquals(6, aggregate.getGradedCount());
        assertEquals(50.0, aggregate.getAccuracyPercent());
        assertTrue(aggregate.isWeak());
        assertTrue(tracker.analyse(other).isEmpty());
    }
}
