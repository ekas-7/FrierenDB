package dev.frierendb.agent.eval;

import dev.frierendb.engine.exec.QueryResult;
import dev.frierendb.engine.types.Value;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Decides whether a query result contains the reference result. Column names and column order do not
 * matter, and a few extra columns are allowed, because "Nia Cole, 3.95" also answers "who has the highest
 * GPA?". Rows must match exactly, including duplicates.
 */
final class ResultComparator {

    /** Enough for SELECT * on the demo tables, too few to answer by listing many guesses. */
    static final int MAX_EXTRA_COLUMNS = 3;

    private ResultComparator() {}

    /**
     * Every way to pick reference columns from the actual columns: element {@code i} of a mapping is
     * the actual column that stands for reference column {@code i}. Empty if the widths do not fit.
     */
    static List<int[]> columnMappings(int expectedColumns, int actualColumns) {
        List<int[]> mappings = new ArrayList<>();
        if (actualColumns >= expectedColumns && actualColumns <= expectedColumns + MAX_EXTRA_COLUMNS) {
            extend(new int[expectedColumns], 0, new boolean[actualColumns], mappings);
        }
        return mappings;
    }

    private static void extend(int[] mapping, int position, boolean[] used, List<int[]> out) {
        if (position == mapping.length) {
            out.add(mapping.clone());
            return;
        }
        for (int column = 0; column < used.length; column++) {
            if (!used[column]) {
                used[column] = true;
                mapping[position] = column;
                extend(mapping, position + 1, used, out);
                used[column] = false;
            }
        }
    }

    static boolean matches(QueryResult expected, QueryResult actual, int[] mapping, boolean ordered) {
        int[] identity = new int[expected.columns().size()];
        for (int i = 0; i < identity.length; i++) {
            identity[i] = i;
        }
        return project(expected, identity, ordered).equals(project(actual, mapping, ordered));
    }

    private static List<List<String>> project(QueryResult result, int[] columns, boolean ordered) {
        List<List<String>> rows = new ArrayList<>();
        for (var row : result.rows()) {
            List<String> values = new ArrayList<>(columns.length);
            for (int column : columns) {
                values.add(canonical(row.get(column)));
            }
            rows.add(values);
        }
        if (!ordered) {
            rows.sort((a, b) -> String.join("\u0000", a).compareTo(String.join("\u0000", b)));
        }
        return rows;
    }

    /** Numbers compare by value to 4 decimals, so 10 equals 10.0; the text 'NULL' is not SQL NULL. */
    private static String canonical(Value value) {
        return switch (value) {
            case Value.NullValue n -> "null";
            case Value.IntValue i -> "n:" + String.format(Locale.ROOT, "%.4f", (double) i.value());
            case Value.DoubleValue d -> "n:" + String.format(Locale.ROOT, "%.4f", d.value());
            case Value.TextValue t -> "t:" + t.value();
            case Value.BoolValue b -> "b:" + b.value();
        };
    }
}
