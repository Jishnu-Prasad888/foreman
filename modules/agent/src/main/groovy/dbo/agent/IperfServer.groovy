package dbo.agent

import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/**
 * An iperf3 server the agent keeps running so other agents can measure
 * throughput to this machine (opt-in: `dbo agent --iperf-server`). It is the
 * one listening port an agent may open, and only for the benchmark tool.
 * Restarted on the next heartbeat if it exits.
 */
class IperfServer {
    private static final Logger log = Logger.getLogger(IperfServer.name)

    final int port
    final String bindAddress
    final String executable
    private Process process
    private long lastStartNanos
    private boolean warnedMissing

    IperfServer(int port = 5201, String bindAddress = null, String executable = 'iperf3') {
        this.port = port
        this.bindAddress = bindAddress
        this.executable = executable
    }

    synchronized boolean isRunning() { process?.alive ?: false }

    /** Starts the server if it is not running; at most one attempt every 10 seconds. */
    synchronized void ensureRunning() {
        if (running) return
        if (lastStartNanos && System.nanoTime() - lastStartNanos < 10_000_000_000L) return
        lastStartNanos = System.nanoTime()
        List<String> cmd = [executable, '-s', '-p', port.toString()] + (bindAddress ? ['-B', bindAddress] : [])
        try {
            process = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            if (process.waitFor(300, TimeUnit.MILLISECONDS)) {
                log.warning("iperf3 server on port ${port} exited immediately (code ${process.exitValue()}); port in use?")
            } else {
                log.info("iperf3 server listening on ${bindAddress ?: '*'}:${port}")
            }
        } catch (IOException e) {
            if (!warnedMissing) log.warning("cannot start iperf3 server: ${e.message}")
            warnedMissing = true
            process = null
        }
    }

    synchronized void stop() {
        if (!process) return
        process.destroy()
        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly()
        process = null
    }

    Map<String, Object> describe() {
        [port: port, running: running]
    }
}
