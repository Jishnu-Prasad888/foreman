package dbo.benchmark.process

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier

class DefaultProcessRunner implements ProcessRunner {
    static final BooleanSupplier NEVER = { false } as BooleanSupplier

    @Override
    ProcessOutcome run(List<String> command, Duration timeout, BooleanSupplier cancelled = NEVER) {
        if (!command) throw new IllegalArgumentException('empty command')
        long t0 = System.nanoTime()
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start()
        process.outputStream.close()

        def output = new ByteArrayOutputStream()
        Thread reader = Thread.start('dbo-process-reader') {
            process.inputStream.withStream { output << it }
        }

        long deadline = t0 + timeout.toNanos()
        boolean timedOut = false
        boolean wasCancelled = false
        while (!process.waitFor(100, TimeUnit.MILLISECONDS)) {
            if (cancelled.asBoolean) { wasCancelled = true; break }
            if (System.nanoTime() - deadline > 0) { timedOut = true; break }
        }
        if (timedOut || wasCancelled) terminate(process)
        int exit = process.waitFor()
        long elapsed = System.nanoTime() - t0
        reader.join(5_000)
        new ProcessOutcome(exit, output.toString('UTF-8'), timedOut, elapsed, wasCancelled)
    }

    /** SIGTERM the process tree, then SIGKILL whatever survives. */
    private static void terminate(Process process) {
        List<ProcessHandle> tree = process.toHandle().descendants().toList() + [process.toHandle()]
        tree*.destroy()
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            tree*.destroyForcibly()
        }
        // stress-ng children can outlive the parent briefly
        tree.findAll { it.alive }*.destroyForcibly()
    }

    @Override
    String which(String executable) {
        if (executable.contains('/')) {
            return Files.isExecutable(Paths.get(executable)) ? executable : null
        }
        String path = System.getenv('PATH') ?: ''
        for (String dir : path.split(File.pathSeparator)) {
            if (!dir) continue
            Path candidate = Paths.get(dir, executable)
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toString()
        }
        null
    }
}
