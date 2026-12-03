package dbo.benchmark

/**
 * Validates an adapter's configuration, collecting every problem rather than
 * stopping at the first, and building the normalized configuration.
 *
 * <pre>
 * def p = new Params(configuration, context, ['duration', 'threads'])
 * p.integer('duration', 30, 1, context.maxDurationSeconds)
 * p.workers('threads', 1)
 * return p.done()   // throws BenchmarkValidationException listing all problems
 * </pre>
 */
class Params {
    /** Parameters the controller adds when a run names a target agent. */
    static final Set<String> TARGET_KEYS = ['target_agent', 'target_host', 'target_services'] as Set

    final Map<String, Object> input
    final BenchmarkContext context
    final Map<String, Object> out = new LinkedHashMap<>()
    final List<String> problems = []

    Params(Map<String, Object> input, BenchmarkContext context, Collection<String> allowed, boolean acceptsTarget = false) {
        this.input = input ?: [:]
        this.context = context
        Set<String> ok = (allowed as Set) + (acceptsTarget ? TARGET_KEYS : [] as Set)
        (this.input.keySet() - ok).each { problems << "unknown parameter '${it}' (allowed: ${ok.join(', ')})".toString() }
        if (acceptsTarget) TARGET_KEYS.each { k -> if (this.input.containsKey(k)) out[k] = this.input[k] }
    }

    boolean has(String key) { input[key] != null }

    Object raw(String key) { input[key] }

    Integer integer(String key, Integer dflt, int min, int max) {
        def v = has(key) ? input[key] : dflt
        Integer i = asInt(v)
        if (v == null && dflt == null) return null
        if (i == null || i < min || i > max) {
            problems << "${key} must be an integer between ${min} and ${max}, got '${v}'".toString()
            return null
        }
        out[key] = i
        i
    }

    BigDecimal decimal(String key, BigDecimal dflt, BigDecimal min, BigDecimal max) {
        def v = has(key) ? input[key] : dflt
        BigDecimal d = null
        try { d = v == null ? null : new BigDecimal(v.toString()) } catch (NumberFormatException ignored) { }
        if (d == null || d < min || d > max) {
            problems << "${key} must be a number between ${min} and ${max}, got '${v}'".toString()
            return null
        }
        out[key] = d
        d
    }

    String choice(String key, String dflt, List<String> options) {
        def v = has(key) ? input[key].toString() : dflt
        if (!(v in options)) {
            problems << "${key} must be one of ${options.join(', ')}, got '${v}'".toString()
            return null
        }
        out[key] = v
        v
    }

    Boolean bool(String key, boolean dflt) {
        def v = has(key) ? input[key] : dflt
        Boolean b = v instanceof Boolean ? v : (v.toString() in ['true', 'false'] ? v.toString().toBoolean() : null)
        if (b == null) {
            problems << "${key} must be true or false, got '${v}'".toString()
            return null
        }
        out[key] = b
        b
    }

    String matching(String key, String dflt, String regex, String description) {
        def v = has(key) ? input[key] : dflt
        if (v == null) return null
        if (!(v instanceof String) || !(v ==~ regex)) {
            problems << "${key} must be ${description}, got '${v}'".toString()
            return null
        }
        out[key] = v
        v
    }

    /** A size like 4k, 1M, 2G (binary units). Returns bytes. */
    Long size(String key, String dflt, long minBytes, long maxBytes) {
        def v = has(key) ? input[key].toString() : dflt
        Long bytes = Sizes.parse(v)
        if (bytes == null || bytes < minBytes || bytes > maxBytes) {
            problems << "${key} must be a size between ${Sizes.format(minBytes)} and ${Sizes.format(maxBytes)} (e.g. 4k, 1M, 1G), got '${v}'".toString()
            return null
        }
        out[key] = v
        bytes
    }

    /** "all" (every available core) or an integer up to cores x maxWorkersPerCore. Returns the resolved count. */
    Integer workers(String key, Object dflt) {
        def v = has(key) ? input[key] : dflt
        int max = context.availableCores * context.maxWorkersPerCore
        if (v == 'all') {
            out[key] = 'all'
            return context.availableCores
        }
        Integer i = asInt(v)
        if (i == null || i < 1 || i > max) {
            problems << "${key} must be 'all' or an integer between 1 and ${max}, got '${v}'".toString()
            return null
        }
        out[key] = i
        i
    }

    /** host parameter, or the host the controller resolved from target_agent. */
    String host() {
        def v = input.host ?: input.target_host
        if (!v) {
            problems << (input.target_agent ? "target_agent '${input.target_agent}' was not resolved to an address (run it through the controller)".toString()
                                            : 'host (or target_agent) is required')
            return null
        }
        if (!(v instanceof String) || !(v ==~ /[A-Za-z0-9][A-Za-z0-9.:\-]{0,252}/)) {
            problems << "host must be a hostname or IP address, got '${v}'".toString()
            return null
        }
        if (input.host) out.host = v
        v
    }

    void tool(String executable, String installHint) {
        if (!context.processRunner.which(executable)) {
            problems << "${executable} not found on PATH (install it with: ${installHint})".toString()
        }
    }

    void problem(String message) { problems << message }

    Map<String, Object> done() {
        if (problems) throw new BenchmarkValidationException(problems)
        out
    }

    static Integer asInt(Object v) {
        if (v instanceof Integer || v instanceof Long || v instanceof Short) return v as Integer
        if (v instanceof String && v.isInteger()) return v as Integer
        if (v instanceof BigDecimal) {
            try { return v.intValueExact() } catch (ArithmeticException ignored) { return null }
        }
        null
    }
}
