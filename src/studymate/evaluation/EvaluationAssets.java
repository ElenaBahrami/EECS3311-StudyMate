package studymate.evaluation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

final class EvaluationAssets {
    private final Path root;

    EvaluationAssets(Path root) throws IOException {
        this.root = root == null ? null : root.toRealPath();
        if (this.root != null && !Files.isDirectory(this.root)) {
            throw new IOException("The evaluation assets path must be a directory.");
        }
    }

    Path resolve(String filename) {
        if (root == null) {
            throw new IllegalArgumentException("No evaluation assets directory is configured.");
        }

        Path candidate = root.resolve(filename).normalize();
        if (!candidate.startsWith(root)) {
            throw unavailable();
        }

        try {
            Path file = candidate.toRealPath();
            String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
            if (!file.startsWith(root) || !Files.isRegularFile(file)
                    || !(name.endsWith(".txt") || name.endsWith(".pdf"))) {
                throw unavailable();
            }
            return file;
        } catch (IOException error) {
            throw unavailable();
        }
    }

    static boolean namesFile(String input, String filename) {
        return Pattern.compile("(?<![\\p{L}\\p{N}_./\\\\~-])" + Pattern.quote(filename)
                + "(?![\\p{L}\\p{N}_/\\\\-]|\\.[\\p{L}\\p{N}_])").matcher(input).find();
    }

    private static IllegalArgumentException unavailable() {
        return new IllegalArgumentException("Choose an available PDF or TXT from the evaluation assets directory.");
    }
}
