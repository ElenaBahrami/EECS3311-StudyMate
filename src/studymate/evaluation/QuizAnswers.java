package studymate.evaluation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

final class QuizAnswers {
    private static final String CHOICE = "(?:[a-d]|skip)";
    private static final String ANSWER_SEPARATOR = "(?:\\s*[,;]\\s*(?:and\\s+)?|\\s+and\\s+|\\s+)";
    private static final Pattern SUBMISSION = Pattern.compile("(?i)\\bsubmit(?:ted|ting)?\\s+(?:my\\s+)?(?:quiz\\s+)?answers?\\b|"
            + "\\b(?:my|following|submitted)\\s+(?:quiz\\s+)?answers?\\b|\\bthe\\s+following\\s+answers?\\b|"
            + "\\banswers?\\s*(?:are|:|=)|\\bgrade\\s+(?:my\\s+)?(?:quiz|(?:the\\s+)?submitted\\s+answers?)\\b");
    private static final Pattern NUMBERED_ANSWER = Pattern.compile(
            "(?i)(?:q(?:uestion)?\\s*)?(\\d+)\\s*(?:[.):=\\-]\\s*|\\s*)([a-z]+)\\b");
    private static final Pattern NUMBERED_ONLY = Pattern.compile(
            "(?i)(?:q(?:uestion)?\\s*)?\\d+\\s*(?:[.):=\\-]\\s*|\\s*)(?:[a-d]|skip)(?:\\s*[,;]\\s*|\\s+(?:and\\s+)?(?:q(?:uestion)?\\s*)?\\d+\\s*(?:[.):=\\-]\\s*|\\s*)(?:[a-d]|skip))*");
    private static final Pattern ORDERED_ANSWERS = Pattern.compile(
            "(?i)\\banswers?\\s*(?:are|:|=)\\s*((?:" + CHOICE + ")(?:" + ANSWER_SEPARATOR + CHOICE + ")*)");
    private static final Pattern FENCED = Pattern.compile("(?s)```.*?```");
    private static final Pattern QUOTED = Pattern.compile("(?s)(?:\"[^\"]*\"|'[^']*'|“[^”]*”|‘[^’]*’)");

    private final Map<Integer, Integer> answers = new LinkedHashMap<>();

    boolean read(String input, int questionCount) {
        String text = FENCED.matcher(input).replaceAll(" ");
        text = QUOTED.matcher(text).replaceAll(" ").toLowerCase(Locale.ROOT);
        String completeText = text;
        Matcher cue = SUBMISSION.matcher(text);
        boolean hasSubmissionCue = cue.find();
        boolean isolatedNumberedList = NUMBERED_ONLY.matcher(text.strip()).matches();
        if (!hasSubmissionCue && !isolatedNumberedList) {
            return false;
        }
        if (hasSubmissionCue) {
            text = text.substring(cue.end());
        }
        Map<Integer, Integer> received = new LinkedHashMap<>();
        Matcher matcher = NUMBERED_ANSWER.matcher(text);
        while (matcher.find()) {
            int number;
            try {
                number = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException error) {
                return false;
            }
            String choice = matcher.group(2);
            if (number < 1 || number > questionCount || received.containsKey(number)
                    || !(choice.matches(CHOICE))) {
                return false;
            }
            received.put(number, choiceIndex(choice));
        }
        if (received.isEmpty()) {
            Matcher ordered = ORDERED_ANSWERS.matcher(completeText);
            if (!ordered.find()) {
                return false;
            }
            String[] choices = ordered.group(1).split(ANSWER_SEPARATOR);
            if (choices.length > questionCount) {
                return false;
            }
            for (int i = 0; i < choices.length; i++) {
                received.put(i + 1, choiceIndex(choices[i]));
            }
        }
        if (received.isEmpty()) {
            return false;
        }
        answers.putAll(received);
        return true;
    }

    List<Integer> missing(int questionCount) {
        return IntStream.rangeClosed(1, questionCount).filter(i -> !answers.containsKey(i)).boxed().toList();
    }

    List<Integer> choices(int questionCount) {
        return IntStream.rangeClosed(1, questionCount).mapToObj(answers::get).toList();
    }

    private static Integer choiceIndex(String choice) {
        return choice.equals("skip") ? null : choice.charAt(0) - 'a';
    }
}
