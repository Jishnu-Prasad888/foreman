package dbo.metrics

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Reads procfs/sysfs relative to a configurable root so parsing can be tested
 * against fixture trees instead of the live machine.
 */
class SystemFiles {
    final Path root

    SystemFiles(Path root = Paths.get('/')) {
        this.root = root
    }

    Path resolve(String absolute) {
        root.resolve(absolute.replaceFirst('^/', ''))
    }

    /** File contents, or null if missing or unreadable (common for hardware sensors). */
    String read(String absolute) {
        Path p = resolve(absolute)
        try {
            Files.isReadable(p) ? new String(Files.readAllBytes(p)) : null
        } catch (IOException ignored) {
            null
        }
    }

    String readTrimmed(String absolute) {
        // device-tree strings are NUL-terminated
        read(absolute)?.replace('\u0000', '')?.trim()
    }

    List<Path> list(String absoluteDir, String glob) {
        Path dir = resolve(absoluteDir)
        if (!Files.isDirectory(dir)) return []
        Files.newDirectoryStream(dir, glob).withCloseable { it.toList().sort() }
    }
}
