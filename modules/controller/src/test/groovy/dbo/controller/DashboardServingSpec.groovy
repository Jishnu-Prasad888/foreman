package dbo.controller

import spock.lang.Shared
import spock.lang.Specification

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock

class DashboardServingSpec extends Specification {

    @Shared ControllerState state = new ControllerState(Clock.systemUTC(), 1000)
    @Shared ControllerServer server
    @Shared HttpClient http = HttpClient.newHttpClient()

    def setupSpec() {
        server = new ControllerServer(state, new InetSocketAddress('127.0.0.1', 0), 'secret').start()
    }

    def cleanupSpec() {
        server.stop()
    }

    HttpResponse<String> get(String path, String token = null) {
        def b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.port}${path}"))
        if (token) b.header('Authorization', "Bearer ${token}")
        http.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    def "serves the dashboard without a token, with security headers"() {
        when:
        def r = get(path)

        then:
        r.statusCode() == 200
        r.headers().firstValue('Content-Type').get().startsWith(type)
        r.headers().firstValue('Content-Security-Policy').get().contains("default-src 'self'")
        r.headers().firstValue('X-Content-Type-Options').get() == 'nosniff'
        r.headers().firstValue('Cache-Control').get() == cache

        where:
        path                      | type              | cache
        '/'                       | 'text/html'       | 'no-cache'
        '/experiments/exp-1'      | 'text/html'       | 'no-cache'
        '/assets/test-asset.js'   | 'text/javascript' | 'public, max-age=31536000, immutable'
    }

    def "refuses traversal, hidden files and missing assets"() {
        expect:
        get(path).statusCode() == 404

        where:
        path << ['/assets/missing.js', '/../build.gradle', '/assets/../../dbo/controller/ControllerServer.class', '/.hidden', '/%2e%2e/x.js']
    }

    def "the API still requires the token"() {
        expect:
        get('/api/agents').statusCode() == 401
        get('/api/agents', 'secret').statusCode() == 200
    }

    def "heartbeats feed the agent's telemetry"() {
        given:
        state.register([agent_id: 'pi', session_id: 's'])
        state.heartbeat([agent_id: 'pi', session_id: 's', status: 'IDLE', cpu_usage: 12.5, cpu_temperature_c: 48.0, cpu_frequency_mhz: 1800, known_runs: []])
        def first = state.agentTelemetry('pi', null).points[0]
        state.heartbeat([agent_id: 'pi', session_id: 's', status: 'BUSY', cpu_usage: 99.0])

        when:
        def all = get('/api/agents/pi/telemetry', 'secret')
        def newer = state.agentTelemetry('pi', first.t as String).points

        then:
        all.statusCode() == 200
        all.body().contains('"cpu_temperature_c":48.0')
        first.cpu_usage == 12.5 && first.status == 'IDLE' && !first.containsKey('known_runs')
        newer*.status == ['BUSY']
        get('/api/agents/ghost/telemetry', 'secret').statusCode() == 404
        get('/api/agents/pi/telemetry?since=yesterday', 'secret').statusCode() == 400
    }
}
