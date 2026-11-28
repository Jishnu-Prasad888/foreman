package dbo.cli

import dbo.agent.Agent
import dbo.common.http.JsonHttpClient
import dbo.controller.ControllerServer
import dbo.controller.ControllerState
import dbo.controller.ResultStore
import groovy.cli.picocli.CliBuilder

import java.nio.file.Paths
import java.time.Clock
import java.util.concurrent.CountDownLatch

/** Long-running processes: `dbo controller` and `dbo agent`. */
class ServiceCommands {
    final Main main

    ServiceCommands(Main main) { this.main = main }

    int controller(List<String> args) {
        def cli = new CliBuilder(usage: 'dbo controller [options]', stopAtNonOption: false, writer: new PrintWriter(main.err, true))
        cli.with {
            p longOpt: 'port', args: 1, argName: 'port', 'Listen port (default 8420)'
            b longOpt: 'bind', args: 1, argName: 'addr', 'Bind address (default 0.0.0.0)'
            _ longOpt: 'data-dir', args: 1, argName: 'dir', 'Where results are written (default ./dbo-data)'
            _ longOpt: 'heartbeat-ms', args: 1, argName: 'ms', 'Agent heartbeat interval (default 2000)'
            _ longOpt: 'token-file', args: 1, argName: 'file', 'Shared token file (else $DBO_TOKEN)'
            _ longOpt: 'insecure-no-auth', 'Accept unauthenticated requests (local testing only)'
            h longOpt: 'help', 'Show this help'
        }
        def o = cli.parse(args)
        if (!o) return Main.EXIT_USAGE
        if (o.help) { cli.usage(); return Main.EXIT_OK }

        String token = Tokens.resolve(o.'token-file' ?: null, main.env)
        if (!token && !o.'insecure-no-auth') {
            main.err.println 'error: set DBO_TOKEN or --token-file (or pass --insecure-no-auth for local testing)'
            return Main.EXIT_USAGE
        }
        int port = (o.port ?: '8420') as int
        long hb = (o.'heartbeat-ms' ?: '2000') as long
        if (hb < 100) { main.err.println 'error: --heartbeat-ms must be >= 100'; return Main.EXIT_USAGE }

        def state = new ControllerState(Clock.systemUTC(), hb, new ResultStore(Paths.get(o.'data-dir' ?: 'dbo-data')))
        def server = new ControllerServer(state, new InetSocketAddress(o.bind ?: '0.0.0.0', port), token).start()
        main.err.println "controller listening on ${o.bind ?: '0.0.0.0'}:${server.port}${token ? '' : ' (NO AUTH)'}; results in ${state.resultStore.dir}"
        blockUntilShutdown { server.stop() }
        Main.EXIT_OK
    }

    int agent(List<String> args) {
        def cli = new CliBuilder(usage: 'dbo agent --controller <url> [options]', stopAtNonOption: false, writer: new PrintWriter(main.err, true))
        cli.with {
            c longOpt: 'controller', args: 1, argName: 'url', 'Controller URL (else $DBO_CONTROLLER)'
            i longOpt: 'id', args: 1, argName: 'agent-id', 'Agent id (default: hostname)'
            _ longOpt: 'token-file', args: 1, argName: 'file', 'Shared token file (else $DBO_TOKEN)'
            h longOpt: 'help', 'Show this help'
        }
        def o = cli.parse(args)
        if (!o) return Main.EXIT_USAGE
        if (o.help) { cli.usage(); return Main.EXIT_OK }

        String url = o.controller ?: main.env.DBO_CONTROLLER
        if (!url) { main.err.println 'error: --controller or $DBO_CONTROLLER is required'; return Main.EXIT_USAGE }
        String id = o.id ?: new dbo.metrics.SystemInfoCollector().hostname()
        if (!(id ==~ ControllerState.ID_PATTERN)) {
            main.err.println "error: agent id '${id}' must match ${ControllerState.ID_PATTERN}"
            return Main.EXIT_USAGE
        }
        String token = Tokens.resolve(o.'token-file' ?: null, main.env)
        if (!token) main.err.println 'warning: no token set; the controller will reject us unless it runs with --insecure-no-auth'

        def agent = new Agent(id, new JsonHttpClient(url, token), main.registry).start()
        main.err.println "agent ${id} started, controller ${url}"
        blockUntilShutdown { agent.stop() }
        Main.EXIT_OK
    }

    private static void blockUntilShutdown(Closure onStop) {
        def latch = new CountDownLatch(1)
        Runtime.runtime.addShutdownHook(new Thread({
            try { onStop.call() } finally { latch.countDown() }
        }))
        latch.await()
    }
}
