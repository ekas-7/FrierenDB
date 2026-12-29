package dev.frierendb.agent.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.frierendb.agent.core.AgentConfig;
import dev.frierendb.agent.core.AnalystAgent;
import dev.frierendb.agent.demo.DemoData;
import dev.frierendb.agent.model.ChatModel;
import dev.frierendb.agent.model.Message;
import dev.frierendb.agent.model.ModelResponse;
import dev.frierendb.agent.model.ToolSpec;
import dev.frierendb.agent.support.ScriptedChatModel;
import dev.frierendb.engine.Database;
import dev.frierendb.engine.exec.QueryOptions;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * These tests validate the harness and the bundled dataset with scripted models. They say nothing
 * about how accurate a real LLM is.
 */
class EvalRunnerTest {

    @TempDir
    Path dir;

    private Database db;
    private EvalVariants variants;
    private List<EvalCase> cases;

    @BeforeEach
    void setUp() {
        db = Database.open(dir);
        DemoData.seedIfEmpty(db);
        variants = EvalVariants.open();
        cases = EvalRunner.loadCases(getClass().getResourceAsStream("/eval/university-questions.json"));
    }

    @AfterEach
    void tearDown() {
        variants.close();
        db.close();
    }

    private EvalReport run(ChatModel model, List<EvalCase> selected) {
        AnalystAgent agent = new AnalystAgent(model, db, AgentConfig.defaults());
        return new EvalRunner(agent, db, variants.all()).run(selected);
    }

    /** Runs one query for a bundled question, then repeats the tool output as the final answer. */
    private EvalReport.CaseResult score(String question, String sql) {
        return run(fixedQuery(sql), List.of(bundled(question))).results().get(0);
    }

    private EvalCase bundled(String question) {
        return cases.stream().filter(c -> c.question().equals(question)).findFirst().orElseThrow();
    }

    private static ModelResponse repeatToolOutput(List<Message> messages) {
        return ScriptedChatModel.answer(((Message.ToolResultMessage) messages.get(messages.size() - 1)).content());
    }

    /** Looks up the reference SQL for the question and runs it, standing in for a perfect model. */
    private static ChatModel oracle(List<EvalCase> cases) {
        Map<String, String> goldByQuestion = cases.stream()
                .collect(Collectors.toMap(EvalCase::question, EvalCase::goldSql));
        return new ChatModel() {
            @Override
            public ModelResponse chat(List<Message> messages, List<ToolSpec> tools) {
                boolean alreadyQueried = messages.stream().anyMatch(m -> m instanceof Message.ToolResultMessage);
                if (alreadyQueried) {
                    return repeatToolOutput(messages);
                }
                String question = messages.stream()
                        .filter(m -> m instanceof Message.UserMessage)
                        .map(m -> ((Message.UserMessage) m).content())
                        .reduce((a, b) -> b).orElseThrow();
                return ScriptedChatModel.runQuery("c1", goldByQuestion.get(question));
            }
        };
    }

    /** Runs one fixed query per question, then answers; every question gets the same query. */
    private static ChatModel fixedQuery(String sql) {
        return (messages, tools) -> messages.stream().anyMatch(m -> m instanceof Message.ToolResultMessage)
                ? repeatToolOutput(messages)
                : ScriptedChatModel.runQuery("c1", sql);
    }

    @Test
    void everyReferenceQueryRunsAndReturnsRows() {
        assertTrue(cases.size() >= 10);
        for (EvalCase c : cases) {
            var result = db.query(c.goldSql(), QueryOptions.unlimited());
            assertFalse(result.rows().isEmpty(), c.question());
        }
    }

    @Test
    void referenceAnswersMatchKnownFacts() {
        assertEquals("20", scalar("SELECT COUNT(*) FROM students"));
        assertEquals("2", scalar("SELECT COUNT(*) FROM students WHERE gpa IS NULL"));
        assertEquals("Intro to Databases", scalar(cases.get(8).goldSql()));
        assertEquals("Nia Cole", scalar(cases.get(2).goldSql()));
    }

    private String scalar(String sql) {
        return db.query(sql, QueryOptions.unlimited()).rows().get(0).get(0).toString();
    }

    @Test
    void aModelThatRunsTheReferenceQueriesScoresPerfectly() {
        EvalReport report = run(oracle(cases), cases);

        assertEquals(cases.size(), report.passed(), report.summary());
    }

    @Test
    void aModelThatGuessesWrongScoresZero() {
        ChatModel guesser = fixedQuery("SELECT COUNT(*) FROM courses");
        EvalReport report = run(guesser, cases.subList(0, 2));

        assertEquals(0, report.passed());
        assertTrue(report.summary().contains("0/2 correct"));
    }

    @Test
    void answeringWithoutQueryingFails() {
        ChatModel liar = ScriptedChatModel.repeating(ScriptedChatModel.answer("There are 20 students."));
        EvalReport report = run(liar, cases.subList(0, 1));

        assertEquals(0, report.passed());
        assertTrue(report.results().get(0).detail().contains("without running a successful query"));
    }

    @Test
    void rowOrderIsIgnoredUnlessTheReferenceSortsRows() {
        EvalCase unordered = new EvalCase("Math courses?", "SELECT title FROM courses WHERE dept = 'Math' ORDER BY title");
        EvalCase unorderedGold = new EvalCase("Math courses?", "SELECT title FROM courses WHERE dept = 'Math'");
        ChatModel reversed = fixedQuery("SELECT title FROM courses WHERE dept = 'Math' ORDER BY title DESC");

        assertEquals(0, run(reversed, List.of(unordered)).passed());
        assertEquals(1, run(reversed, List.of(unorderedGold)).passed());
    }

    @Test
    void numericTypesCompareByValue() {
        EvalCase c = new EvalCase("Ten?", "SELECT 10.0 FROM courses LIMIT 1");
        ChatModel model = fixedQuery("SELECT 10 FROM courses LIMIT 1");

        assertEquals(1, run(model, List.of(c)).passed());
    }

    @Test
    void aBrokenReferenceQueryIsReportedNotThrown() {
        EvalCase broken = new EvalCase("?", "SELECT nope FROM nowhere");
        EvalReport report = run(ScriptedChatModel.of(), List.of(broken));

        assertEquals(0, report.passed());
        assertTrue(report.results().get(0).detail().contains("reference query is broken"));
    }

    @Test
    void variantsChangeEveryReferenceAnswer() {
        for (EvalCase c : cases) {
            String visible = db.query(c.goldSql(), QueryOptions.unlimited()).rows().toString();
            for (EvalVariants.Variant v : variants.all()) {
                String hidden = v.db().query(c.goldSql(), QueryOptions.unlimited()).rows().toString();
                if (!hidden.equals(visible)) {
                    visible = null;
                    break;
                }
            }
            assertEquals(null, visible, "no variant changes the answer to: " + c.question());
        }
    }

    /** Each query is right on the visible data for the wrong reason. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            How many students are there?                       | SELECT 20 FROM students LIMIT 1
            How many students are there?                       | SELECT MAX(sid) FROM students
            Which student has the highest GPA?                 | SELECT name FROM students WHERE gpa = 3.95
            Which student has the highest GPA?                 | SELECT name FROM students WHERE major = 'CS' ORDER BY gpa DESC LIMIT 1
            How many students are in each major? Ignore students without a major. | SELECT major, COUNT(*) FROM students WHERE major IS NOT NULL GROUP BY major HAVING COUNT(*) > 1
            Which courses does the Math department offer?      | SELECT title FROM courses WHERE cid BETWEEN 200 AND 299
            How many enrollments were there in Fall 2025?      | SELECT COUNT(*) FROM enrollments WHERE term LIKE 'Fall%'
            What is the average grade in Intro to Databases?   | SELECT AVG(e.grade) FROM enrollments e JOIN courses c ON c.cid = e.cid WHERE c.title LIKE 'Intro%'
            Which students are not enrolled in any course?     | SELECT name FROM students WHERE sid IN (17, 19)
            Which course has the most enrollments?             | SELECT c.title FROM courses c JOIN enrollments e ON e.cid = c.cid GROUP BY c.title ORDER BY SUM(e.grade) DESC LIMIT 1
            List the names of the students enrolled in Genetics. | SELECT s.name FROM students s JOIN enrollments e ON e.sid = s.sid JOIN courses c ON c.cid = e.cid WHERE c.title LIKE '%Genetics'
            How many students have no GPA recorded?            | SELECT COUNT(*) - 18 FROM students
            How many students have a GPA of at least 3.9?      | SELECT COUNT(*) FROM students WHERE gpa > 3.85
            """)
    void shortcutsThatFitTheVisibleDataAreRejected(String question, String sql) {
        EvalReport.CaseResult result = score(question, sql);

        assertFalse(result.passed());
        assertTrue(result.detail().contains("hidden variant"), result.detail());
    }

    /** Each query is correct but written differently from the reference. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            Which student has the highest GPA?                 | SELECT name, gpa FROM students ORDER BY gpa DESC LIMIT 1
            Which student has the highest GPA?                 | SELECT * FROM students WHERE gpa IS NOT NULL ORDER BY gpa DESC LIMIT 1
            How many students are in each major? Ignore students without a major. | SELECT COUNT(*) AS n, major FROM students WHERE major IS NOT NULL GROUP BY major ORDER BY n DESC
            What is the average grade in Intro to Databases?   | SELECT AVG(grade) FROM enrollments WHERE cid = 101
            Which students are not enrolled in any course?     | SELECT s.sid, s.name FROM students s LEFT JOIN enrollments e ON s.sid = e.sid GROUP BY s.sid, s.name HAVING COUNT(e.cid) = 0
            Which course has the most enrollments?             | SELECT c.cid, c.title, COUNT(*) FROM enrollments e JOIN courses c ON c.cid = e.cid GROUP BY c.cid, c.title ORDER BY 3 DESC LIMIT 1
            How many students have no GPA recorded?            | SELECT COUNT(*) - COUNT(gpa) FROM students
            """)
    void equivalentQueriesAreAccepted(String question, String sql) {
        EvalReport.CaseResult result = score(question, sql);

        assertTrue(result.passed(), result.detail());
    }

    @Test
    void aRightQueryWithAWrongFinalAnswerFails() {
        ChatModel careless = ScriptedChatModel.of(
                ScriptedChatModel.runQuery("c1", "SELECT COUNT(*) FROM students"),
                ScriptedChatModel.answer("There are 7 students."));
        EvalReport.CaseResult result = run(careless, cases.subList(0, 1)).results().get(0);

        assertFalse(result.passed());
        assertTrue(result.detail().contains("does not state 20"), result.detail());
    }

    @Test
    void aSanityCheckAfterTheRightQueryDoesNotCostThePoint() {
        ChatModel thorough = ScriptedChatModel.of(
                ScriptedChatModel.runQuery("c1", "SELECT COUNT(*) FROM students"),
                ScriptedChatModel.runQuery("c2", "SELECT * FROM students LIMIT 3"),
                ScriptedChatModel.answer("There are 20 students."));

        assertEquals(1, run(thorough, cases.subList(0, 1)).passed());
    }

    @Test
    void transcriptsRecordTheAnswerAndEveryStep() throws java.io.IOException {
        String line = run(fixedQuery("SELECT COUNT(*) FROM students"), cases.subList(0, 1)).transcripts();
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(line);

        assertTrue(json.get("passed").asBoolean());
        assertTrue(json.get("answer").asText().contains("20"));
        assertEquals("run_query", json.get("trace").get(1).get("name").asText());
    }

    @Test
    void listingManyGuessesAsColumnsIsRejected() {
        String guesses = "SELECT COUNT(*), COUNT(gpa), COUNT(major), MAX(sid), MIN(sid) FROM students";

        assertFalse(score("How many students are there?", guesses).passed());
    }
}
