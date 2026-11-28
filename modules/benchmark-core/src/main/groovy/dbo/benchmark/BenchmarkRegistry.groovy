package dbo.benchmark

/** Known benchmark adapters, keyed by workload type. */
class BenchmarkRegistry {
    private final Map<String, Benchmark> byName = new LinkedHashMap<>()

    BenchmarkRegistry register(Benchmark benchmark) {
        if (byName.containsKey(benchmark.name)) {
            throw new IllegalArgumentException("benchmark '${benchmark.name}' already registered")
        }
        byName[benchmark.name] = benchmark
        this
    }

    Benchmark get(String name) {
        Benchmark b = byName[name]
        if (!b) throw new IllegalArgumentException("unknown benchmark '${name}'; known: ${byName.keySet().join(', ')}")
        b
    }

    Collection<Benchmark> all() {
        byName.values().asImmutable()
    }
}
