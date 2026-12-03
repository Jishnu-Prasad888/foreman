package dbo.cli

/** `--param key=value` values, typed: integers, decimals and booleans become numbers and booleans. */
final class CliParams {
    private CliParams() {}

    static Map<String, Object> parse(List<String> pairs) {
        Map<String, Object> out = new LinkedHashMap<>()
        (pairs ?: []).each { String pair ->
            int eq = pair.indexOf('=')
            if (eq < 1) throw new IllegalArgumentException("--param expects key=value, got '${pair}'")
            out[pair.substring(0, eq).trim()] = typed(pair.substring(eq + 1).trim())
        }
        out
    }

    static Object typed(String v) {
        if (v ==~ /-?\d{1,9}/) return v as Integer
        if (v ==~ /-?\d+\.\d+/) return new BigDecimal(v)
        if (v in ['true', 'false']) return v.toBoolean()
        v
    }
}
