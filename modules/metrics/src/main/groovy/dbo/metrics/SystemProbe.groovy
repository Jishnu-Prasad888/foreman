package dbo.metrics

/**
 * Point-in-time readings of CPU counters, temperature and frequency.
 * Every reading may be null: sensors differ across boards and VMs.
 */
class SystemProbe {
    final SystemFiles files

    SystemProbe(SystemFiles files = new SystemFiles()) {
        this.files = files
    }

    CpuTimes cpuTimes() {
        CpuTimes.parseProcStat(files.read('/proc/stat'))
    }

    /**
     * CPU temperature in °C. Prefers a thermal zone whose type names the CPU/SoC
     * (e.g. "cpu-thermal" on Raspberry Pi, "x86_pkg_temp" on Intel), else zone 0.
     */
    Double cpuTemperatureC() {
        List zones = files.list('/sys/class/thermal', 'thermal_zone*')
        if (!zones) return null
        def preferred = zones.find { z ->
            String type = files.readTrimmed("/sys/class/thermal/${z.fileName}/type")?.toLowerCase()
            type && (type.contains('cpu') || type.contains('soc') || type.contains('x86_pkg') || type.contains('k10temp'))
        } ?: zones.first()
        String milli = files.readTrimmed("/sys/class/thermal/${preferred.fileName}/temp")
        milli?.isNumber() ? (milli as double) / 1000d : null
    }

    /** Mean current frequency across CPUs in MHz. */
    Double averageFrequencyMhz() {
        List<Double> khz = cpuDirs().collect { cpu ->
            String v = files.readTrimmed("/sys/devices/system/cpu/${cpu.fileName}/cpufreq/scaling_cur_freq")
            v?.isNumber() ? v as double : null
        }.findAll { it != null }
        khz ? (khz.sum() as double) / khz.size() / 1000d : null
    }

    String cpuGovernor() {
        files.readTrimmed('/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor')
    }

    Map<String, Double> loadAverage() {
        List<String> f = files.readTrimmed('/proc/loadavg')?.split(/\s+/)?.toList()
        f && f.size() >= 3 ? [load_1m: f[0] as double, load_5m: f[1] as double, load_15m: f[2] as double] : [:]
    }

    /** Memory figures from /proc/meminfo, in MB. */
    Map<String, Long> memoryMb() {
        Map<String, Long> kb = [:]
        files.read('/proc/meminfo')?.eachLine { String line ->
            def m = line =~ /^(\w+):\s+(\d+)\s*kB/
            if (m.find()) kb[m.group(1)] = m.group(2) as long
        }
        Map<String, Long> out = [:]
        if (kb.MemTotal != null) out.total_mb = kb.MemTotal.intdiv(1024) as long
        if (kb.MemAvailable != null) out.available_mb = kb.MemAvailable.intdiv(1024) as long
        out
    }

    private List cpuDirs() {
        files.list('/sys/devices/system/cpu', 'cpu*').findAll { it.fileName.toString() ==~ /cpu\d+/ }
    }
}
