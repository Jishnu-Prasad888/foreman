package dbo.benchmark

/** Binary size strings: 512, 4k, 4K, 1M, 1MiB, 2G, 1T. */
final class Sizes {
    private static final Map<String, Long> UNITS = ['': 1L, k: 1L << 10, m: 1L << 20, g: 1L << 30, t: 1L << 40]

    private Sizes() {}

    static Long parse(String s) {
        def m = s?.trim() =~ /^(\d+)\s*([kKmMgGtT]?)(?:i?[bB])?$/
        if (!m.matches()) return null
        try {
            Math.multiplyExact(m.group(1) as long, UNITS[m.group(2).toLowerCase()])
        } catch (ArithmeticException ignored) {
            null
        }
    }

    static String format(long bytes) {
        for (def u : [['T', 1L << 40], ['G', 1L << 30], ['M', 1L << 20], ['k', 1L << 10]]) {
            if (bytes >= (u[1] as long) && bytes % (u[1] as long) == 0) return "${bytes.intdiv(u[1] as long)}${u[0]}"
        }
        "${bytes}"
    }
}
