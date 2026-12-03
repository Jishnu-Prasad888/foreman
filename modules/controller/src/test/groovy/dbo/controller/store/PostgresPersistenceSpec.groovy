package dbo.controller.store

import spock.lang.Requires

import java.sql.DriverManager

/**
 * The same persistence tests on PostgreSQL. Set DBO_TEST_POSTGRES_URL
 * (e.g. jdbc:postgresql://localhost:55432/dbo_test), DBO_TEST_POSTGRES_USER
 * and DBO_TEST_POSTGRES_PASSWORD to run them; every table is dropped first.
 */
@Requires({ System.getenv('DBO_TEST_POSTGRES_URL') })
class PostgresPersistenceSpec extends PersistenceSpec {
    static String url() { System.getenv('DBO_TEST_POSTGRES_URL') }
    static String user() { System.getenv('DBO_TEST_POSTGRES_USER') }
    static String password() { System.getenv('DBO_TEST_POSTGRES_PASSWORD') }

    def setup() {
        DriverManager.getConnection(url(), user(), password()).withCloseable { c ->
            ['measurements', 'runs', 'experiments', 'agents', 'schema_version'].each {
                c.createStatement().execute("DROP TABLE IF EXISTS ${it}".toString())
            }
        }
    }

    @Override
    Store openStore() {
        new JdbcStore(url(), user(), password())
    }
}
