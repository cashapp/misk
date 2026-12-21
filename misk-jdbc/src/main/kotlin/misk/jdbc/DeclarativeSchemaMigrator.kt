package misk.jdbc

import java.io.File
import java.sql.ResultSet
import java.sql.Statement
import java.util.regex.Pattern
import misk.logging.getLogger
import misk.resources.ResourceLoader
import misk.spirit.Spirit
import net.sf.jsqlparser.parser.CCJSqlParserUtil
import net.sf.jsqlparser.statement.create.table.CreateTable

internal class DeclarativeSchemaMigrator(
  private val resourceLoader: ResourceLoader,
  private val dataSourceService: DataSourceService,
  private val connector: DataSourceConnector,
  private val spirit: Spirit,
) : BaseSchemaMigrator(resourceLoader, dataSourceService) {
  private val logger = getLogger<DeclarativeSchemaMigrator>()

  override fun validateMigrationFile(migrationFile: MigrationFile): Boolean {
    return !Pattern.compile(connector.config().migrations_resources_regex).matcher(migrationFile.filename).matches()
  }

  override fun applyAll(author: String): MigrationStatus {
    if (connector.config().type.isVitess) {
      // VitessTestDb handles applying declarative schema changes.
      throw UnsupportedOperationException(
        "Declarative schema changes `applyAll()` is not supported for Vitess in Misk."
      )
    }
    var appliedMigrations = false
    val migrationFiles = getMigrationFiles()
    if (migrationFiles.isNotEmpty()) {
      val ddl = generateDiff(migrationFiles)
      if (ddl != null) {
        dataSourceService.dataSource.connection.use { conn ->
          conn.createStatement().use { stmt ->
            if (connector.config().type == DataSourceType.MYSQL) {
              applyMysqlDdl(stmt, ddl)
            } else {
              executeDdl(stmt, ddl)
            }
          }
        }
      }
      appliedMigrations = true
    }

    return if (appliedMigrations) MigrationStatus.Success else MigrationStatus.Empty
  }

  private fun applyMysqlDdl(statement: Statement, ddl: String) {
    val originalMode =
      statement.executeQuery("SELECT @@SESSION.sql_mode").use { rows ->
        check(rows.next())
        rows.getString(1)
      }
    val connection = statement.connection
    connection.prepareStatement("SET SESSION sql_mode = ?").use { setMode ->
      var migrationFailure: Throwable? = null
      try {
        setMode.setString(1, MYSQL_DDL_SQL_MODE)
        setMode.execute()
        executeDdl(statement, ddl)
      } catch (failure: Throwable) {
        migrationFailure = failure
        throw failure
      } finally {
        // The datasource also lends this connection to application code.
        try {
          setMode.setString(1, originalMode)
          setMode.execute()
        } catch (restoreFailure: Throwable) {
          try {
            connection.abort(Runnable::run)
          } catch (abortFailure: Throwable) {
            restoreFailure.addSuppressed(abortFailure)
          }
          if (migrationFailure == null) throw restoreFailure
          migrationFailure.addSuppressed(restoreFailure)
        }
      }
    }
  }

  private fun executeDdl(statement: Statement, ddl: String) {
    // Spirit outputs one statement per line.
    ddl.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.forEach { statement.execute(it) }
  }

  override fun requireAll(): MigrationStatus {
    if (connector.config().type.isVitess) {
      // TODO(aparajon): evaluate if we want to support this, as this can theoretically play nicely with VitessTestDb.
      throw UnsupportedOperationException(
        "Declarative schema changes `requireAll()` is not currently supported for Vitess in Misk."
      )
    }

    val expectedTables = availableMigrations()
    val actualTables = appliedMigrations()
    val excludedTables = excludedTables()
    compareMigrations(expectedTables, actualTables, excludedTables)

    return MigrationStatus.Success
  }

  private fun generateDiff(migrationFiles: List<MigrationFile>): String? {
    val config = connector.config()
    val dsn = "${config.username}:${config.password}@tcp(${config.host}:${config.port})/${config.database}"
    val sqlFiles = migrationFiles.associate { File(it.filename).name to resourceLoader.utf8(it.filename)!! }
    val result = spirit.diff(dsn, sqlFiles)
    logger.info { "Spirit diff result: hasDiff=${result.hasDiff}" }
    return result.diff
  }

  private fun excludedTables(): Set<String> {
    return connector.config().declarative_schema_config?.excluded_tables?.toSet() ?: emptySet()
  }

  /** Compare expected tables from migration files to actual database tables */
  private fun compareMigrations(
    expectedTables: Map<String, Set<String>>,
    actualTables: Map<String, Set<String>>,
    excludedTables: Set<String>,
  ) {
    logger.info { "Comparing expected tables $expectedTables to actual tables $actualTables in the database" }
    for ((expectedTable, expectedColumns) in expectedTables) {
      if (excludedTables.contains(expectedTable)) {
        continue
      }
      // Check if table exists in the database
      val actualColumns =
        actualTables[expectedTable]
          ?: throw IllegalStateException("Error: Table $expectedTable missing in the database.")

      // Compare columns in the migration file to actual columns in the database
      for (columnName in expectedColumns) {
        if (!actualColumns.contains(columnName)) {
          throw IllegalStateException("Error: Column $columnName for table $expectedTable is missing in the database.")
        }
      }
    }
  }

  /** Helper function to parse migration files and extract expected tables and columns */
  private fun availableMigrations(): Map<String, Set<String>> {
    // Read the .sql Files
    val migrationFiles = getMigrationFiles()
    val tables = mutableMapOf<String, Set<String>>()

    for (file in migrationFiles) {
      val fileContent = resourceLoader.utf8(file.filename).toString()

      try {
        // Parse the file content
        val statement = CCJSqlParserUtil.parse(stripVisibilityAttributes(fileContent))

        // Check if the parsed statement is a CREATE TABLE statement
        if (statement is CreateTable) {
          val tableName = statement.table.name.lowercase().removeSurrounding("`")
          val columns = mutableSetOf<String>()

          // Iterate over columns to extract names and data types
          statement.columnDefinitions?.forEach { columnDefinition ->
            columns.add(columnDefinition.columnName.lowercase().removeSurrounding("`"))
          }

          tables[tableName] = columns
        } else {
          throw IllegalStateException("No valid CREATE TABLE statement found in ${file.filename}")
        }
      } catch (e: Exception) {
        throw IllegalStateException("Failed to parse SQL in ${file.filename}: ${e.message}", e)
      }
    }

    return tables
  }

  /**
   * Removes MySQL `VISIBLE`/`INVISIBLE` index and column attributes before parsing.
   *
   * JSqlParser does not understand MySQL visibility attributes and fails on statements like `KEY idx (col) INVISIBLE`,
   * but this validation only extracts table and column names, which visibility never affects. Backtick-quoted
   * identifiers are left untouched, so a column named `visible` or `invisible` still parses correctly.
   */
  private fun stripVisibilityAttributes(sql: String): String = VISIBILITY_ATTRIBUTE_REGEX.replace(sql, "")

  /** Helper function to parse database and extract actual tables and columns */
  private fun appliedMigrations(): Map<String, Set<String>> {
    // Store actual database tables and their columns
    val actualTables = mutableMapOf<String, Set<String>>()
    val dbName = connector.config().database

    dataSourceService.dataSource.connection.use { conn ->
      // Use DatabaseMetaData to get all table names
      val metaData = conn.metaData
      val tablesResultSet: ResultSet = metaData.getTables(dbName, null, "%", arrayOf("TABLE"))

      // Iterate through all tables in the database
      while (tablesResultSet.next()) {
        val tableName = tablesResultSet.getString("TABLE_NAME").lowercase()

        // For each table, get column names and types
        val actualColumns = mutableSetOf<String>()
        val columnsResultSet: ResultSet = metaData.getColumns(dbName, null, tableName, "%")
        while (columnsResultSet.next()) {
          actualColumns.add(columnsResultSet.getString("COLUMN_NAME").lowercase())
        }

        // Close resources for this table
        columnsResultSet.close()
        actualTables[tableName] = actualColumns
      }

      tablesResultSet.close()
    }

    return actualTables
  }

  companion object {
    // Match Spirit's DBConfig.StrictSQLMode for native DDL, which allows legacy zero-date defaults.
    // https://github.com/block/spirit/blob/511c639dde2c5cb83d3635fdf4c7d7396ace5b37/pkg/dbconn/conn.go#L318-L319
    private const val MYSQL_DDL_SQL_MODE = "NO_AUTO_VALUE_ON_ZERO,STRICT_ALL_TABLES,NO_ENGINE_SUBSTITUTION"
    private val VISIBILITY_ATTRIBUTE_REGEX = Regex("(?i)(?<![`\\w])(?:IN)?VISIBLE(?![`\\w])")
  }
}
