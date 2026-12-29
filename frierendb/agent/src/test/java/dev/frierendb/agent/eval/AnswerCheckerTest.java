package dev.frierendb.agent.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.frierendb.engine.exec.QueryResult;
import dev.frierendb.engine.schema.Row;
import dev.frierendb.engine.types.Value;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AnswerCheckerTest {

    private static boolean states(String answer, Value value) {
        var expected = QueryResult.rows(List.of("v"), List.of(Row.of(value)), false);
        return AnswerChecker.missingValue(answer, expected).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            There are 20 students.                                   | true
            There are 20.0 students                                  | true
            There are 120 students                                   | false
            There are 2 students, 0 of them absent                   | false
            I am not sure. `SELECT 20 FROM students`                 | false
            I am not sure.\\nSQL: SELECT name FROM students LIMIT 20  | false
            """)
    void integersMustBeStatedExactly(String answer, boolean stated) {
        assertEquals(stated, states(answer.replace("\\n", "\n"), Value.of(20L)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            The average is 3.425      | true
            The average is about 3.43 | true
            The average is about 3.4  | true
            The average is about 3    | false
            The average is 3.5        | false
            """)
    void decimalsMayBeRoundedToTheDigitsShown(String answer, boolean stated) {
        assertEquals(stated, states(answer, Value.of(3.425)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            It is **Nia Cole** with 3.95 | true
            it is nia cole               | true
            It is Nia Coleman            | false
            """)
    void namesMustAppearAsWholeWords(String answer, boolean stated) {
        assertEquals(stated, states(answer, Value.of("Nia Cole")));
    }

    @ParameterizedTest
    @CsvSource({"Two students have none, true", "Nobody knows, false"})
    void smallNumbersMayBeWords(String answer, boolean stated) {
        assertEquals(stated, states(answer, Value.of(2L)));
    }
}
