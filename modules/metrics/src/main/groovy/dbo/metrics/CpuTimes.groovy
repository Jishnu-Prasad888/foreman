package dbo.metrics

import groovy.transform.Immutable

/** Aggregate jiffy counters from the first line of /proc/stat. */
@Immutable
class CpuTimes {
    long idle
    long total

    /** Parse the aggregate "cpu " line; returns null if absent. */
    static CpuTimes parseProcStat(String procStat) {
        String line = procStat?.readLines()?.find { it.startsWith('cpu ') }
        if (!line) return null
        List<Long> f = line.split(/\s+/).drop(1).collect { it as long }
        // user nice system idle iowait irq softirq steal [guest guest_nice]
        // guest time is already included in user/nice, so exclude it from the total.
        long idle = f[3] + (f.size() > 4 ? f[4] : 0L)
        long total = f.take(8).sum() as long
        new CpuTimes(idle, total)
    }

    /** Busy percentage between an earlier sample and this one, or null if no time elapsed. */
    Double utilizationSince(CpuTimes earlier) {
        long dt = total - earlier.total
        if (dt <= 0) return null
        100d * (dt - (idle - earlier.idle)) / dt
    }
}
