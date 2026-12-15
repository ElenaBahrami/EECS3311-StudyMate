package studymate.evaluation;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.Matcher;

final class EvaluationAssets {
    private static final Pattern EXPLICIT_FILENAME = Pattern.compile(
            "(?<![\\p{L}\\p{N}_])([\\p{L}\\p{N}_.-]+\\.(?:txt|pdf))(?![\\p{L}\\p{N}_])",
            Pattern.CASE_INSENSITIVE);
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

    /**
     * Recovers a verbatim, user-named approved asset when the classifier adds only the
     * conventional "assets/" prefix. The classifier cannot introduce a different path
     * or select a filename that the user did not mention.
     */
    static String recoverExplicitFilename(String input, String proposed) {
        if (input == null || proposed == null || proposed.isBlank()) {
            return null;
        }
        String normalizedProposal = proposed.strip().replace('\\', '/');
        String proposalName;
        if (normalizedProposal.startsWith("assets/") && normalizedProposal.indexOf('/', 7) < 0) {
            proposalName = normalizedProposal.substring(7);
        } else if (!normalizedProposal.contains("/") && !normalizedProposal.equals(".")
                && !normalizedProposal.equals("..")) {
            proposalName = normalizedProposal;
        } else {
            return null;
        }
        if (proposalName.isBlank() || proposalName.contains("..")) {
            return null;
        }

        Matcher matcher = EXPLICIT_FILENAME.matcher(input);
        Set<String> named = new LinkedHashSet<>();
        while (matcher.find()) {
            String prefix = input.substring(0, matcher.start());
            int tokenStart = Math.max(prefix.lastIndexOf(' '), Math.max(prefix.lastIndexOf('\n'),
                    Math.max(prefix.lastIndexOf('\t'), Math.max(prefix.lastIndexOf('\''), prefix.lastIndexOf('"')))));
            String pathPrefix = prefix.substring(tokenStart + 1).replace('\\', '/');
            if (pathPrefix.contains("/") && !pathPrefix.endsWith("assets/")) {
                return null;
            }
            named.add(matcher.group(1));
        }
        if (named.size() != 1) {
            return null;
        }
        String explicit = named.iterator().next();
        return explicit.equals(proposalName) ? explicit : null;
    }

    private static IllegalArgumentException unavailable() {
        return new IllegalArgumentException("Choose an available PDF or TXT from the evaluation assets directory.");
    }
}
