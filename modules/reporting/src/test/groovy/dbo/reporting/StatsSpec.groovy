package dbo.reporting

import spock.lang.Specification

class StatsSpec extends Specification {

    def "computes descriptive statistics"() {
        when:
        def s = Stats.of([2, 4, 4, 4, 5, 5, 7, 9])

        then:
        s.n == 8
        s.mean == 5d
        s.median == 4.5d
        s.min == 2d
        s.max == 9d
        Math.abs(s.stddev - 2.138d) < 0.001
        Math.abs(s.p90 - 7.6d) < 1e-9
    }

    def "single value has zero spread"() {
        expect:
        Stats.of([3.5]).stddev == 0d
        Stats.of([3.5]).p99 == 3.5d
    }

    def "empty or all-null input yields null"() {
        expect:
        Stats.of([]) == null
        Stats.of([null, null]) == null
    }
}
