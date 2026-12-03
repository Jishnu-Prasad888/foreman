package dbo.agent

import spock.lang.Specification

import java.time.Instant

class ClockSyncSpec extends Specification {

    static Instant t(long ms) { Instant.ofEpochMilli(1_800_000_000_000L + ms) }

    def "estimates offset from the lowest-latency sample"() {
        given:
        def c = new ClockSync()

        when: 'controller is 500 ms ahead; one sample is delayed asymmetrically'
        c.record(t(0), t(10), t(505))     // rtt 10, offset 500
        c.record(t(100), t(160), t(650))  // rtt 60, skewed: offset 520
        c.record(t(200), t(204), t(702))  // rtt 4, offset 500

        then:
        c.best().rttMs == 4d
        c.best().offsetMs == 500d
        c.toLocal(t(1500)) == t(1000)
        c.toController(t(1000)) == t(1500)
    }

    def "without samples times pass through unchanged"() {
        expect:
        new ClockSync().toLocal(t(42)) == t(42)
    }

    def "ignores samples where the local clock stepped backwards"() {
        given:
        def c = new ClockSync()

        when:
        c.record(t(100), t(50), t(0))

        then:
        c.best() == null
    }
}
