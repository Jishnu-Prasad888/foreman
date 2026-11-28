package dbo.adapters.cpu

import dbo.common.Measurement

/**
 * Parses the "--metrics-brief" table stress-ng prints on exit. The log level
 * tag changed from "info:" to "metrc:" around 0.15, and the table moved
 * relative to the "successful run" line, so both layouts are accepted.
 */
class StressNgMetricsParser {
    private static final String SOURCE = 'stress-ng'
    private static final String PREFIX = /^stress-ng:\s*\w+:\s*\[\d+\]\s+/
    private static final String NUM = /(\d+(?:\.\d+)?)/
    private static final def ROW = ~(PREFIX + /([a-z][\w-]*)\s+/ + "${NUM}\\s+" * 5 + NUM + /\s*$/)

    static class Parsed {
        String stressor
        List<Measurement> measurements = []
        List<String> warnings = []
    }

    /** Metrics for the named stressor, or null if no metrics row was found. */
    static Parsed parse(String output, String stressor = 'cpu') {
        if (!output) return null
        boolean inTable = false
        Parsed parsed = null
        for (String line : output.readLines()) {
            if (line.contains('bogo ops') && line.contains('real time')) {
                inTable = true
                continue
            }
            if (!inTable) continue
            def m = ROW.matcher(line)
            if (m.matches() && m.group(1) == stressor) {
                parsed = new Parsed(stressor: stressor)
                parsed.measurements = [
                    new Measurement('bogo_ops', m.group(2) as double, 'ops', SOURCE),
                    new Measurement('tool_real_time_seconds', m.group(3) as double, 's', SOURCE),
                    new Measurement('tool_user_time_seconds', m.group(4) as double, 's', SOURCE),
                    new Measurement('tool_system_time_seconds', m.group(5) as double, 's', SOURCE),
                    new Measurement('bogo_ops_per_second_real_time', m.group(6) as double, 'ops/s', SOURCE),
                    new Measurement('bogo_ops_per_second_cpu_time', m.group(7) as double, 'ops/s', SOURCE),
                ]
                break
            }
        }
        if (parsed) {
            def untrusted = output =~ /metrics untrustworthy:\s*(\d+)/
            if (untrusted.find() && (untrusted.group(1) as int) > 0) {
                parsed.warnings << "stress-ng reported ${untrusted.group(1)} untrustworthy metric(s)".toString()
            }
        }
        parsed
    }

    /** "stress-ng, version 0.17.06 (gcc 13.2, ...)" -> "0.17.06". */
    static String parseVersion(String versionOutput) {
        def m = versionOutput =~ /version\s+(\d+(?:\.\d+)+)/
        m.find() ? m.group(1) : null
    }
}
