package com.momna.architecture;

import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the migration layout: every SQL file is a migration numbered with five digits
 * ({@code V00001__name.sql}, so that name order is version order), listed in the master changelog exactly once
 * and in order as a changeset whose id is the file name; and the schema is named only in configuration
 * ({@code momna.database.schema}), never in a migration, an entity or SQL in code.
 */
class LiquibaseMigrationInventoryTest {
    private static final Path SQL_DIR = Path.of("src/main/resources/db/liquibase/sql");
    private static final Path CHANGELOG = Path.of("src/main/resources/db/changelog/db.changelog-master.yaml");
    private static final Pattern MIGRATION_NAME = Pattern.compile("V(\\d{5})__[a-z0-9_]+\\.sql");
    private static final Pattern CHANGELOG_PATH = Pattern.compile("(?m)^\\s*path:\\s*(\\S+)\\s*$");
    private static final Pattern CHANGELOG_ID = Pattern.compile("(?m)^\\s*id:\\s*(\\S+)\\s*$");
    private static final Pattern SCHEMA_IN_SQL = Pattern.compile(
        "(?i)\\bmomna\\.[a-z_]|\\bpublic\\.[a-z_]|\\bcreate\\s+schema\\b|\\bsearch_path\\b");
    private static final Pattern SCHEMA_IN_JAVA_SQL = Pattern.compile(
        "(?i)\\b(from|into|update|join|table)\\s+(momna|public)\\.[a-z_]");

    @Test
    void migrationsAreNumberedWithoutGaps() throws Exception {
        var versions = migrations().stream().map(LiquibaseMigrationInventoryTest::version).toList();
        assertTrue(!versions.isEmpty(), "No migrations found in " + SQL_DIR);
        assertEquals(IntStream.rangeClosed(1, versions.size()).boxed().toList(), versions,
            "Migrations must be numbered V00001..Vn, each version exactly once");
    }

    @Test
    void everyChangesetIdIsItsFileName() throws Exception {
        var expected = migrations().stream().map(name -> name.substring(0, name.length() - ".sql".length())).toList();
        var ids = new ArrayList<String>();
        var matcher = CHANGELOG_ID.matcher(Files.readString(CHANGELOG));
        while (matcher.find()) {
            ids.add(matcher.group(1));
        }
        assertEquals(expected, ids, "Each changeset id in db.changelog-master.yaml must be its file name without .sql");
    }

    @Test
    void everyMigrationIsListedInTheChangelogOnceAndInOrder() throws Exception {
        var expected = migrations().stream().map(name -> "db/liquibase/sql/" + name).toList();
        var listed = new ArrayList<String>();
        var matcher = CHANGELOG_PATH.matcher(Files.readString(CHANGELOG));
        while (matcher.find()) {
            listed.add(matcher.group(1));
        }
        assertEquals(expected, listed, "db.changelog-master.yaml must list every migration once, in version order");
    }

    @Test
    void migrationsNameNoSchema() throws Exception {
        for (var name : migrations()) {
            var sql = Files.readString(SQL_DIR.resolve(name));
            var matcher = SCHEMA_IN_SQL.matcher(sql);
            assertTrue(!matcher.find(), () -> name + " names a schema (" + matcher.group()
                + "); objects belong in the connection's schema, set by momna.database.schema");
        }
    }

    @Test
    void entitiesNameNoSchema() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Entity.class));
        var entities = scanner.findCandidateComponents("com.momna");
        assertTrue(!entities.isEmpty(), "No entities found");
        for (var candidate : entities) {
            var table = Class.forName(candidate.getBeanClassName()).getAnnotation(Table.class);
            if (table != null) {
                assertTrue(table.schema().isEmpty() && table.catalog().isEmpty(),
                    () -> candidate.getBeanClassName() + " names a schema in @Table");
            }
        }
    }

    @Test
    void sqlInCodeNamesNoSchema() throws Exception {
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (var file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                var matcher = SCHEMA_IN_JAVA_SQL.matcher(Files.readString(file));
                assertTrue(!matcher.find(), () -> file + " names a schema in SQL (" + matcher.group() + ")");
            }
        }
    }

    private static List<String> migrations() throws Exception {
        try (var paths = Files.list(SQL_DIR)) {
            var names = paths.map(path -> path.getFileName().toString()).toList();
            for (var name : names) {
                assertTrue(MIGRATION_NAME.matcher(name).matches(),
                    () -> name + " is not a migration named V<five digits>__lower_snake_case.sql, e.g. V00042__name.sql");
            }
            // Five fixed digits make name order the version order.
            return names.stream().sorted().toList();
        }
    }

    private static int version(String name) {
        var matcher = MIGRATION_NAME.matcher(name);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(name);
        }
        return Integer.parseInt(matcher.group(1));
    }
}
