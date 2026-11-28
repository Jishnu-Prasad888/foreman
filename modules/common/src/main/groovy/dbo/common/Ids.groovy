package dbo.common

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Stable, sortable identifiers. Run IDs make result submission idempotent later on. */
final class Ids {
    private static final DateTimeFormatter STAMP =
        DateTimeFormatter.ofPattern('yyyyMMdd-HHmmss').withZone(ZoneOffset.UTC)

    private Ids() {}

    static String newRunId(Instant now = Instant.now()) {
        "run-${STAMP.format(now)}-${UUID.randomUUID().toString().substring(0, 8)}"
    }
}
