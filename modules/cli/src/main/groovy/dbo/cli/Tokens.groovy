package dbo.cli

import java.nio.file.Files
import java.nio.file.Paths

/**
 * Tokens come from a file or the DBO_TOKEN environment variable, never a
 * command-line argument, which other users could read from the process list.
 */
final class Tokens {
    private Tokens() {}

    static String resolve(String tokenFile, Map<String, String> env) {
        if (tokenFile) {
            def p = Paths.get(tokenFile)
            if (!Files.isReadable(p)) throw new IllegalArgumentException("cannot read token file ${tokenFile}")
            String t = Files.readString(p).trim()
            if (!t) throw new IllegalArgumentException("token file ${tokenFile} is empty")
            return t
        }
        env.DBO_TOKEN?.trim() ?: null
    }
}
