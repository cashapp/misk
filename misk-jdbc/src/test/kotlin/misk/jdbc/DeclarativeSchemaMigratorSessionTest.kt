package misk.jdbc

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.Executor
import javax.sql.DataSource
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import misk.resources.MemoryResourceLoaderBackend
import misk.resources.ResourceLoader
import misk.spirit.SchemaDiff
import misk.spirit.Spirit
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

internal class DeclarativeSchemaMigratorSessionTest {
  private val connection = mock(Connection::class.java)
  private val statement = mock(Statement::class.java)
  private val setMode = mock(PreparedStatement::class.java)
  private val ddl = "CREATE TABLE example (id bigint PRIMARY KEY)"
  private val originalMode = ""
  private val migrator: DeclarativeSchemaMigrator

  init {
    val config =
      DataSourceConfig(
        type = DataSourceType.MYSQL,
        host = "localhost",
        port = 3306,
        database = "test",
        username = "root",
        password = "",
        migrations_resource = "memory:/migrations",
        migrations_format = MigrationsFormat.DECLARATIVE,
      )
    val resources = ResourceLoader(mapOf("memory:" to MemoryResourceLoaderBackend()))
    resources.put("memory:/migrations/example.sql", ddl)
    val rows = mock(ResultSet::class.java)
    val dataSource = mock(DataSource::class.java)
    val dataSourceService = mock(DataSourceService::class.java)
    val spirit = mock(Spirit::class.java)

    `when`(rows.next()).thenReturn(true)
    `when`(rows.getString(1)).thenReturn(originalMode)
    `when`(statement.executeQuery("SELECT @@SESSION.sql_mode")).thenReturn(rows)
    `when`(statement.connection).thenReturn(connection)
    `when`(connection.prepareStatement("SET SESSION sql_mode = ?")).thenReturn(setMode)
    `when`(connection.createStatement()).thenReturn(statement)
    `when`(dataSource.connection).thenReturn(connection)
    `when`(dataSourceService.dataSource).thenReturn(dataSource)
    `when`(dataSourceService.config()).thenReturn(config)
    `when`(spirit.diff("root:@tcp(localhost:3306)/test", mapOf("example.sql" to ddl)))
      .thenReturn(SchemaDiff(diff = ddl, hasDiff = true))
    migrator = DeclarativeSchemaMigrator(resources, dataSourceService, dataSourceService, spirit)
  }

  @Test
  fun restoresOriginalModeWhenInitialSetFails() {
    val setupFailure = SQLException("initial SET failed")
    `when`(setMode.execute()).thenThrow(setupFailure).thenReturn(false)

    assertSame(setupFailure, assertFailsWith<SQLException> { migrator.applyAll("test") })

    val order = inOrder(setMode)
    order.verify(setMode).execute()
    order.verify(setMode).setString(1, originalMode)
    order.verify(setMode).execute()
  }

  @Test
  fun preservesDdlFailureAndAbortsConnectionWhenRestoreFails() {
    val ddlFailure = SQLException("DDL failed")
    val restoreFailure = SQLException("restoring sql_mode failed")
    `when`(statement.execute(ddl)).thenThrow(ddlFailure)
    `when`(setMode.execute()).thenReturn(false).thenThrow(restoreFailure)

    val failure = assertFailsWith<SQLException> { migrator.applyAll("test") }

    assertSame(ddlFailure, failure)
    assertThat(failure.suppressed).containsExactly(restoreFailure)
    verify(connection).abort(any(Executor::class.java))
  }
}
