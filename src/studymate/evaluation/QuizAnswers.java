package studymate.evaluation;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

final class QuizAnswers {
    private static final String CHOICE = "[a-d]|skip";
    private static final String SEPARATOR = "(?:\\s*[,;]\\s*|\\s+(?:and\\s+)?)";
    private static final String NUMBERED = "(?:q(?:uestion)?\\s*)?(\\d+)\\s*(?:[.):=\\-]\\s*|\\s+)?(" + CHOICE + ")";
    private static final Pattern NUMBERED_ANSWER = Pattern.compile(NUMBERED);
    private static final Pattern NUMBERED_LIST = Pattern.compile(NUMBERED + "(?:" + SEPARATOR + NUMBERED + ")*");
    private static final Pattern ORDERED_LIST = Pattern.compile("(?:" + CHOICE + ")(?:" + SEPARATOR + "(?:" + CHOICE + "))*");

    private final Map<Integer, Integer> answers = new LinkedHashMap<>();

    boolean read(String input, int questionCount) {
        String text = input.toLowerCase(Locale.ROOT).strip()
                .replaceFirst("^(?:(?:please\\s+)?(?:grade|submit)\\s+)?(?:my\\s+)?answers?\\s*(?:are\\s+|:\\s*)?", "")
                .replaceFirst("[.!]$", "");
        Map<Integer, Integer> received = new LinkedHashMap<>();
        if (NUMBERED_LIST.matcher(text).matches()) {
            Matcher matcher = NUMBERED_ANSWER.matcher(text);
            while (matcher.find()) {
                int number;
                try {
                    number = Integer.parseInt(matcher.group(1));
                } catch (NumberFormatException error) {
                    return false;
                }
                if (number < 1 || number > questionCount || received.containsKey(number)) {
                    return false;
                }
                received.put(number, choiceIndex(matcher.group(2)));
            }
        } else if (ORDERED_LIST.matcher(text).matches()) {
            String[] choices = text.split(SEPARATOR);
            if (choices.length != questionCount) {
                return false;
            }
            for (int i = 0; i < choices.length; i++) {
                received.put(i + 1, choiceIndex(choices[i]));
            }
        } else {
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
