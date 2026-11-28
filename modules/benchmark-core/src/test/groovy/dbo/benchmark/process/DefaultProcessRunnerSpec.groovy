package dbo.benchmark.process

import spock.lang.Specification

import java.time.Duration

class DefaultProcessRunnerSpec extends Specification {

    def runner = new DefaultProcessRunner()

    def "captures interleaved output and exit code"() {
        when:
        def r = runner.run(['sh', '-c', 'echo out; echo err >&2; exit 3'], Duration.ofSeconds(10))

        then:
        r.exitCode == 3
        r.output.contains('out')
        r.output.contains('err')
        !r.timedOut
    }

    def "arguments are passed verbatim, not shell-interpreted"() {
        when:
        def r = runner.run(['echo', '$(whoami); ls'], Duration.ofSeconds(10))

        then:
        r.output.trim() == '$(whoami); ls'
    }

    def "kills a process tree that exceeds its timeout"() {
        when:
        long t0 = System.nanoTime()
        def r = runner.run(['sh', '-c', 'sleep 30 & sleep 30; wait'], Duration.ofMillis(300))

        then:
        r.timedOut
        (System.nanoTime() - t0) < 10_000_000_000L
    }

    def "finds executables on PATH"() {
        expect:
        runner.which('sh') != null
        runner.which('definitely-not-a-real-tool-xyz') == null
    }

    def "stops a process when cancellation is requested"() {
        given:
        def flag = new java.util.concurrent.atomic.AtomicBoolean()
        Thread.start { Thread.sleep(300); flag.set(true) }

        when:
        long t0 = System.nanoTime()
        def r = runner.run(['sleep', '30'], Duration.ofSeconds(60), { flag.get() } as java.util.function.BooleanSupplier)

        then:
        r.cancelled
        !r.timedOut
        (System.nanoTime() - t0) < 10_000_000_000L
    }
}
