package dbo.cli

import spock.lang.Specification

class MainSpec extends Specification {

    def outBuf = new ByteArrayOutputStream()
    def errBuf = new ByteArrayOutputStream()
    def main = new Main(Main.defaultRegistry(), new PrintStream(outBuf, true), new PrintStream(errBuf, true))

    def "lists every benchmark with its tool"() {
        expect:
        main.run(['benchmark', 'list']) == 0
        ['cpu', 'memory', 'storage', 'network', 'latency'].every { b -> outBuf.toString().readLines().any { it.startsWith(b) } }
        outBuf.toString().contains('fio')
    }

    def "malformed --param is a usage error"() {
        expect:
        main.run(['benchmark', 'run', 'memory', '-p', 'nonsense']) == Main.EXIT_USAGE
        errBuf.toString().contains('key=value')
    }

    def "storage refuses a directory outside the allowed one"() {
        expect:
        main.run(['benchmark', 'run', 'storage', '--storage-dir', '/tmp/dbo-allowed', '-p', 'directory=/etc']) == Main.EXIT_USAGE
        errBuf.toString().contains('outside the allowed storage directories')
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
