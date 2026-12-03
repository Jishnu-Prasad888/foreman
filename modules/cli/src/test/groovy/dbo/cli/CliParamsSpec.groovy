package dbo.cli

import spock.lang.Specification

class CliParamsSpec extends Specification {

    def "parses typed key=value pairs"() {
        expect:
        CliParams.parse(['duration=30', 'interval=0.5', 'direct=false', 'pattern=randrw', 'blockSize=4k', 'host=10.0.0.1']) ==
            [duration: 30, interval: 0.5, direct: false, pattern: 'randrw', blockSize: '4k', host: '10.0.0.1']
    }

    def "rejects pairs without a key"() {
        when:
        CliParams.parse(['=5'])

        then:
        thrown(IllegalArgumentException)
    }
}
