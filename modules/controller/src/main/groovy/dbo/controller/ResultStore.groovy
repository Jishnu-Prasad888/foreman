package dbo.controller

import dbo.common.Json

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Writes each received result to {@code <dataDir>/results/<run_id>.json}.
 * A stopgap until the database in Phase 5; run state itself is in memory.
 */
class ResultStore {
    final Path dir

    ResultStore(Path dataDir) {
        this.dir = dataDir.resolve('results')
        Files.createDirectories(dir)
    }

    Path save(String runId, Map<String, Object> result) {
        if (!(runId ==~ /[A-Za-z0-9._-]{1,128}/)) throw new IllegalArgumentException("unsafe run id: ${runId}")
        Path target = dir.resolve("${runId}.json")
        Path tmp = dir.resolve(".${runId}.json.tmp")
        Files.writeString(tmp, Json.write(result) + '\n')
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        target
    }
}
