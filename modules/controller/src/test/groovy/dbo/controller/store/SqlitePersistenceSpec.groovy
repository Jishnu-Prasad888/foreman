package dbo.controller.store

import spock.lang.TempDir

import java.nio.file.Path

class SqlitePersistenceSpec extends PersistenceSpec {
    @TempDir
    Path dir

    @Override
    Store openStore() {
        JdbcStore.sqlite(dir.resolve('data/dbo.db'))
    }
}
