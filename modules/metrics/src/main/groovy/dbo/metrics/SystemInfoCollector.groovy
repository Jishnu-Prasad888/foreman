package dbo.metrics

/**
 * Collects the machine description recorded with every result (§5.2, §11.4):
 * enough to tell later whether two runs are comparable.
 */
class SystemInfoCollector {
    /** ARM "CPU part" ids for cores found on Raspberry Pi boards. */
    static final Map<String, String> ARM_PARTS = [
        '0xd03': 'ARM Cortex-A53',
        '0xd04': 'ARM Cortex-A35',
        '0xd05': 'ARM Cortex-A55',
        '0xd07': 'ARM Cortex-A57',
        '0xd08': 'ARM Cortex-A72',
        '0xd0b': 'ARM Cortex-A76',
        '0xd0c': 'ARM Neoverse-N1',
    ].asImmutable()

    final SystemFiles files
    final SystemProbe probe

    SystemInfoCollector(SystemFiles files = new SystemFiles()) {
        this.files = files
        this.probe = new SystemProbe(files)
    }

    Map<String, Object> collect() {
        Map<String, Object> info = [
            hostname         : hostname(),
            os               : System.getProperty('os.name'),
            os_release       : osRelease(),
            kernel           : files.readTrimmed('/proc/sys/kernel/osrelease') ?: System.getProperty('os.version'),
            architecture     : architecture(),
            hardware_model   : hardwareModel(),
            cpu_model        : cpuModel(),
            cpu_cores        : Runtime.runtime.availableProcessors(),
            cpu_governor     : probe.cpuGovernor(),
            memory           : probe.memoryMb(),
            load_average     : probe.loadAverage(),
            cpu_temperature_c: probe.cpuTemperatureC(),
            cpu_frequency_mhz: probe.averageFrequencyMhz(),
            java_version     : System.getProperty('java.version'),
            network_interfaces: networkInterfaces(),
        ]
        info.findAll { k, v -> v != null && v != [:] }
    }

    /** Non-loopback interfaces that are up, with link speed and duplex where the driver reports them. */
    List<Map<String, Object>> networkInterfaces() {
        files.list('/sys/class/net', '*').collect { it.fileName.toString() }.findAll { it != 'lo' }.collect { String dev ->
            String base = "/sys/class/net/${dev}"
            String state = files.readTrimmed("${base}/operstate")
            if (state != 'up') return null
            Map<String, Object> m = [name: dev, operstate: state]
            String speed = files.readTrimmed("${base}/speed")
            if (speed?.isInteger() && (speed as int) > 0) m.speed_mbps = speed as int
            String duplex = files.readTrimmed("${base}/duplex")
            if (duplex && duplex != 'unknown') m.duplex = duplex
            String mtu = files.readTrimmed("${base}/mtu")
            if (mtu?.isInteger()) m.mtu = mtu as int
            m.type = java.nio.file.Files.isDirectory(files.resolve("${base}/wireless")) ? 'wireless' :
                (java.nio.file.Files.exists(files.resolve("${base}/device")) ? 'physical' : 'virtual')
            m
        }.findAll { it != null }
    }

    String hostname() {
        files.readTrimmed('/proc/sys/kernel/hostname') ?: InetAddress.localHost.hostName
    }

    /** Kernel-reported machine name (aarch64, x86_64); the JVM's os.arch says "amd64". */
    String architecture() {
        String a = System.getProperty('os.arch')
        [amd64: 'x86_64', arm64: 'aarch64'].get(a, a)
    }

    String osRelease() {
        String text = files.read('/etc/os-release')
        def m = text =~ /(?m)^PRETTY_NAME="?([^"\n]*)"?/
        m.find() ? m.group(1) : null
    }

    String hardwareModel() {
        files.readTrimmed('/proc/device-tree/model') ?:
            files.readTrimmed('/sys/devices/virtual/dmi/id/product_name')
    }

    String cpuModel() {
        String text = files.read('/proc/cpuinfo')
        if (!text) return null
        def model = text =~ /(?m)^model name\s*:\s*(.+)$/
        if (model.find()) return model.group(1).trim()
        def part = text =~ /(?m)^CPU part\s*:\s*(0x[0-9a-fA-F]+)/
        if (part.find()) return ARM_PARTS.get(part.group(1).toLowerCase(), "ARM part ${part.group(1)}" as String)
        null
    }
}
