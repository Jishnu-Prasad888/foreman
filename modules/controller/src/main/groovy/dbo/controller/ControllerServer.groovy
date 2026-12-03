package dbo.controller

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dbo.common.Json
import dbo.common.Version

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.util.logging.Logger
import java.util.regex.Matcher

/**
 * HTTP/JSON front end for {@link ControllerState}, on the JDK's built-in server.
 * Every request needs {@code Authorization: Bearer <token>} unless the server
 * was started without a token (local development only).
 */
class ControllerServer {
    private static final Logger log = Logger.getLogger(ControllerServer.name)
    static final int MAX_BODY_BYTES = 16 * 1024 * 1024

    final ControllerState state
    private final byte[] token
    private final HttpServer server
    private final ExecutorService executor = Executors.newFixedThreadPool(8)
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor { r ->
        def t = new Thread(r, 'dbo-controller-tick'); t.daemon = true; t
    }
    private final List<Route> routes = []

    private static class Route {
        String method
        java.util.regex.Pattern pattern
        Closure<Object> handler
    }

    ControllerServer(ControllerState state, InetSocketAddress address, String token) {
        this.state = state
        this.token = token ? token.getBytes(StandardCharsets.UTF_8) : null
        this.server = HttpServer.create(address, 0)
        server.executor = executor
        server.createContext('/') { HttpExchange ex -> handle(ex) }
        defineRoutes()
    }

    int getPort() { server.address.port }

    ControllerServer start() {
        server.start()
        ticker.scheduleWithFixedDelay({
            try { state.tick() } catch (Exception e) { log.log(Level.WARNING, 'scheduler tick failed', e) }
        } as Runnable, 100, 100, TimeUnit.MILLISECONDS)
        log.info("controller listening on ${server.address}")
        this
    }

    void stop() {
        ticker.shutdownNow()
        server.stop(0)
        executor.shutdownNow()
    }

    private void defineRoutes() {
        route('GET', '/api/health') { m, body -> [status: 'ok', version: Version.DBO, protocol: Version.PROTOCOL] }

        route('POST', '/api/agent/register') { m, body, HttpExchange ex -> state.register(body, ex.remoteAddress?.address?.hostAddress) }
        route('POST', '/api/agent/heartbeat') { m, body -> state.heartbeat(body) }
        route('POST', '/api/agent/status') { m, body -> state.reportStatus(body) }
        route('POST', '/api/agent/result') { m, body -> state.acceptResult(body) }

        route('GET', '/api/agents') { m, body -> [agents: state.listAgents()] }
        route('GET', '/api/agents/([^/]+)/telemetry') { Matcher m, q -> state.agentTelemetry(m.group(1), q.since) }
        route('POST', '/api/runs') { m, body -> state.submitRun(body) }
        route('GET', '/api/runs') { m, q -> [runs: state.listRuns(q.agent, q.benchmark, q.experiment, limit(q))] }
        route('GET', '/api/runs/([^/]+)') { Matcher m, body -> state.getRun(m.group(1)) }
        route('POST', '/api/runs/([^/]+)/cancel') { Matcher m, body -> state.cancelRun(m.group(1)) }

        route('POST', '/api/experiments') { m, body -> state.createExperiment(body) }
        route('GET', '/api/experiments') { m, q -> [experiments: state.listExperiments(limit(q))] }
        route('GET', '/api/experiments/([^/]+)') { Matcher m, body -> state.getExperiment(m.group(1)) }
        route('POST', '/api/experiments/([^/]+)/cancel') { Matcher m, body -> state.cancelExperiment(m.group(1)) }
        route('GET', '/api/experiments/([^/]+)/report') { Matcher m, body -> state.experimentReport(m.group(1)) }

        // History (§11): one metric over time, recorded metric names, devices compared across all runs.
        route('GET', '/api/history') { m, q -> state.metricHistory(q.benchmark, q.metric, q.agent, limit(q)) }
        route('GET', '/api/metrics') { m, q -> [metrics: state.metricNames(q.benchmark, q.agent)] }
        route('GET', '/api/compare') { m, q ->
            state.compareAgents(q.benchmark, (q.agents ?: '').split(',')*.trim().findAll() as List<String>, limit(q, 500))
        }
    }

    /** ?limit=n, 1..10000. */
    private static int limit(Map q, int dflt = 200) {
        String v = q.limit
        if (v == null) return dflt
        if (!v.isInteger() || (v as int) < 1 || (v as int) > 10000) throw new ApiException(400, 'limit must be an integer between 1 and 10000')
        v as int
    }

    /** Query string -> map; the first value wins for repeated keys. */
    static Map<String, String> query(String raw) {
        Map<String, String> out = [:]
        (raw ?: '').split('&').findAll().each { String pair ->
            int eq = pair.indexOf('=')
            String k = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8)
            String v = eq < 0 ? '' : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8)
            out.putIfAbsent(k, v)
        }
        out
    }

    private void route(String method, String regex, Closure<Object> handler) {
        routes << new Route(method: method, pattern: ~regex, handler: handler)
    }

    private void handle(HttpExchange ex) {
        String rawPath = ex.requestURI.path
        if (!rawPath.startsWith('/api/') && rawPath != '/api') {
            serveStatic(ex, rawPath)
            return
        }
        int status = 200
        Object payload
        try {
            if (!authorized(ex)) throw new ApiException(401, 'missing or invalid bearer token')
            String path = ex.requestURI.path.replaceFirst('/+$', '')
            List<Route> forPath = routes.findAll { it.pattern.matcher(path).matches() }
            if (!forPath) throw new ApiException(404, "no such endpoint: ${path}")
            Route route = forPath.find { it.method == ex.requestMethod }
            if (!route) throw new ApiException(405, "method ${ex.requestMethod} not allowed on ${path}")
            Matcher matched = route.pattern.matcher(path)
            matched.matches()

            // GET handlers receive the query parameters in place of a body.
            Map body = ex.requestMethod == 'GET' ? query(ex.requestURI.rawQuery) : [:]
            if (ex.requestMethod == 'POST') {
                byte[] bytes = ex.requestBody.readNBytes(MAX_BODY_BYTES + 1)
                if (bytes.length > MAX_BODY_BYTES) throw new ApiException(413, 'request body too large')
                if (bytes.length) {
                    def parsed
                    try { parsed = Json.parse(new String(bytes, StandardCharsets.UTF_8)) }
                    catch (Exception e) { throw new ApiException(400, 'request body is not valid JSON') }
                    if (!(parsed instanceof Map)) throw new ApiException(400, 'request body must be a JSON object')
                    body = parsed as Map
                }
            }
            payload = route.handler.maximumNumberOfParameters == 3 ? route.handler.call(matched, body, ex) : route.handler.call(matched, body)
        } catch (ApiException e) {
            status = e.status
            payload = [error: e.message]
        } catch (Exception e) {
            log.log(Level.WARNING, "error handling ${ex.requestMethod} ${ex.requestURI}", e)
            status = 500
            payload = [error: 'internal error']
        }
        byte[] out = Json.write(payload, false).getBytes(StandardCharsets.UTF_8)
        ex.responseHeaders.set('Content-Type', 'application/json')
        ex.sendResponseHeaders(status, out.length)
        ex.responseBody.withStream { it.write(out) }
    }

    // ---- dashboard -------------------------------------------------------------

    /** Built dashboard files, packaged on the classpath by the build when present. */
    static final String DASHBOARD_RESOURCES = 'dbo-dashboard'
    static final Map<String, String> CONTENT_TYPES = [
        html: 'text/html; charset=utf-8', js: 'text/javascript; charset=utf-8', css: 'text/css; charset=utf-8',
        svg: 'image/svg+xml', png: 'image/png', ico: 'image/x-icon', json: 'application/json', woff2: 'font/woff2', txt: 'text/plain']

    /**
     * Serves the dashboard without authentication: the files hold no data,
     * and every API call they make carries the token the user enters. Unknown
     * paths without an extension get index.html (client-side routes).
     */
    private void serveStatic(HttpExchange ex, String path) {
        try {
            if (!(ex.requestMethod in ['GET', 'HEAD'])) { sendText(ex, 405, 'method not allowed'); return }
            String rel = path.replaceFirst('^/+', '')
            if (rel.split('/').any { it == '..' || it.startsWith('.') && it.length() > 0 } || rel.contains('\\')) {
                sendText(ex, 404, 'not found'); return
            }
            byte[] body = resource(rel ?: 'index.html')
            String file = rel ?: 'index.html'
            if (body == null && !(rel ==~ /.*\.[A-Za-z0-9]+$/)) {
                body = resource('index.html')
                file = 'index.html'
            }
            if (body == null) {
                sendText(ex, 404, resource('index.html') == null ?
                    'dashboard not built: run `npm ci && npm run build` in dashboard/, then rebuild' : 'not found')
                return
            }
            String ext = file.contains('.') ? file.substring(file.lastIndexOf('.') + 1) : ''
            ex.responseHeaders.set('Content-Type', CONTENT_TYPES[ext] ?: 'application/octet-stream')
            // Hashed asset names never change content; index.html must be revalidated.
            ex.responseHeaders.set('Cache-Control', file.startsWith('assets/') ? 'public, max-age=31536000, immutable' : 'no-cache')
            ex.responseHeaders.set('X-Content-Type-Options', 'nosniff')
            ex.responseHeaders.set('Referrer-Policy', 'no-referrer')
            ex.responseHeaders.set('Content-Security-Policy',
                "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'")
            if (ex.requestMethod == 'HEAD') {
                ex.sendResponseHeaders(200, -1)
                ex.close()
            } else {
                ex.sendResponseHeaders(200, body.length)
                ex.responseBody.withStream { it.write(body) }
            }
        } catch (Exception e) {
            log.log(Level.WARNING, "error serving ${path}", e)
            try { sendText(ex, 500, 'internal error') } catch (Exception ignored) { }
        }
    }

    private static byte[] resource(String rel) {
        InputStream s = ControllerServer.classLoader.getResourceAsStream("${DASHBOARD_RESOURCES}/${rel}")
        s?.withStream { it.readAllBytes() }
    }

    private static void sendText(HttpExchange ex, int status, String text) {
        byte[] b = text.getBytes(StandardCharsets.UTF_8)
        ex.responseHeaders.set('Content-Type', 'text/plain; charset=utf-8')
        ex.sendResponseHeaders(status, b.length)
        ex.responseBody.withStream { it.write(b) }
    }

    private boolean authorized(HttpExchange ex) {
        if (token == null) return true
        String header = ex.requestHeaders.getFirst('Authorization')
        if (!header?.startsWith('Bearer ')) return false
        MessageDigest.isEqual(header.substring(7).getBytes(StandardCharsets.UTF_8), token)
    }
}
