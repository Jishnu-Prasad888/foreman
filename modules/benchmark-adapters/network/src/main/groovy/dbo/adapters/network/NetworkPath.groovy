package dbo.adapters.network

import dbo.benchmark.BenchmarkContext
import dbo.metrics.SystemFiles

import java.nio.file.Files
import java.time.Duration

/**
 * Describes the local end of the path to a host (§6.4): the route the kernel
 * picks, and the outgoing interface's type, link speed, duplex and error
 * counters. A result between two machines measures their path, not just an
 * interface, so this is recorded with every network result.
 */
class NetworkPath {
    static final List<String> COUNTERS = ['rx_errors', 'tx_errors', 'rx_dropped', 'tx_dropped', 'rx_bytes', 'tx_bytes']

    final SystemFiles files

    NetworkPath(SystemFiles files = new SystemFiles()) {
        this.files = files
    }

    /** "ip -o route get" output -> [dev:, src:, via:]. */
    static Map<String, String> parseRoute(String output) {
        Map<String, String> r = [:]
        ['dev', 'src', 'via'].each { key ->
            def m = output =~ /\b${key}\s+(\S+)/
            if (m.find()) r[key] = m.group(1)
        }
        r
    }

    Map<String, Object> route(String host, BenchmarkContext ctx) {
        if (!ctx.processRunner.which('ip')) return [:]
        try {
            parseRoute(ctx.processRunner.run(['ip', '-o', 'route', 'get', host], Duration.ofSeconds(5), ctx.cancellation).output)
        } catch (Exception ignored) {
            [:]
        }
    }

    Map<String, Object> interfaceInfo(String dev) {
        if (!dev || !(dev ==~ /[A-Za-z0-9._@-]{1,32}/)) return [:]
        String base = "/sys/class/net/${dev}"
        def read = { String f -> files.readTrimmed("${base}/${f}") }
        Map<String, Object> info = [name: dev, operstate: read('operstate'), mtu: read('mtu')?.toInteger()]
        String speed = read('speed')
        if (speed?.isInteger() && (speed as int) > 0) info.speed_mbps = speed as int
        String duplex = read('duplex')
        if (duplex && duplex != 'unknown') info.duplex = duplex
        info.type = Files.isDirectory(files.resolve("${base}/wireless")) ? 'wireless' :
            dev == 'lo' ? 'loopback' : (Files.exists(files.resolve("${base}/device")) ? 'physical' : 'virtual')
        info.counters = counters(dev)
        info.findAll { k, v -> v != null }
    }

    Map<String, Long> counters(String dev) {
        COUNTERS.collectEntries { c ->
            String v = files.readTrimmed("/sys/class/net/${dev}/statistics/${c}")
            v?.isLong() ? [(c): v as long] : [:]
        }
    }

    static Map<String, Long> delta(Map<String, Long> before, Map<String, Long> after) {
        after.findAll { k, v -> before[k] != null }.collectEntries { k, v -> [(k): v - before[k]] }
    }
}
