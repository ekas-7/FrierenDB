package dev.frierendb.agent.eval;

import dev.frierendb.agent.demo.DemoData;
import dev.frierendb.engine.Database;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Altered copies of the demo database that the agent never sees. A query that is only right by
 * coincidence (a hardcoded number, a threshold that happens to fit) gives a wrong result on one of them.
 *
 * <p>Variants keep the names and identifiers of existing courses and students, so a query that uses an id
 * the agent looked up earlier still works.
 */
public final class EvalVariants implements AutoCloseable {

    /** One hidden database, named after its script. */
    public record Variant(String name, Database db) {}

    private static final List<String> SCRIPTS = List.of("grown", "reshaped");

    private final Path root;
    private final List<Variant> variants = new ArrayList<>();

    private EvalVariants(Path root) {
        this.root = root;
    }

    /** Builds the bundled variants in a new temporary directory, which {@link #close} deletes. */
    public static EvalVariants open() {
        EvalVariants opened;
        try {
            opened = new EvalVariants(Files.createTempDirectory("frieren-eval"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            for (String name : SCRIPTS) {
                Database db = Database.open(opened.root.resolve(name));
                opened.variants.add(new Variant(name, db));
                DemoData.seedIfEmpty(db);
                db.executeScript(script(name));
            }
            return opened;
        } catch (RuntimeException e) {
            opened.close();
            throw e;
        }
    }

    public List<Variant> all() {
        return List.copyOf(variants);
    }

    private static String script(String name) {
        String resource = "/eval/variants/" + name + ".sql";
        try (InputStream in = EvalVariants.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("Missing resource " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public void close() {
        variants.forEach(v -> v.db().close());
        try (Stream<Path> files = Files.walk(root)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
