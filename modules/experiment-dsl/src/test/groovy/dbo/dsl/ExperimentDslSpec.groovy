package dbo.dsl

import spock.lang.Specification

class ExperimentDslSpec extends Specification {

    def "parses the proposal's example definition"() {
        when:
        def p = ExperimentDsl.parse('''
            experiment("rpi-cpu-comparison") {
                description = "Compare CPU performance across Raspberry Pi devices"
                benchmark {
                    type = "cpu"
                    tool = "stress-ng"
                    duration = 300
                    workers = "all"
                    parameters {
                        cpuMethod = "matrixprod"
                    }
                }
                targets {
                    agent("rpi4-node-01")
                    agent("rpi5-node-01")
                }
                execution {
                    mode = "synchronized"
                    repetitions = 3
                    cooldown = 30
                }
                metrics {
                    cpuUtilization = true
                    temperature = true
                    sampleInterval = 1000
                }
                output {
                    format = "json"
                    generateReport = true
                }
            }
        ''')

        then:
        p == [name: 'rpi-cpu-comparison', benchmark: 'cpu',
              parameters: [duration: 300, workers: 'all', cpuMethod: 'matrixprod'],
              targets: ['rpi4-node-01', 'rpi5-node-01'], mode: 'synchronized', repetitions: 3,
              cooldown_seconds: 30, sample_interval_ms: 1000L,
              description: 'Compare CPU performance across Raspberry Pi devices', tool: 'stress-ng']
    }

    def "turning off every metric disables sampling"() {
        expect:
        ExperimentDsl.parse('''
            experiment("x") {
                benchmark { type = "cpu" }
                targets { agent("a") }
                metrics { cpuUtilization = false; temperature = false; frequency = false; memoryUsage = false }
            }
        ''').sample_interval_ms == null
    }

    def "scripts can compute values"() {
        expect:
        ExperimentDsl.parse('''
            def nodes = (1..3).collect { "rpi-${it}".toString() }
            experiment("x") {
                benchmark { type = "cpu"; duration = 60 * 5 }
                targets { nodes.each { agent(it) } }
            }
        ''').with { targets == ['rpi-1', 'rpi-2', 'rpi-3'] && parameters.duration == 300 }
    }

    def "reports mistakes clearly: #problem"() {
        when:
        ExperimentDsl.parse(script)

        then:
        def e = thrown(ExperimentDsl.DslException)
        e.message.contains(message)

        where:
        problem           | script                                                                                   | message
        'typo'            | 'experiment("x") { benchmark { type = "cpu"; duraton = 5 }; targets { agent("a") } }'   | "unknown setting 'duraton'"
        'no targets'      | 'experiment("x") { benchmark { type = "cpu" } }'                                         | 'needs at least one agent'
        'no benchmark'    | 'experiment("x") { targets { agent("a") } }'                                             | 'benchmark { type = ... } is required'
        'two experiments' | 'experiment("x") {}; experiment("y") {}'                                                 | 'exactly one'
        'warmup'          | 'experiment("x") { benchmark { type = "cpu" }; targets { agent("a") }; execution { warmup = 10 } }' | 'warmup is not supported'
        'groups'          | 'experiment("x") { benchmark { type = "cpu" }; targets { group("pis") } }'              | 'groups are not supported'
    }
}
