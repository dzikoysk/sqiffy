---
outline: deep
---

# Dialects

Sqiffy supports dialect-specific queries. This allows you to write queries that are specific to the database you are using.

## PostgreSQL

* Upsert:

```kotlin
val (id, displayName) = 
    postgresDatabase
        .upsert(UserTable)
        .insert {
            it[UserTable.name] = "panda"
            it[UserTable.displayName] = "Panda"
        }
        .update {
            it[UserTable.displayName] = "Giant Panda"
        }
        .execute { it[UserTable.id] to it[UserPanda.displayName] }
        .first()
```
## SQLite

Use the Xerial driver, tested with `org.xerial:sqlite-jdbc:3.53.1.0`. Supply a persistent path to
`createSQLiteDataSource`. The no-argument helper creates a temporary file for tests.

```kotlin
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.shared.createSQLiteDataSource
import java.nio.file.Path

val database = SqliteDatabase.createSqliteDatabase(
    dataSource = createSQLiteDataSource(Path.of("app.db"))
)
val changes = database.generateChangeLog(tables = listOf(UserDefinition::class))
database.runMigrations(SqiffyMigrator(changes))
```

The shared `generateChangeLog(tables)` works on all databases. For stored functions, call
`generateChangeLog(tables, functions)` on a typed `PostgresDatabase` or `MySqlDatabase`.
KSP warns and excludes stored functions when generating for SQLite. PostgreSQL's `upsert`
and explicit null ordering remain on the PostgreSQL DSL. Recompile clients after upgrading.

### Values and queries

- SQLite uses `INTEGER PRIMARY KEY AUTOINCREMENT` for `SERIAL` and `BIGSERIAL`. A table can have
  one generated key and cannot use a different primary key at the same time.
- `insertOrIgnore` requires explicit values and a conflict target matching a unique constraint or index.
  Other constraint violations fail the insert. Generated-key inserts use `RETURNING`.
- SQLite stores instants as UTC text with nine fractional digits. Use the same format in raw SQL.
  The DSL checks lengths, UUID structure, boolean values and enum membership through generated constraints.
- Sqiffy stores `DECIMAL` and `NUMERIC` as text and registers a numeric collation, validation and arithmetic
  functions on its SQLite connections. Bind decimal values as `BigDecimal` or quoted text. SQL numeric literals
  can lose precision before reaching the column. Values outside a declared precision or scale fail validation.
  Division and averages use DECIMAL128. The `sum()` and `avg()` overloads for `Column<BigDecimal>` return
  `BigDecimal?` on all targets. Raw SQLite arithmetic and aggregates still use native numeric conversions.
  External tools and standalone Liquibase connections need the same functions and collation for decimal schemas.
- SQLite's default `LIKE` ignores ASCII case. Unicode case folding depends on the SQLite build.
  Ascending order puts nulls first. Keep write transactions short because SQLite serializes writers.

### Existing databases

`SqiffyMigrator` verifies the recorded schema before upgrading. For changes that require rebuilding a table,
it copies the rows, restores indexes and triggers, and checks foreign keys before committing. A rebuild
requires room for a second copy of the table. Stop other writers during migration.

Older releases could record a version without applying constraints, defaults or type changes. If verification
reports a mismatch, back up the file and inspect the stored schema and data. For a database managed by
`SqiffyMigrator`, test the following once on a copy with the complete original version history.

```kotlin
import com.dzikoysk.sqiffy.migrator.repairSchema

database.repairSchema(changes)
database.runMigrations(SqiffyMigrator(changes))
```

Repair rebuilds tables at the recorded version from the supplied definitions. Include any custom table
constraints in the definitions before repair. Unexpected columns, duplicate keys and orphaned rows can
stop repair. Resolve those conflicts explicitly. Repair cannot recover precision already lost in old files.

For Liquibase, select `Dialect.SQLITE` in `@ChangelogDefinition`. Generated files group each version into
one changeset. A rebuild stops if external triggers, unmanaged indexes or cascading references could
cause data loss. For a previously deployed Liquibase history, keep the old files and add a reviewed
forward migration. The new generated paths and changeset IDs differ from the old layout.
