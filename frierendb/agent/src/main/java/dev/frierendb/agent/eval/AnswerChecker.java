package dev.frierendb.agent.eval;

import dev.frierendb.engine.exec.QueryResult;
import dev.frierendb.engine.types.Value;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that the final text states every value of the reference result, without asking another model.
 * Quoted SQL is ignored, so a number that appears only inside the query does not count as an answer.
 *
 * <p>It looks for the right values and does not detect extra wrong claims next to them.
 */
final class AnswerChecker {

    private static final Pattern QUOTED_SQL =
            Pattern.compile("(?s)```.*?```|(?i)`\\s*select\\b[^`]*`|(?im)^\\W*(sql\\W+)?select\\b.*\\bfrom\\b.*$");
    private static final Pattern NUMBER = Pattern.compile("(?<![\\w.])-?\\d+(?:,\\d{3})*(?:\\.\\d+)?(?!\\w)");
    private static final List<String> NUMBER_WORDS = List.of("zero", "one", "two", "three", "four", "five",
            "six", "seven", "eight", "nine", "ten", "eleven", "twelve");

    private AnswerChecker() {}

    /** Returns the first reference value that the answer does not state, or empty if it states them all. */
    static Optional<String> missingValue(String answer, QueryResult expected) {
        String prose = QUOTED_SQL.matcher(answer).replaceAll(" ").toLowerCase(Locale.ROOT);
        List<BigDecimal> numbers = numbersIn(prose);
        for (var row : expected.rows()) {
            for (Value value : row.values()) {
                boolean stated = switch (value) {
                    case Value.IntValue i -> numbers.stream()
                            .anyMatch(n -> n.compareTo(BigDecimal.valueOf(i.value())) == 0);
                    case Value.DoubleValue d -> numbers.stream().anyMatch(n -> isRoundingOf(n, d.value()));
                    case Value.TextValue t -> containsName(prose, t.value().toLowerCase(Locale.ROOT));
                    case Value.BoolValue b -> true;
                    case Value.NullValue n -> true;
                };
                if (!stated) {
                    return Optional.of(value.toString());
                }
            }
        }
        return Optional.empty();
    }

    /** True if the stated number is the exact one rounded to the decimals shown, with at least one shown. */
    private static boolean isRoundingOf(BigDecimal stated, double exact) {
        BigDecimal difference = stated.subtract(BigDecimal.valueOf(exact)).abs();
        if (difference.compareTo(new BigDecimal("0.000001")) < 0) {
            return true;
        }
        return stated.scale() >= 1
                && difference.compareTo(new BigDecimal("0.5").movePointLeft(stated.scale())) <= 0;
    }

    private static boolean containsName(String prose, String name) {
        return Pattern.compile("(?<!\\w)" + Pattern.quote(name) + "(?!\\w)").matcher(prose).find();
    }

    private static List<BigDecimal> numbersIn(String prose) {
        List<BigDecimal> numbers = new ArrayList<>();
        Matcher m = NUMBER.matcher(prose);
        while (m.find()) {
            numbers.add(new BigDecimal(m.group().replace(",", "")));
        }
        for (int i = 0; i < NUMBER_WORDS.size(); i++) {
            if (containsName(prose, NUMBER_WORDS.get(i))) {
                numbers.add(BigDecimal.valueOf(i));
            }
        }
        return numbers;
    }
}
