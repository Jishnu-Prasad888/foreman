package dbo.cli

import dbo.agent.Agent
import dbo.common.http.JsonHttpClient
import dbo.controller.ControllerServer
import dbo.controller.ControllerState
import dbo.controller.store.JdbcStore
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
            _ longOpt: 'data-dir', args: 1, argName: 'dir', 'Holds the SQLite database dbo.db (default ./dbo-data)'
            _ longOpt: 'db', args: 1, argName: 'jdbc-url', 'Database instead of SQLite, e.g. jdbc:postgresql://db-host/dbo'
            _ longOpt: 'db-user', args: 1, argName: 'user', 'Database user (password from $DBO_DB_PASSWORD)'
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

        String dbUrl = o.db ?: "jdbc:sqlite:${Paths.get(o.'data-dir' ?: 'dbo-data').toAbsolutePath().resolve('dbo.db')}"
        if (!(dbUrl ==~ /jdbc:(sqlite|postgresql):.+/)) { main.err.println 'error: --db must be a jdbc:sqlite: or jdbc:postgresql: URL'; return Main.EXIT_USAGE }
        JdbcStore store
        try {
            store = new JdbcStore(dbUrl, o.'db-user' ?: null, main.env.DBO_DB_PASSWORD)
        } catch (java.sql.SQLException e) {
            main.err.println "error: cannot open database ${dbUrl}: ${e.message}"
            return Main.EXIT_RUN_FAILED
        }
        def state = new ControllerState(Clock.systemUTC(), hb, store)
        def server = new ControllerServer(state, new InetSocketAddress(o.bind ?: '0.0.0.0', port), token).start()
        main.err.println "controller listening on ${o.bind ?: '0.0.0.0'}:${server.port}${token ? '' : ' (NO AUTH)'}; database ${dbUrl}"
        blockUntilShutdown { server.stop(); store.close() }
        Main.EXIT_OK
    }

    int agent(List<String> args) {
        def cli = new CliBuilder(usage: 'dbo agent --controller <url> [options]', stopAtNonOption: false, writer: new PrintWriter(main.err, true))
        cli.with {
            c longOpt: 'controller', args: 1, argName: 'url', 'Controller URL (else $DBO_CONTROLLER)'
            i longOpt: 'id', args: 1, argName: 'agent-id', 'Agent id (default: hostname)'
            _ longOpt: 'token-file', args: 1, argName: 'file', 'Shared token file (else $DBO_TOKEN)'
            _ longOpt: 'storage-dir', args: 1, argName: 'dir', 'Directory storage tests may use (repeatable; default /var/tmp/dbo-bench)'
            _ longOpt: 'max-storage-size', args: 1, argName: 'size', 'Largest storage test file (default 8G)'
            _ longOpt: 'scratch-dir', args: 1, argName: 'dir', 'Temporary files (default $TMPDIR/dbo)'
            _ longOpt: 'iperf-server', 'Run an iperf3 server so other agents can test throughput to this one'
            _ longOpt: 'iperf-port', args: 1, argName: 'port', 'iperf3 server port (default 5201)'
            _ longOpt: 'advertise-address', args: 1, argName: 'addr', 'Address peers should use to reach this agent'
            h longOpt: 'help', 'Show this help'
        }
        def o = cli.parse(args)
        if (!o) return Main.EXIT_USAGE
        if (o.help) { cli.usage(); return Main.EXIT_OK }

        List<java.nio.file.Path> storageDirs = (o.'storage-dirs' ?: []).collect { java.nio.file.Paths.get(it as String).toAbsolutePath() }
        Long maxStorage = o.'max-storage-size' ? dbo.benchmark.Sizes.parse(o.'max-storage-size' as String) : null
        if (o.'max-storage-size' && !maxStorage) { main.err.println 'error: --max-storage-size must be a size like 4G'; return Main.EXIT_USAGE }
        String iperfPort = o.'iperf-port' ?: '5201'
        if (!iperfPort.isInteger()) { main.err.println 'error: --iperf-port must be a number'; return Main.EXIT_USAGE }

        String url = o.controller ?: main.env.DBO_CONTROLLER
        if (!url) { main.err.println 'error: --controller or $DBO_CONTROLLER is required'; return Main.EXIT_USAGE }
        String id = o.id ?: new dbo.metrics.SystemInfoCollector().hostname()
        if (!(id ==~ ControllerState.ID_PATTERN)) {
            main.err.println "error: agent id '${id}' must match ${ControllerState.ID_PATTERN}"
            return Main.EXIT_USAGE
        }
        String token = Tokens.resolve(o.'token-file' ?: null, main.env)
        if (!token) main.err.println 'warning: no token set; the controller will reject us unless it runs with --insecure-no-auth'

        def agent = new Agent(id, new JsonHttpClient(url, token), main.registry)
        agent.contextFactory = {
            def ctx = new dbo.benchmark.BenchmarkContext()
            if (storageDirs) ctx.storageDirs = storageDirs
            if (maxStorage) ctx.maxStorageBytes = maxStorage
            if (o.'scratch-dir') ctx.scratchDir = java.nio.file.Paths.get(o.'scratch-dir' as String).toAbsolutePath()
            ctx
        }
        if (o.'iperf-server') agent.iperfServer = new dbo.agent.IperfServer(iperfPort as int, o.'advertise-address' ?: null)
        agent.advertiseAddress = o.'advertise-address' ?: null
        agent.start()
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
