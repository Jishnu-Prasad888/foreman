package dbo.common.http

import dbo.common.Json

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Minimal JSON-over-HTTP client shared by the agent and the remote CLI. */
class JsonHttpClient {
    final URI base
    private final String token
    private final Duration requestTimeout
    private final HttpClient http

    JsonHttpClient(String baseUrl, String token, Duration requestTimeout = Duration.ofSeconds(15)) {
        this.base = URI.create(baseUrl.endsWith('/') ? baseUrl : baseUrl + '/')
        if (!(base.scheme in ['http', 'https'])) throw new IllegalArgumentException("controller URL must be http(s): ${baseUrl}")
        this.token = token
        this.requestTimeout = requestTimeout
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    }

    static class Response {
        int status
        Object body

        boolean isOk() { status >= 200 && status < 300 }

        String getError() { body instanceof Map ? body.error : null }
    }

    Response get(String path) {
        send(request(path).GET())
    }

    Response post(String path, Object payload) {
        send(request(path)
            .header('Content-Type', 'application/json')
            .POST(HttpRequest.BodyPublishers.ofString(Json.write(payload, false))))
    }

    private HttpRequest.Builder request(String path) {
        def b = HttpRequest.newBuilder(base.resolve(path.replaceFirst('^/', ''))).timeout(requestTimeout)
        if (token) b.header('Authorization', "Bearer ${token}")
        b
    }

    /** @throws IOException on connection failure; HTTP error statuses are returned, not thrown. */
    private Response send(HttpRequest.Builder b) {
        HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString())
        Object body = null
        if (r.body()) {
            try { body = Json.parse(r.body()) } catch (Exception ignored) { body = [error: r.body()] }
        }
        new Response(status: r.statusCode(), body: body)
    }
}
