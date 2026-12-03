package dbo.agent

import java.time.Instant

/**
 * Estimates this machine's clock offset from the controller, NTP-style, from
 * request/response pairs: offset = serverTime - (sent + received) / 2, with
 * uncertainty ±rtt/2. The sample with the smallest round trip among the most
 * recent ones is used, since queuing delay only ever adds error.
 *
 * This lets agents agree on a start instant without relying on NTP, and makes
 * the residual uncertainty explicit instead of assuming perfect clocks (§8.3).
 */
class ClockSync {
    static final int WINDOW = 16

    static class Sample {
        double offsetMs
        double rttMs
        long atNanos
    }

    private final Deque<Sample> samples = new ArrayDeque<>()

    /** @param sent local time just before the request, @param received just after the response */
    synchronized void record(Instant sent, Instant received, Instant serverTime) {
        double s = epochMs(sent), r = epochMs(received), srv = epochMs(serverTime)
        if (r < s) return  // local clock stepped backwards mid-request
        samples.addLast(new Sample(offsetMs: srv - (s + r) / 2d, rttMs: r - s, atNanos: System.nanoTime()))
        while (samples.size() > WINDOW) samples.removeFirst()
    }

    synchronized Sample best() {
        samples ? samples.min { it.rttMs } : null
    }

    /** Controller-clock instant -> local-clock instant. */
    Instant toLocal(Instant controllerTime) {
        Sample b = best()
        b ? plusMs(controllerTime, -b.offsetMs) : controllerTime
    }

    /** Local-clock instant -> controller-clock instant. */
    Instant toController(Instant localTime) {
        Sample b = best()
        b ? plusMs(localTime, b.offsetMs) : localTime
    }

    static double epochMs(Instant i) {
        i.epochSecond * 1000d + i.nano / 1e6d
    }

    static Instant plusMs(Instant i, double ms) {
        i.plusNanos(Math.round(ms * 1e6d))
    }
}
