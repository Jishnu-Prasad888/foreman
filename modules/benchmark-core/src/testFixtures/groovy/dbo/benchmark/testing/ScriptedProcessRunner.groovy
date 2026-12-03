package dbo.benchmark.testing

import dbo.benchmark.process.ProcessOutcome
import dbo.benchmark.process.ProcessRunner

import java.time.Duration
import java.util.function.BooleanSupplier

/**
 * Test double for {@link ProcessRunner}: records every invocation and answers
 * with a handler, which can also write files a tool would have written.
 */
class ScriptedProcessRunner implements ProcessRunner {
    Set<String> installed = [] as Set
    List<List<String>> invocations = []
    List<Duration> timeouts = []
    /** (command) -> ProcessOutcome; default: success with no output. */
    Closure<ProcessOutcome> handler = { List<String> cmd -> ok('') }

    ScriptedProcessRunner(String... installedTools) {
        installed.addAll(installedTools)
    }

    static ProcessOutcome ok(String output) { new ProcessOutcome(0, output, false, 1_000_000L, false) }

    static ProcessOutcome exit(int code, String output) { new ProcessOutcome(code, output, false, 1_000_000L, false) }

    @Override
    ProcessOutcome run(List<String> command, Duration timeout, BooleanSupplier cancelled) {
        invocations << command
        timeouts << timeout
        handler.call(command)
    }

    @Override
    String which(String executable) {
        executable in installed ? "/usr/bin/${executable}" : null
    }

    /** Value following a flag in the last workload invocation (not a --version probe). */
    String arg(String flag) {
        List<String> cmd = invocations.findAll { !('--version' in it) && !('-V' in it) }.last()
        int i = cmd.indexOf(flag)
        i >= 0 && i + 1 < cmd.size() ? cmd[i + 1] : cmd.find { it.startsWith(flag + '=') }?.substring(flag.length() + 1)
    }
}
