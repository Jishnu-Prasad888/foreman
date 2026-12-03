package dbo.metrics

import spock.lang.Specification
import spock.lang.TempDir

import java.nio.file.Files
import java.nio.file.Path

class SystemProbeSpec extends Specification {

    @TempDir
    Path root

    private void write(String path, String content) {
        Path p = root.resolve(path.replaceFirst('^/', ''))
        Files.createDirectories(p.parent)
        Files.writeString(p, content)
    }

    def "computes utilization from two /proc/stat samples"() {
        given:
        def a = CpuTimes.parseProcStat('cpu  100 0 100 800 0 0 0 0 0 0\ncpu0 1 2 3 4\n')
        def b = CpuTimes.parseProcStat('cpu  250 0 150 900 0 0 0 0 0 0\n')

        expect:
        a.total == 1000
        a.idle == 800
        Math.abs(b.utilizationSince(a) - 66.6667d) < 0.001
        a.utilizationSince(a) == null
    }

    def "reads Raspberry Pi style sensors"() {
        given:
        write('/sys/class/thermal/thermal_zone0/type', 'cpu-thermal\n')
        write('/sys/class/thermal/thermal_zone0/temp', '61350\n')
        write('/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq', '2400000\n')
        write('/sys/devices/system/cpu/cpu1/cpufreq/scaling_cur_freq', '1800000\n')
        write('/sys/devices/system/cpu/cpu0/cpufreq/scaling_governor', 'ondemand\n')
        write('/proc/loadavg', '0.52 0.40 0.31 1/234 5678\n')
        write('/proc/meminfo', 'MemTotal:        8245760 kB\nMemFree: 1 kB\nMemAvailable:    4122880 kB\n')
        def probe = new SystemProbe(new SystemFiles(root))

        expect:
        probe.cpuTemperatureC() == 61.35d
        probe.averageFrequencyMhz() == 2100d
        probe.cpuGovernor() == 'ondemand'
        probe.loadAverage() == [load_1m: 0.52d, load_5m: 0.40d, load_15m: 0.31d]
        probe.memoryMb() == [total_mb: 8052L, available_mb: 4026L]
    }

    def "prefers the CPU thermal zone over others"() {
        given:
        write('/sys/class/thermal/thermal_zone0/type', 'acpitz')
        write('/sys/class/thermal/thermal_zone0/temp', '27800')
        write('/sys/class/thermal/thermal_zone1/type', 'x86_pkg_temp')
        write('/sys/class/thermal/thermal_zone1/temp', '45000')

        expect:
        new SystemProbe(new SystemFiles(root)).cpuTemperatureC() == 45d
    }

    def "missing sensors yield null rather than failing"() {
        given:
        def probe = new SystemProbe(new SystemFiles(root))

        expect:
        probe.cpuTemperatureC() == null
        probe.averageFrequencyMhz() == null
        probe.cpuTimes() == null
        probe.memoryMb() == [:]
    }

    def "identifies a Raspberry Pi 5 from cpuinfo and device tree"() {
        given:
        write('/proc/cpuinfo', 'processor\t: 0\nBogoMIPS\t: 108.00\nCPU implementer\t: 0x41\nCPU part\t: 0xd0b\n')
        write('/proc/device-tree/model', 'Raspberry Pi 5 Model B Rev 1.0\u0000')
        write('/etc/os-release', 'NAME="Debian"\nPRETTY_NAME="Debian GNU/Linux 12 (bookworm)"\n')
        def info = new SystemInfoCollector(new SystemFiles(root))

        expect:
        info.cpuModel() == 'ARM Cortex-A76'
        info.hardwareModel() == 'Raspberry Pi 5 Model B Rev 1.0'
        info.osRelease() == 'Debian GNU/Linux 12 (bookworm)'
    }

    def "x86 cpuinfo uses model name"() {
        given:
        write('/proc/cpuinfo', 'processor\t: 0\nmodel name\t: AMD Ryzen 7 5800X 8-Core Processor\n')

        expect:
        new SystemInfoCollector(new SystemFiles(root)).cpuModel() == 'AMD Ryzen 7 5800X 8-Core Processor'
    }

    def "summarizes a sample series"() {
        given:
        def samples = [
            [cpu_utilization_percent: 90d, cpu_temperature_c: 50d, cpu_frequency_mhz: 2400d],
            [cpu_utilization_percent: 100d, cpu_temperature_c: 60d, cpu_frequency_mhz: 1800d],
            [cpu_utilization_percent: null, cpu_temperature_c: null, cpu_frequency_mhz: null],
        ]

        when:
        def m = MetricsSampler.summarize(samples).collectEntries { [it.name, it.value] }

        then:
        m == [cpu_utilization_percent_avg: 95d,
              cpu_temperature_c_avg: 55d, cpu_temperature_c_max: 60d,
              cpu_frequency_mhz_avg: 2100d, cpu_frequency_mhz_min: 1800d]
    }

    def "sampler collects samples from a live probe"() {
        given:
        def sampler = new MetricsSampler(new SystemProbe(), 50)

        when:
        sampler.start()
        Thread.sleep(300)
        def samples = sampler.stop()

        then:
        samples.size() >= 2
        samples.every { it.t_ms instanceof Long }
    }

    def "lists up, non-loopback interfaces with link details"() {
        given:
        write('/sys/class/net/lo/operstate', 'unknown')
        write('/sys/class/net/eth0/operstate', 'up')
        write('/sys/class/net/eth0/speed', '1000')
        write('/sys/class/net/eth0/duplex', 'full')
        write('/sys/class/net/eth0/mtu', '1500')
        write('/sys/class/net/eth0/device/uevent', '')
        write('/sys/class/net/wlan0/operstate', 'up')
        write('/sys/class/net/wlan0/speed', '-1')
        write('/sys/class/net/wlan0/wireless/x', '')
        write('/sys/class/net/eth1/operstate', 'down')

        expect:
        new SystemInfoCollector(new SystemFiles(root)).networkInterfaces() == [
            [name: 'eth0', operstate: 'up', speed_mbps: 1000, duplex: 'full', mtu: 1500, type: 'physical'],
            [name: 'wlan0', operstate: 'up', type: 'wireless']]
    }
}
