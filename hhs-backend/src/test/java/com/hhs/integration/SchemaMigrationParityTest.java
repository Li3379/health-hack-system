package com.hhs.integration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Guards against "column added to {@code schema.sql} but no migration to reach existing
 * databases" drift — the exact class of bug behind the 2026-12-18 production outage where
 * {@code health_report.is_estimated} existed in the create-table script but was never
 * delivered as an {@code ALTER}, so every report INSERT failed with
 * {@code Unknown column 'is_estimated' in 'field list'}.
 *
 * <p>{@code CREATE TABLE IF NOT EXISTS} is a no-op on a database that already has the table.
 * It only seeds <em>fresh</em> installs. Any column that must also appear on an <em>existing</em>
 * database needs an {@code ALTER} under {@code sql/migration}. The sibling
 * {@link SchemaTestScriptParityTest} only keeps {@code schema.sql} and {@code schema-test.sql}
 * in step; it cannot see missing migrations. This test closes that gap with three invariants:</p>
 *
 * <ol>
 *   <li>every column in {@code schema.sql} is either a <b>baseline</b> column (present since the
 *       migration series began, recorded in {@code schema-baseline-columns.txt}) or was added by
 *       a migration — otherwise existing databases will silently miss it;</li>
 *   <li>every column added by a migration also exists in {@code schema.sql} — otherwise fresh
 *       installs will silently miss it;</li>
 *   <li>every baseline column still exists in {@code schema.sql} — so a drop/rename forces the
 *       snapshot to be updated deliberately.</li>
 * </ol>
 *
 * <p>Tagged {@code unit}: reads files off the classpath / working tree only, so it runs in the
 * fast suite long before Docker or a database is needed.</p>
 */
@Tag("unit")
class SchemaMigrationParityTest {

    /** Column definition lines inside a CREATE TABLE block, e.g. `` `user_id` BIGINT NOT NULL ``. */
    private static final Pattern CREATE_TABLE =
        Pattern.compile("CREATE TABLE(?:\\s+IF NOT EXISTS)?\\s+`?([A-Za-z0-9_]+)`?\\s*\\(", Pattern.CASE_INSENSITIVE);
    private static final Pattern COLUMN_LINE =
        Pattern.compile("^\\s*`([A-Za-z0-9_]+)`\\s+[A-Za-z]");
    private static final Pattern TABLE_FOOTER =
        Pattern.compile("^\\s*\\)\\s*[^,]*$");
    private static final Pattern KEYWORD_LINE =
        Pattern.compile("^\\s*(PRIMARY|KEY|UNIQUE|CONSTRAINT|INDEX|FOREIGN|CHECK)\\b", Pattern.CASE_INSENSITIVE);

    /** Matches either an {@code ALTER TABLE <t>} or an {@code ADD COLUMN <c>} token, in order. */
    private static final Pattern MIGRATION_TOKEN =
        Pattern.compile("ALTER\\s+TABLE\\s+`?([A-Za-z0-9_]+)`?|ADD\\s+COLUMN\\s+`?([A-Za-z0-9_]+)`?",
            Pattern.CASE_INSENSITIVE);

    /** Never treat these as a column name when they follow "ADD COLUMN" in prose/comments. */
    private static final Set<String> SQL_KEYWORDS =
        Set.of("IF", "NOT", "EXISTS", "NULL", "DEFAULT", "FIRST", "AFTER");

    @Test
    @DisplayName("every schema.sql column is reachable on an existing DB (baseline or migration)")
    void everySchemaColumnIsReachableViaMigration() throws IOException {
        Map<String, Set<String>> schema = parseSchema();
        Set<String> migrationAdded = parseMigrationAddedColumns();
        Set<String> baseline = readBaseline();

        List<String> unreachable = new ArrayList<>();
        for (Map.Entry<String, Set<String>> e : schema.entrySet()) {
            for (String col : e.getValue()) {
                String id = e.getKey() + "." + col;
                boolean known = baseline.contains(id) || migrationAdded.contains(id);
                if (!known) {
                    unreachable.add(id);
                }
            }
        }

        assertThat(unreachable)
            .as(missingMigrationMessage())
            .isEmpty();
    }

    @Test
    @DisplayName("every migration-added column also exists in schema.sql (fresh installs)")
    void everyMigrationColumnExistsInSchema() throws IOException {
        Map<String, Set<String>> schema = parseSchema();
        Set<String> migrationAdded = parseMigrationAddedColumns();

        List<String> orphaned = migrationAdded.stream()
            .filter(id -> !schemaContains(schema, id))
            .sorted()
            .collect(Collectors.toList());

        assertThat(orphaned)
            .as("These columns are added by a migration but absent from sql/schema.sql. A fresh "
                + "install (which runs only schema.sql) would be missing them. Add the column to the "
                + "CREATE TABLE in schema.sql so both paths converge. Offenders: %s", orphaned)
            .isEmpty();
    }

    @Test
    @DisplayName("schema-baseline-columns.txt only lists columns that still exist in schema.sql")
    void baselineSnapshotHasNoStaleEntries() throws IOException {
        Map<String, Set<String>> schema = parseSchema();
        Set<String> baseline = readBaseline();

        List<String> stale = baseline.stream()
            .filter(id -> !schemaContains(schema, id))
            .sorted()
            .collect(Collectors.toList());

        assertThat(stale)
            .as("These columns are in schema-baseline-columns.txt but no longer in sql/schema.sql "
                + "(dropped or renamed?). Update src/test/resources/sql/schema-baseline-columns.txt. "
                + "Offenders: %s", stale)
            .isEmpty();
    }

    // ==================== parsing ====================

    private Map<String, Set<String>> parseSchema() throws IOException {
        String sql = readClasspath("sql/schema.sql");
        Map<String, Set<String>> tables = new LinkedHashMap<>();
        Set<String> current = null;
        for (String line : sql.split("\\R")) {
            Matcher create = CREATE_TABLE.matcher(line);
            if (create.find()) {
                current = tables.computeIfAbsent(create.group(1), k -> new LinkedHashSet<>());
                continue;
            }
            if (current == null) {
                continue;
            }
            if (TABLE_FOOTER.matcher(line).matches()) {
                current = null;
                continue;
            }
            if (KEYWORD_LINE.matcher(line).find()) {
                continue;
            }
            Matcher col = COLUMN_LINE.matcher(line);
            if (col.find()) {
                current.add(col.group(1));
            }
        }
        assertThat(tables)
            .as("sql/schema.sql must yield at least one table with columns")
            .isNotEmpty();
        return tables;
    }

    private Set<String> parseMigrationAddedColumns() throws IOException {
        Path dir = locateMigrationsDir();
        Set<String> added = new LinkedHashSet<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".sql")).sorted().collect(Collectors.toList())) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                String table = null;
                Matcher m = MIGRATION_TOKEN.matcher(text);
                while (m.find()) {
                    if (m.group(1) != null) {
                        table = m.group(1);
                    } else if (m.group(2) != null && table != null) {
                        String col = m.group(2);
                        if (!SQL_KEYWORDS.contains(col.toUpperCase())) {
                            added.add(table + "." + col);
                        }
                    }
                }
            }
        }
        return added;
    }

    private Set<String> readBaseline() throws IOException {
        String text = readClasspath("sql/schema-baseline-columns.txt");
        Set<String> baseline = new LinkedHashSet<>();
        for (String raw : text.split("\\R")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("--")) {
                continue;
            }
            baseline.add(line);
        }
        assertThat(baseline)
            .as("src/test/resources/sql/schema-baseline-columns.txt must not be empty")
            .isNotEmpty();
        return baseline;
    }

    private boolean schemaContains(Map<String, Set<String>> schema, String id) {
        int dot = id.indexOf('.');
        if (dot < 0) {
            return false;
        }
        String table = id.substring(0, dot);
        String col = id.substring(dot + 1);
        Set<String> cols = schema.get(table);
        return cols != null && cols.contains(col);
    }

    private String readClasspath(String resource) throws IOException {
        try (InputStream in = SchemaMigrationParityTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertThat(in).as("classpath resource %s must exist", resource).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Locate {@code src/main/resources/sql/migration}. Surefire runs with the module as the
     * working directory, but guard against running from the repo root by walking upward.
     */
    private Path locateMigrationsDir() {
        Path cwd = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (Path p = cwd; p != null; p = p.getParent()) {
            Path candidate = p.resolve("src/main/resources/sql/migration");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            Path nested = p.resolve("hhs-backend/src/main/resources/sql/migration");
            if (Files.isDirectory(nested)) {
                return nested;
            }
        }
        throw new IllegalStateException("Cannot locate src/main/resources/sql/migration from " + cwd);
    }

    private String missingMigrationMessage() {
        return "These columns are declared in sql/schema.sql but are neither in the baseline "
            + "snapshot nor added by any sql/migration/*.sql. A pre-existing database would never "
            + "receive them (CREATE TABLE IF NOT EXISTS is a no-op there), reproducing the "
            + "is_estimated outage. Add an ALTER under sql/migration for each, or — only if it truly "
            + "belongs to the original schema — add it to src/test/resources/sql/schema-baseline-columns.txt.";
    }
}
