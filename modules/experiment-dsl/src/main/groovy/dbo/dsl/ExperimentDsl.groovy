package dbo.dsl

import org.codehaus.groovy.control.CompilerConfiguration

/**
 * Evaluates an experiment definition script (§7) into the controller's
 * experiment payload:
 *
 * <pre>
 * experiment("rpi-cpu-comparison") {
 *     description = "Compare CPU performance across Raspberry Pi devices"
 *     benchmark {
 *         type = "cpu"
 *         duration = 60
 *         workers = "all"
 *         parameters { cpuMethod = "matrixprod" }
 *     }
 *     targets { agent("rpi4-node-01"); agent("rpi5-node-01") }
 *     execution { mode = "synchronized"; repetitions = 3; cooldown = 30 }
 *     metrics { sampleInterval = 500 }
 * }
 * </pre>
 *
 * The script is ordinary Groovy run with the caller's permissions: it is the
 * user's own file, like a build script, and it is evaluated on the CLI side.
 * The controller only ever receives the resulting JSON.
 */
class ExperimentDsl {

    static Map<String, Object> parse(String scriptText, String fileName = 'experiment.groovy') {
        def config = new CompilerConfiguration(scriptBaseClass: ExperimentScript.name)
        def shell = new GroovyShell(ExperimentDsl.classLoader, new Binding(), config)
        ExperimentScript script = shell.parse(scriptText, fileName.replaceAll(/[^A-Za-z0-9_]/, '_')) as ExperimentScript
        try {
            script.run()
        } catch (MissingPropertyException e) {
            throw new DslException("unknown setting '${e.property}'")
        } catch (MissingMethodException e) {
            throw new DslException("unknown block or call '${e.method}'")
        }
        if (script.definitions.size() != 1) {
            throw new DslException("expected exactly one experiment(...) block, found ${script.definitions.size()}")
        }
        script.definitions[0].toPayload()
    }

    static class DslException extends RuntimeException {
        DslException(String message) { super(message) }
    }

    /** Runs a block against a delegate so only that block's settings are visible. */
    static void configure(Object delegate, Closure block) {
        Closure c = block.rehydrate(delegate, block.owner, block.thisObject)
        c.resolveStrategy = Closure.DELEGATE_ONLY
        c.call()
    }

    /** Base class for definition scripts. */
    abstract static class ExperimentScript extends Script {
        List<ExperimentSpec> definitions = []

        void experiment(String name, @DelegatesTo(ExperimentSpec) Closure block) {
            def spec = new ExperimentSpec(name: name)
            configure(spec, block)
            definitions << spec
        }
    }

    static class ExperimentSpec {
        String name
        String description
        BenchmarkSpec benchmark
        List<String> targets = []
        ExecutionSpec execution = new ExecutionSpec()
        MetricsSpec metrics = new MetricsSpec()

        void benchmark(@DelegatesTo(BenchmarkSpec) Closure block) {
            benchmark = new BenchmarkSpec()
            configure(benchmark, block)
        }

        void targets(@DelegatesTo(TargetsSpec) Closure block) {
            def t = new TargetsSpec()
            configure(t, block)
            targets = t.agents
        }

        void execution(@DelegatesTo(ExecutionSpec) Closure block) { configure(execution, block) }

        void metrics(@DelegatesTo(MetricsSpec) Closure block) { configure(metrics, block) }

        /** Accepted for compatibility with the proposal; output is chosen on the command line. */
        void output(Closure block) { configure(new OutputSpec(), block) }

        Map<String, Object> toPayload() {
            if (!benchmark?.type) throw new DslException('benchmark { type = ... } is required')
            if (!targets) throw new DslException('targets { agent("...") } needs at least one agent')
            if (execution.warmup) {
                throw new DslException('execution.warmup is not supported yet; use repetitions and cooldown')
            }
            Map<String, Object> params = new LinkedHashMap<>()
            if (benchmark.duration != null) params.duration = benchmark.duration
            if (benchmark.workers != null) params.workers = benchmark.workers
            params.putAll(benchmark.parameters)

            Map<String, Object> p = [name: name, benchmark: benchmark.type, parameters: params, targets: targets,
                                     mode: execution.mode, repetitions: execution.repetitions,
                                     cooldown_seconds: execution.cooldown,
                                     sample_interval_ms: metrics.enabled ? metrics.sampleInterval : null]
            if (description) p.description = description
            if (execution.prepareTimeout != null) p.prepare_timeout_seconds = execution.prepareTimeout
            if (benchmark.tool) p.tool = benchmark.tool
            p
        }
    }

    static class BenchmarkSpec {
        String type
        String tool
        Object duration
        Object workers
        Map<String, Object> parameters = [:]

        void parameters(Closure block) {
            def bag = new ParameterBag()
            configure(bag, block)
            parameters.putAll(bag.values)
        }
    }

    static class TargetsSpec {
        List<String> agents = []
        void agent(String id) { agents << id }
        void group(String name) { throw new DslException("agent groups are not supported yet (group '${name}')") }
    }

    static class ExecutionSpec {
        String mode = 'parallel'
        int repetitions = 1
        Integer warmup
        int cooldown = 0
        Integer prepareTimeout
    }

    static class MetricsSpec {
        boolean cpuUtilization = true
        boolean temperature = true
        boolean frequency = true
        boolean memoryUsage = true
        long sampleInterval = 500

        boolean isEnabled() { cpuUtilization || temperature || frequency || memoryUsage }
    }

    static class OutputSpec {
        String format
        boolean generateReport
    }
}
