package studymate;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import studymate.agent.RetrievalTool;
import studymate.agent.ToolResult;
import studymate.model.Chunk;
import studymate.model.Material;
import studymate.repository.StudyRepository;

class RepositoryRetrievalTest {
    @TempDir Path directory;

    @Test
    void newDatabaseIsEmptyAndIsolatedFromOtherConnections() throws Exception {
        try (var first = memory(); var second = memory()) {
            var course = first.getOrCreateCourse("Software Design");
            assertEquals(course.id(), first.getOrCreateCourse("Software Design").id());
            assertNull(second.findCourse(course.id()));
            assertTrue(first.getAllMaterials().isEmpty());
            assertTrue(first.getMaterialsByCourse(course.id()).isEmpty());
            assertTrue(first.loadAttempts(course.id()).isEmpty());
            assertNull(first.findLatestPlanByCourse(course.id()));
            assertNull(first.findQuiz(UUID.randomUUID()));
        }
    }

    @Test
    void committedRecordsSurviveClosingAndReopeningDatabase() throws Exception {
        String url = "jdbc:sqlite:" + directory.resolve("course.db");
        var original = new StudyRepository(url);
        Material saved;
        try (original) {
            UUID course = original.getOrCreateCourse("Software Design").id();
            saved = saveNotes(original, course, "lecture", "Strategies vary an algorithm.");
        }
        assertThrows(RuntimeException.class, original::getAllMaterials);
        try (var reopened = new StudyRepository(url)) {
            assertEquals("Software Design", reopened.findCourse(saved.getCourseId()).getName());
            var restored = reopened.findMaterialByHash(saved.getHash());
            assertEquals(saved.getId(), restored.getId());
            assertEquals("lecture.txt", restored.getTitle());
            assertEquals(saved.chunks().getFirst().getId(), restored.chunks().getFirst().getId());
            assertEquals(2, restored.chunks().getFirst().getPage());
            assertEquals("Strategies vary an algorithm.", restored.chunks().getFirst().getText());
        }
    }

    @Test
    void materialAndChunksRollBackTogetherWhenChunkInsertFails() throws Exception {
        try (var repository = memory()) {
            UUID course = repository.getOrCreateCourse("Software Design").id();
            var saved = saveNotes(repository, course, "lecture", "Original");
            var duplicateChunk = new Material(course, "duplicate.txt", "duplicate");
            duplicateChunk.addChunk(saved.chunks().getFirst());

            assertThrows(RuntimeException.class, () -> repository.saveMaterial(duplicateChunk));
            assertNull(repository.findMaterial(duplicateChunk.getId()));
            assertEquals(1, repository.getMaterialsByCourse(course).size());
            saveNotes(repository, course, "second", "Connection can write again");
            assertEquals(2, repository.getMaterialsByCourse(course).size());
        }
    }

    @Test
    void retrievalRanksRelevantChunksAndNeverReadsAnotherCourse() throws Exception {
        try (var repository = memory()) {
            UUID course = repository.getOrCreateCourse("Software Design").id();
            UUID other = repository.getOrCreateCourse("Algorithms").id();
            var exact = saveNotes(repository, course, "strategy", "Strategy pattern separates interchangeable algorithms.");
            var partial = saveNotes(repository, course, "overview", "Strategy is one option.");
            saveNotes(repository, course, "command", "Undo records a previous state.");
            saveNotes(repository, other, "private", "Strategy pattern: other course evidence.");

            ToolResult result = retrieve(repository, course, "Strategy pattern");
            assertEquals(List.of(exact.chunks().getFirst().getId(), partial.chunks().getFirst().getId()), result.getSourceIds());
            assertTrue(result.getData().contains("strategy.txt"));
            assertTrue(result.getData().contains("interchangeable algorithms"));
            assertFalse(result.getData().contains("other course evidence"));
            assertEquals(3, retrieve(repository, course, "").getSourceIds().size());
        }
    }

    @Test
    void retrievalHandlesMissingEvidenceEmptyMaterialsAndInvalidArguments() throws Exception {
        try (var repository = memory()) {
            UUID course = repository.getOrCreateCourse("Software Design").id();
            var tool = new RetrievalTool(repository);
            assertTrue(tool.execute(Map.of()).getSourceIds().isEmpty());
            assertTrue(tool.execute(Map.of("courseId", "invalid")).getData().contains("Invalid course ID"));
            assertTrue(retrieve(repository, course, "Strategy").getData().contains("No materials"));
            saveNotes(repository, course, "lecture", "Strategy pattern.");
            assertTrue(retrieve(repository, course, "quasar").getSourceIds().isEmpty());
            assertTrue(retrieve(repository, course, "the and").getData().contains("No meaningful search terms"));
        }
    }

    static StudyRepository memory() {
        return new StudyRepository("jdbc:sqlite::memory:");
    }

    static Material saveNotes(StudyRepository repository, UUID course, String name, String text) {
        var material = new Material(course, name + ".txt", name);
        material.addChunk(new Chunk(2, text));
        return repository.saveMaterial(material);
    }

    private static ToolResult retrieve(StudyRepository repository, UUID course, String query) {
        return new RetrievalTool(repository).execute(Map.of("courseId", course.toString(), "query", query));
    }
}
