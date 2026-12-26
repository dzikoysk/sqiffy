package com.dzikoysk.sqiffy.e2e

import com.dzikoysk.sqiffy.changelog.ChangelogBuilder
import com.dzikoysk.sqiffy.changelog.generator.dialects.SqliteSchemeGenerator
import com.dzikoysk.sqiffy.changelog.table
import com.dzikoysk.sqiffy.definition.*
import com.dzikoysk.sqiffy.dialect.SqliteDatabase
import com.dzikoysk.sqiffy.migrator.SqiffyMigrator
import com.dzikoysk.sqiffy.migrator.repairSchema
import com.dzikoysk.sqiffy.shared.createSQLiteDataSource
import kotlin.reflect.KClass
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

internal class SqliteDependencyTest {

    private fun SqliteDatabase.createSearch() {
        sql(
            "CREATE VIRTUAL TABLE search USING fts5(title, content='items', content_rowid='rowid')",
            "INSERT INTO search(search) VALUES ('rebuild')"
        )
    }

    private fun SqliteDatabase.search() =
        rawQuery("SELECT title FROM search WHERE search MATCH 'Apple'") { it.getString(1) }

    @Test
    fun `should roll back a repair that would swap the rows referenced by FTS`() {
        val change = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RETYPE, name = "id", type = DataType.SERIAL)
        ))
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(items())))
            db.sql("UPDATE sqiffy_metadata SET value='2'", "INSERT INTO items VALUES (2,'Apple'), (1,'Pear')")
            db.createSearch()
            val changes = changelog(items(), change)
            assertThatThrownBy { db.repairSchema(changes) }.hasMessageContaining("rowids")
            assertThat(db.search()).containsExactly("Apple")
            db.sql("UPDATE items SET id=rowid")
            db.repairSchema(changes)
            assertThat(db.search()).containsExactly("Apple")
        }
    }

    @Test
    fun `should refuse a repair that would reorder columns used by positional inserts`() {
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(items())))
            db.sql(
                "DROP TABLE items",
                "CREATE TABLE items(title TEXT, id INT)",
                "CREATE TABLE incoming(title TEXT, id INT)",
                "CREATE TRIGGER copy AFTER INSERT ON incoming BEGIN INSERT INTO items VALUES(new.title,new.id); END"
            )
            assertThatThrownBy { db.repairSchema(changelog(items())) }.hasMessageContaining("Unexpected columns")
            db.sql("INSERT INTO incoming VALUES ('Apple',1)")
            assertThat(db.rawQuery("SELECT title FROM items WHERE id=1") { it.getString(1) }).containsExactly("Apple")
        }
    }

    @Test
    fun `should compare the exact converted bigserial key to the rowid`() {
        val first = DefinitionVersion(version = "1", name = "items", properties = arrayOf(Property(name = "id", type = DataType.TEXT)))
        val second = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RETYPE, name = "id", type = DataType.BIGSERIAL)
        ))
        testUpgrade(first, second) { db, upgrade ->
            db.sql("INSERT INTO items (rowid,id) VALUES (9007199254740992,'9007199254740993.00')")
            assertThatThrownBy { upgrade() }.hasMessageContaining("rowids")
            db.sql("UPDATE items SET id='9007199254740992.00'")
            upgrade()
            assertThat(db.rawQuery("SELECT rowid FROM items") { it.getLong(1) }).containsExactly(9007199254740992L)
        }
    }

    @Test
    fun `should refuse table and column changes that break an external FTS index`() {
        val rename = Property(operation = PropertyDefinitionOperation.RENAME, name = "title", rename = "label")
        val shadow = Property(name = "RowId", type = DataType.INT, nullable = true)
        for (change in listOf(
            DefinitionVersion(version = "2", name = "new_items"),
            DefinitionVersion(version = "2", properties = arrayOf(rename)),
            DefinitionVersion(version = "2", properties = arrayOf(shadow)),
            removeTitle()
        )) {
            testUpgrade(items(), change) { db, upgrade ->
                db.sql("INSERT INTO items VALUES (1,'Apple')")
                db.createSearch()
                assertThatThrownBy { upgrade() }.hasMessageContaining("FTS")
                assertThat(db.search()).containsExactly("Apple")
                db.sql("DROP TABLE search")
                upgrade()
            }
        }
    }

    @Test
    fun `should reject conversions that change indexed content during upgrade or repair`() {
        val change = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RETYPE, name = "title", type = DataType.INT)
        ))
        testUpgrade(items(), change) { db, upgrade ->
            db.sql("INSERT INTO items VALUES (1,'001')")
            db.createSearch()
            assertThatThrownBy { upgrade() }.hasMessageContaining("FTS")
            db.sql("UPDATE sqiffy_metadata SET value='2'")
            assertThatThrownBy { db.repairSchema(changelog(items(), change)) }.hasMessageContaining("FTS")
            assertThat(db.rawQuery("SELECT title FROM search WHERE search MATCH '001'") { it.getString(1) }).containsExactly("001")
            db.sql("INSERT INTO search(search,rank) VALUES('integrity-check',1)")
        }
    }

    @Test
    fun `should protect views from new columns shadowing rowid aliases`() {
        val add = DefinitionVersion(version = "2", properties = arrayOf(Property(name = "oid", type = DataType.INT, nullable = true)))
        testUpgrade(items(), add) { db, upgrade ->
            db.sql("INSERT INTO items VALUES(7,'Apple')", "CREATE VIEW ids AS SELECT oid AS n FROM items")
            assertThatThrownBy { upgrade() }.hasMessageContaining("Check views")
            assertThat(db.rawQuery("SELECT n FROM ids") { it.getInt(1) }).containsExactly(1)
        }
    }

    @Test
    fun `should roll back an addition that makes an existing trigger ambiguous`() {
        val add = DefinitionVersion(version = "2", properties = arrayOf(Property(name = "title", type = DataType.TEXT, nullable = true)))
        val first = DefinitionVersion(version = "1", name = "items", properties = arrayOf(Property(name = "id", type = DataType.INT)))
        testUpgrade(first, add) { db, upgrade ->
            db.sql(
                "CREATE TABLE labels(id INT, title TEXT)",
                "CREATE TABLE audit(title TEXT)",
                "INSERT INTO audit VALUES(NULL)",
                "INSERT INTO labels VALUES(1,'first'),(2,'second')",
                """CREATE TRIGGER copy AFTER INSERT ON items BEGIN
                    UPDATE audit SET title=(SELECT title FROM items JOIN labels USING(id) WHERE items.id=new.id);
                END""",
                "INSERT INTO items VALUES(1)"
            )
            assertThat(db.rawQuery("SELECT title FROM audit") { it.getString(1) }).containsExactly("first")
            assertThatThrownBy { upgrade() }.hasMessageContaining("ambiguous")
            db.sql("INSERT INTO items VALUES(2)")
            assertThat(db.rawQuery("SELECT title FROM audit") { it.getString(1) }).containsExactly("second")
        }
    }

    @Test
    fun `should add a parent key and self reference in the same Liquibase version`() {
        val first = DefinitionVersion(version = "1", name = "nodes", properties = arrayOf(
            Property(name = "id", type = DataType.INT), Property(name = "parent", type = DataType.INT, nullable = true)
        ))
        val fk = Constraint(type = ConstraintType.FOREIGN_KEY, name = "fk", on = arrayOf("parent"),
            referenced = UserDefinition::class, references = "id")
        val pk = Constraint(type = ConstraintType.PRIMARY_KEY, name = "pk", on = arrayOf("id"))
        val index = Index(type = IndexType.UNIQUE_INDEX, name = "uq", columns = arrayOf("id"))
        for (second in listOf(
            DefinitionVersion(version = "2", constraints = arrayOf(pk, fk)),
            DefinitionVersion(version = "2", constraints = arrayOf(fk), indices = arrayOf(index))
        )) {
            val nodes = table(UserDefinition::class.qualifiedName!!, first, second)
            val changes = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(nodes))
            SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
                db.applyLiquibaseVersion(changes, "1")
                db.sql("INSERT INTO nodes VALUES(1,NULL),(2,1)")
                db.applyLiquibaseVersion(changes, "2")
                assertThat(db.rawQuery("SELECT parent FROM nodes WHERE id=2") { it.getInt(1) }).containsExactly(1)
                assertThatThrownBy { db.sql("INSERT INTO nodes VALUES(3,4)") }.hasMessageContaining("FOREIGN KEY")
            }
        }
    }

    @Test
    fun `should install both sides of a cyclic foreign key in one Liquibase version`() {
        fun nodes(source: String, name: String, parent: KClass<*>) = table(source,
            DefinitionVersion(version = "1", name = name, properties = arrayOf(
                Property(name = "id", type = DataType.INT), Property(name = "pid", type = DataType.INT)
            )),
            DefinitionVersion(version = "2", constraints = arrayOf(
                Constraint(type = ConstraintType.PRIMARY_KEY, name = "pk_$name", on = arrayOf("id")),
                Constraint(type = ConstraintType.FOREIGN_KEY, name = "fk_$name", on = arrayOf("pid"), referenced = parent, references = "id")
            ))
        )
        val a = nodes(UserDefinition::class.qualifiedName!!, "a", GuildDefinition::class)
        val b = nodes(GuildDefinition::class.qualifiedName!!, "b", UserDefinition::class)
        val changes = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(a, b))
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.applyLiquibaseVersion(changes, "1")
            db.sql("INSERT INTO a VALUES (1,2)", "INSERT INTO b VALUES (2,1)")
            db.applyLiquibaseVersion(changes, "2")
            assertThatThrownBy { db.sql("DELETE FROM a") }.hasMessageContaining("FOREIGN KEY")
            assertThatThrownBy { db.sql("DELETE FROM b") }.hasMessageContaining("FOREIGN KEY")
            assertThat(db.rawQuery("SELECT name FROM sqlite_schema WHERE name GLOB '__sqiffy_*'") { it.getString(1) }).isEmpty()
        }
    }

    @Test
    fun `should rename a table by case and keep its index through a native column rename`() {
        val first = items(Index(type = IndexType.INDEX, name = "ix", columns = arrayOf("title")))
        val second = DefinitionVersion(version = "2", name = "Items", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RENAME, name = "title", rename = "label")
        ))
        val changes = changelog(first, second).getAllChanges().last().changes
        assertThat(changes.map { it.query }).noneMatch { "DROP INDEX" in it || "CREATE INDEX" in it }
        testUpgrade(first, second) { db, upgrade ->
            db.sql("INSERT INTO items VALUES (1,'Apple')")
            upgrade()
            assertThat(db.rawQuery("SELECT tbl_name FROM sqlite_schema WHERE name='ix'") { it.getString(1) }).containsExactly("Items")
            assertThat(db.rawQuery("SELECT label FROM Items INDEXED BY ix") { it.getString(1) }).containsExactly("Apple")
        }
    }

    @Test
    fun `should rename tables in sequence and move an index between them`() {
        val id = Property(name = "id", type = DataType.INT)
        val index = Index(type = IndexType.INDEX, name = "ix", columns = arrayOf("id"))
        val drop = Index(operation = IndexDefinitionOperation.REMOVE_INDEX, type = IndexType.INDEX, name = "ix")
        val b = table("B", DefinitionVersion(version = "1", name = "b", properties = arrayOf(id), indices = arrayOf(index)),
            DefinitionVersion(version = "2", name = "c", indices = arrayOf(drop)))
        val a = table("A", DefinitionVersion(version = "1", name = "a", properties = arrayOf(id)),
            DefinitionVersion(version = "2", name = "b", indices = arrayOf(index)))
        val changes = ChangelogBuilder(SqliteSchemeGenerator, NamingStrategy.RAW).generateChangeLog(emptyList(), listOf(b, a))
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.applyLiquibaseVersion(changes, "1")
            db.sql("INSERT INTO a VALUES (1)", "INSERT INTO b VALUES (2)")
            db.applyLiquibaseVersion(changes, "2")
            assertThat(db.rawQuery("SELECT id FROM b") { it.getInt(1) }).containsExactly(1)
            assertThat(db.rawQuery("SELECT id FROM c") { it.getInt(1) }).containsExactly(2)
            assertThat(db.rawQuery("SELECT tbl_name FROM sqlite_schema WHERE name='ix'") { it.getString(1) }).containsExactly("b")
        }
    }

    @Test
    fun `should keep rowids used by external content search during a rebuild`() {
        val change = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RETYPE, name = "id", type = DataType.LONG)
        ))
        testUpgrade(items(), change) { db, upgrade ->
            db.sql(
                "INSERT INTO items VALUES (1, 'Junk'), (2, 'Apple'), (3, 'Pear')",
                "DELETE FROM items WHERE id=1"
            )
            db.createSearch()
            upgrade()
            assertThat(db.search()).containsExactly("Apple")
        }
    }

    @Test
    fun `should refuse to change row identities when promoting a column to serial`() {
        val change = DefinitionVersion(version = "2", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RETYPE, name = "id", type = DataType.SERIAL)
        ))
        testUpgrade(items(), change) { db, upgrade ->
            db.sql("INSERT INTO items VALUES (2, 'Apple'), (1, 'Pear')")
            assertThatThrownBy { upgrade() }.hasMessageContaining("rowids")
            assertThat(db.rawQuery("SELECT title FROM items WHERE rowid=1") { it.getString(1) }).containsExactly("Apple")
            db.sql("UPDATE items SET id=rowid")
            upgrade()
            db.sql("INSERT INTO items(title) VALUES ('Kiwi')")
            assertThat(db.rawQuery("SELECT id FROM items WHERE title='Kiwi'") { it.getInt(1) }).containsExactly(3)
        }
    }

    @Test
    fun `should add and drop a rowid alias by rebuilding and reject unsafe native renames`() {
        val first = items()
        val add = DefinitionVersion(version = "2", properties = arrayOf(Property(name = "oid", type = DataType.INT, nullable = true)))
        val remove = DefinitionVersion(version = "3", properties = arrayOf(Property(operation = PropertyDefinitionOperation.REMOVE, name = "oid")))
        val rename = DefinitionVersion(version = "3", properties = arrayOf(
            Property(operation = PropertyDefinitionOperation.RENAME, name = "oid", rename = "external_id")
        ))
        assertThatThrownBy { changelog(first, add, rename) }.hasMessageContaining("rowid alias")
        SqliteDatabase.createSqliteDatabase(dataSource = createSQLiteDataSource()).use { db ->
            db.runMigrations(SqiffyMigrator(changelog(first)))
            db.sql("INSERT INTO items (rowid,id,title) VALUES (10,2,'Apple')")
            db.runMigrations(SqiffyMigrator(changelog(first, add)))
            db.sql("UPDATE items SET oid=20")
            assertThat(db.rawQuery("SELECT rowid,oid FROM items") { it.getInt(1) to it.getInt(2) }).containsExactly(10 to 20)
            db.runMigrations(SqiffyMigrator(changelog(first, add, remove)))
            assertThat(db.rawQuery("SELECT oid FROM items") { it.getInt(1) }).containsExactly(10)
        }
    }

    @Test
    fun `should distinguish a user column named rowid from the implicit rowid`() {
        val first = DefinitionVersion(version = "1", name = "items", properties = arrayOf(
            Property(name = "RowID", type = DataType.TEXT), Property(name = "title", type = DataType.TEXT)
        ))
        testUpgrade(first, removeTitle()) { db, upgrade ->
            db.sql("INSERT INTO items (_rowid_, RowID, title) VALUES (10, 'custom', 'old')")
            upgrade()
            assertThat(db.rawQuery("SELECT _rowid_, RowID FROM items") { it.getInt(1) to it.getString(2) }).containsExactly(10 to "custom")
        }
    }
}
