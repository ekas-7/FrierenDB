package dev.frierendb.agent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.frierendb.agent.core.AgentRun;
import dev.frierendb.agent.core.TraceEvent;
import java.util.List;

public record EvalReport(List<CaseResult> results) {

    /** {@code run} is what the agent did, or null if it was never asked. */
    public record CaseResult(EvalCase evalCase, boolean passed, String detail, AgentRun run) {}

    public EvalReport {
        results = List.copyOf(results);
    }

    public int total() {
        return results.size();
    }

    public long passed() {
        return results.stream().filter(CaseResult::passed).count();
    }

    /** One JSON object per question, with the agent's answer and every step it took. */
    public String transcripts() {
        ObjectMapper mapper = new ObjectMapper();
        StringBuilder out = new StringBuilder();
        for (CaseResult r : results) {
            ObjectNode line = mapper.createObjectNode();
            line.put("question", r.evalCase().question());
            line.put("reference", r.evalCase().goldSql());
            line.put("passed", r.passed());
            line.put("detail", r.detail());
            if (r.run() != null) {
                line.put("status", r.run().status().name());
                line.put("answer", r.run().answer());
                for (TraceEvent e : r.run().trace()) {
                    line.withArray("trace").addObject().put("step", e.step()).put("kind", e.kind().name())
                            .put("name", e.name()).put("detail", e.detail()).put("ok", e.ok()).put("millis", e.millis());
                }
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    public String summary() {
        StringBuilder out = new StringBuilder();
        for (CaseResult r : results) {
            out.append(r.passed() ? "PASS  " : "FAIL  ").append(r.evalCase().question());
            if (!r.passed()) {
                out.append("\n      ").append(r.detail());
            }
            out.append('\n');
        }
        out.append(passed()).append('/').append(total()).append(" correct");
        return out.toString();
    }
}
