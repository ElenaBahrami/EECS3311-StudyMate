package studymate;

import static org.junit.jupiter.api.Assertions.*;
import static studymate.RepositoryRetrievalTest.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import studymate.agent.LearningAgent;
import studymate.agent.ModelReply;
import studymate.agent.RetrievalTool;
import studymate.agent.ToolRegistry;
import studymate.command.RevisePlanCommand;
import studymate.controller.AgentController;
import studymate.model.AvailabilitySlot;
import studymate.model.StudyPlan;
import studymate.model.StudySession;
import studymate.model.StudyTopic;
import studymate.planning.DeadlineStrategy;
import studymate.planning.StudyPlanner;
import studymate.planning.WeakTopicStrategy;
import studymate.repository.StudyRepository;

class PlanningRevisionTest {
    private final LocalDate today = LocalDate.now();
    private final LocalDate exam = today.plusDays(4);
    private final UUID course = UUID.randomUUID();
    private final StudyPlanner planner = new StudyPlanner();

    @Test
    void deadlineStrategySortsSlotsSplitsTopicsAndHonorsExactCapacity() {
        var slots = List.of(new AvailabilitySlot(today.plusDays(2), 25), new AvailabilitySlot(today, 15));
        StudyPlan plan = planner.createPlan(course, exam,
                List.of(new StudyTopic("Strategy", 30, 4), new StudyTopic("Command", 10, 5)),
                slots, new DeadlineStrategy());

        assertTrue(plan.isFeasible());
        assertEquals("Deadline", plan.getStrategyName());
        assertEquals(List.of(today, today.plusDays(2), today.plusDays(2)), plan.getSessions().stream().map(StudySession::getDate).toList());
        assertEquals(List.of("Strategy", "Strategy", "Command"), plan.getSessions().stream().map(StudySession::getTopic).toList());
        assertEquals(List.of(15, 15, 10), plan.getSessions().stream().map(StudySession::getMinutes).toList());
    }

    @Test
    void weakTopicStrategyUsesLowestMeasuredAccuracyFirstAndKeepsTiesStable() {
        var topics = List.of(new StudyTopic("Unmeasured", 10, 5), new StudyTopic("Strong", 10, 4, 90.0),
                new StudyTopic("Weak first", 10, 3, 20.0), new StudyTopic("Weak second", 10, 3, 20.0));
        var plan = planner.createPlan(course, exam, topics,
                List.of(new AvailabilitySlot(today, 40)), new WeakTopicStrategy());

        assertTrue(plan.isFeasible());
        assertEquals("Weak Topic", plan.getStrategyName());
        assertEquals(List.of("Weak first", "Weak second", "Strong", "Unmeasured"),
                plan.getSessions().stream().map(StudySession::getTopic).toList());
    }

    @Test
    void examDateAndLaterSlotsDoNotMakeAnUnderfundedPlanFeasible() {
        var slots = List.of(new AvailabilitySlot(exam.minusDays(1), 1), new AvailabilitySlot(exam, 50),
                new AvailabilitySlot(exam.plusDays(1), 50));
        for (var strategy : List.of(new DeadlineStrategy(), new WeakTopicStrategy())) {
            var plan = planner.createPlan(course, exam, List.of(new StudyTopic("Strategy", 2, 1)), slots, strategy);
            assertFalse(plan.isFeasible());
            assertEquals(List.of("Strategy (1 min remaining)"), plan.getUnscheduledTopics());
            assertEquals(exam.minusDays(1), plan.getSessions().getFirst().getDate());
        }
    }

    @Test
    void repeatedTopicNamesDoNotHideUnscheduledMinutes() {
        var topics = List.of(new StudyTopic("Strategy", 30, 4), new StudyTopic("Strategy", 30, 3));
        var plan = planner.createPlan(course, exam, topics, List.of(new AvailabilitySlot(today, 30)), new DeadlineStrategy());
        assertFalse(plan.isFeasible());
        assertEquals(List.of("Strategy (30 min remaining)"), plan.getUnscheduledTopics());
    }

    @Test
    void rejectsInvalidInputAndDetectsOverbookedStrategyOutput() {
        var topics = List.of(new StudyTopic("Strategy", 2, 5));
        var slots = List.of(new AvailabilitySlot(today, 1));
        var deadline = new DeadlineStrategy();
        assertThrows(IllegalArgumentException.class, () -> planner.createPlan(course, today, topics, slots, deadline));
        assertThrows(IllegalArgumentException.class, () -> planner.createPlan(course, exam, List.of(), slots, deadline));
        assertThrows(IllegalArgumentException.class, () -> planner.createPlan(course, exam, topics, List.of(), deadline));
        assertThrows(IllegalArgumentException.class, () -> planner.createPlan(course, exam, topics, slots, null));
        assertThrows(IllegalArgumentException.class, () -> new AvailabilitySlot(today, 0));
        var overbooking = new DeadlineStrategy() {
            @Override
            public List<StudySession> allocate(List<StudyTopic> ignoredTopics, List<AvailabilitySlot> ignoredSlots, LocalDate ignoredExam) {
                return List.of(new StudySession(today, "Strategy", 2));
            }
        };
        assertThrows(IllegalStateException.class, () -> planner.createPlan(course, exam, topics, slots, overbooking));
    }

    @Test
    void controllerPreviewsCancelsConfirmsAndUndoesWithVersionChecks() throws Exception {
        try (var repository = memory()) {
            UUID savedCourse = repository.getOrCreateCourse("Design").id();
            saveNotes(repository, savedCourse, "strategy", "Strategy changes algorithms.");
            var original = initialPlan(repository, savedCourse);
            var tools = new ToolRegistry();
            tools.register("retrieve", new RetrievalTool(repository));
            var agent = new LearningAgent((evidence, instructions) -> {
                assertTrue(evidence.contains("Strategy changes algorithms."));
                return ModelReply.finalReply("TOPIC|Strategy|30|5");
            }, tools, repository);
            var controller = new AgentController(agent, repository);
            var availability = List.of(new AvailabilitySlot(today.plusDays(1), 30));
            var newExam = exam.plusDays(1);

            assertThrows(IllegalStateException.class, controller::confirmRevision);
            var preview = controller.previewRevision(savedCourse, newExam, availability, new WeakTopicStrategy());
            assertTrue(controller.hasPendingRevision());
            assertEquals(2, preview.getVersion());
            assertEquals(exam, repository.findPlan(original.getId()).getExamDate());
            controller.rejectRevision();
            assertFalse(controller.hasPendingRevision());
            assertThrows(IllegalStateException.class, controller::confirmRevision);
            assertEquals(1, repository.findPlan(original.getId()).getVersion());

            controller.previewRevision(savedCourse, newExam, availability, new WeakTopicStrategy());
            var infeasible = controller.previewRevision(savedCourse, newExam,
                    List.of(new AvailabilitySlot(today, 1)), new DeadlineStrategy());
            assertFalse(infeasible.isFeasible());
            assertFalse(controller.hasPendingRevision());

            controller.previewRevision(savedCourse, newExam, availability, new WeakTopicStrategy());
            controller.confirmRevision();
            assertEquals(newExam, repository.findPlan(original.getId()).getExamDate());
            assertTrue(controller.canUndo());
            var restored = controller.undoLastRevision();
            assertEquals(exam, restored.getExamDate());
            assertEquals(today, restored.getSessions().getFirst().getDate());
            assertEquals(3, repository.findPlan(original.getId()).getVersion());
            assertFalse(controller.canUndo());
            assertThrows(IllegalStateException.class, controller::undoLastRevision);
        }
    }

    @Test
    void staleCommandCannotOverwriteACommittedRevisionOrUndoPastANewerVersion() throws Exception {
        try (var repository = memory()) {
            UUID savedCourse = repository.getOrCreateCourse("Design").id();
            StudyPlan original = initialPlan(repository, savedCourse);
            var first = revision(repository, original, exam.plusDays(1));
            var stale = revision(repository, original, exam.plusDays(2));
            assertThrows(IllegalStateException.class, first::undo);
            StudyPlan saved = first.execute();
            assertThrows(IllegalStateException.class, stale::execute);
            assertEquals(saved.getExamDate(), repository.findPlan(original.getId()).getExamDate());
            revision(repository, saved, exam.plusDays(3)).execute();
            assertThrows(IllegalStateException.class, first::undo);
            assertEquals(exam.plusDays(3), repository.findPlan(original.getId()).getExamDate());
        }
    }

    private StudyPlan initialPlan(StudyRepository repository, UUID savedCourse) {
        return repository.savePlan(new StudyPlan(savedCourse, exam, "Deadline",
                List.of(new StudySession(today, "Strategy", 30)), List.of()));
    }

    private static RevisePlanCommand revision(StudyRepository repository, StudyPlan base, LocalDate date) {
        return new RevisePlanCommand(repository, base, base.nextVersion(date, base.getStrategyName(),
                base.getSessions(), List.of()));
    }
}
