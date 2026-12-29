package dev.frierendb.agent.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.frierendb.agent.core.AgentRun;
import dev.frierendb.agent.core.AnalystAgent;
import dev.frierendb.engine.Database;
import dev.frierendb.engine.FrierenException;
import dev.frierendb.engine.exec.QueryOptions;
import dev.frierendb.engine.exec.QueryResult;
import dev.frierendb.engine.sql.Parser;
import dev.frierendb.engine.sql.Statement;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Scores an agent on two independent checks, neither of which uses a model:
 *
 * <ol>
 *   <li>one of the queries it ran returns the reference result on the visible database <em>and</em> on
 *       every hidden variant, so hardcoded or coincidentally correct queries fail;
 *   <li>its final text states the values of the reference result.
 * </ol>
 *
 * <p>Row order matters only when the reference query has ORDER BY.
 */
public final class EvalRunner {

    private final AnalystAgent agent;
    private final Database db;
    private final List<EvalVariants.Variant> variants;

    public EvalRunner(AnalystAgent agent, Database db, List<EvalVariants.Variant> variants) {
        this.agent = agent;
        this.db = db;
        this.variants = List.copyOf(variants);
    }

    public static List<EvalCase> loadCases(InputStream in) {
        try {
            return new ObjectMapper().readValue(in, new TypeReference<List<EvalCase>>() {});
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public EvalReport run(List<EvalCase> cases) {
        List<EvalReport.CaseResult> results = new ArrayList<>();
        for (EvalCase evalCase : cases) {
            results.add(score(evalCase));
        }
        return new EvalReport(results);
    }

    private EvalReport.CaseResult score(EvalCase evalCase) {
        Reference reference;
        try {
            reference = reference(evalCase.goldSql());
        } catch (FrierenException e) {
            return fail(evalCase, null, "reference query is broken: " + e.getMessage());
        }
        AgentRun run = agent.ask(evalCase.question());
        if (run.status() != AgentRun.Status.ANSWERED) {
            return fail(evalCase, run, "run ended as " + run.status() + ": " + run.answer());
        }
        List<String> queries = run.successfulQueries();
        if (queries.isEmpty()) {
            return fail(evalCase, run, "the agent answered without running a successful query");
        }
        // Any query may be the one that answers the question: agents often run a sanity check afterwards.
        String problem = null;
        for (String sql : queries) {
            problem = problemWith(sql, reference);
            if (problem == null) {
                break;
            }
        }
        if (problem != null) {
            return fail(evalCase, run, problem + " (last query: " + queries.get(queries.size() - 1) + ")");
        }
        return AnswerChecker.missingValue(run.answer(), reference.visible())
                .map(value -> fail(evalCase, run, "the query was right but the final answer does not state " + value))
                .orElseGet(() -> new EvalReport.CaseResult(evalCase, true, "", run));
    }

    private static EvalReport.CaseResult fail(EvalCase evalCase, AgentRun run, String detail) {
        return new EvalReport.CaseResult(evalCase, false, detail, run);
    }

    /** Reference results: one for the visible database, then one per variant in order. */
    private record Reference(boolean ordered, QueryResult visible, List<QueryResult> hidden) {}

    private Reference reference(String goldSql) {
        boolean ordered = Parser.parse(goldSql) instanceof Statement.Select s && !s.orderBy().isEmpty();
        return new Reference(ordered, runOn(db, goldSql),
                variants.stream().map(v -> runOn(v.db(), goldSql)).toList());
    }

    /** Returns null if the query is right everywhere under one and the same choice of columns. */
    private String problemWith(String sql, Reference reference) {
        QueryResult visible;
        try {
            visible = runOn(db, sql);
        } catch (FrierenException e) {
            return "could not re-run the agent's query: " + e.getMessage();
        }
        List<int[]> mappings = new ArrayList<>(ResultComparator.columnMappings(
                reference.visible().columns().size(), visible.columns().size()));
        mappings.removeIf(m -> !ResultComparator.matches(reference.visible(), visible, m, reference.ordered()));
        if (mappings.isEmpty()) {
            return "expected " + reference.visible().rows() + " but the query returned " + visible.rows();
        }
        for (int i = 0; i < variants.size(); i++) {
            String name = variants.get(i).name();
            QueryResult expected = reference.hidden().get(i);
            QueryResult actual;
            try {
                actual = runOn(variants.get(i).db(), sql);
            } catch (FrierenException e) {
                return "the query fails on hidden variant '" + name + "': " + e.getMessage();
            }
            mappings.removeIf(m -> !ResultComparator.matches(expected, actual, m, reference.ordered()));
            if (mappings.isEmpty()) {
                return "right on the visible data but wrong on hidden variant '" + name + "'";
            }
        }
        return null;
    }

    private static QueryResult runOn(Database database, String sql) {
        return database.query(sql, QueryOptions.unlimited());
    }
}
