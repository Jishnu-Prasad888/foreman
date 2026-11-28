package dbo.cli

import spock.lang.Specification

class MainSpec extends Specification {

    def outBuf = new ByteArrayOutputStream()
    def errBuf = new ByteArrayOutputStream()
    def main = new Main(Main.defaultRegistry(), new PrintStream(outBuf, true), new PrintStream(errBuf, true))

    def "lists benchmarks"() {
        expect:
        main.run(['benchmark', 'list']) == 0
        outBuf.toString().contains('stress-ng')
    }

    def "unknown benchmark type is a usage error"() {
        expect:
        main.run(['benchmark', 'run', 'gpu']) == Main.EXIT_USAGE
        errBuf.toString().contains("unknown benchmark 'gpu'")
    }

    def "invalid parameters are reported before anything runs"() {
        expect:
        main.run(['benchmark', 'run', 'cpu', '--duration', '0']) == Main.EXIT_USAGE
        errBuf.toString().contains('duration must be')
    }

    def "sysinfo prints JSON"() {
        expect:
        main.run(['sysinfo']) == 0
        outBuf.toString().contains('"architecture"')
    }
}
