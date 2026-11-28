package dbo.adapters.cpu

import dbo.benchmark.process.ProcessOutcome
import dbo.benchmark.process.ProcessRunner

import java.time.Duration
import java.util.function.BooleanSupplier

class FakeProcessRunner implements ProcessRunner {
    boolean installed = true
    ProcessOutcome workload = new ProcessOutcome(0, '', false, 0, false)
    List<List<String>> invocations = []
    List<Duration> timeouts = []
    long delayMs = 0

    @Override
    ProcessOutcome run(List<String> command, Duration timeout, BooleanSupplier cancelled) {
        invocations << command
        timeouts << timeout
        if (command == ['stress-ng', '--version']) {
            return new ProcessOutcome(0, 'stress-ng, version 0.17.06 (gcc 13.2, x86_64 Linux 6.8.0)\n', false, 0, false)
        }
        if (delayMs) Thread.sleep(delayMs)
        workload
    }

    @Override
    String which(String executable) {
        installed ? "/usr/bin/${executable}" : null
    }
}
