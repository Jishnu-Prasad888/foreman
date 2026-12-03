package dbo.controller.store

import dbo.common.Json
import dbo.controller.AgentRecord
import dbo.controller.ExperimentRecord
import dbo.controller.ExperimentState
import dbo.controller.RunRecord
import dbo.controller.RunState
import groovy.sql.GroovyRowResult
import groovy.sql.Sql

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.logging.Logger

/**
 * {@link Store} on SQLite (default; a single file, fine on a Raspberry Pi) or
 * PostgreSQL. The SQL sticks to what both accept: TEXT/BIGINT/DOUBLE
 * PRECISION columns, timestamps as epoch microseconds (sortable, no time-zone
 * handling), JSON in TEXT columns, and INSERT ... ON CONFLICT upserts.
 *
 * Schema changes are versioned in schema_version; {@link #MIGRATIONS} are
 * applied in order on open.
 */
class JdbcStore implements Store {
    private static final Logger log = Logger.getLogger(JdbcStore.name)

    static final List<List<String>> MIGRATIONS = [
        // v1
        ['''CREATE TABLE agents (
                agent_id        TEXT PRIMARY KEY,
                session_id      TEXT,
                hostname        TEXT,
                architecture    TEXT,
                os              TEXT,
                kernel          TEXT,
                cpu_model       TEXT,
                core_count      INTEGER,
                memory_total_mb BIGINT,
                agent_version   TEXT,
                remote_address  TEXT,
                info_json       TEXT,
                registered_at   BIGINT,
                last_seen       BIGINT)''',
         '''CREATE TABLE experiments (
                experiment_id          TEXT PRIMARY KEY,
                name                   TEXT,
                description            TEXT,
                benchmark              TEXT,
                parameters_json        TEXT,
                targets_json           TEXT,
                mode                   TEXT,
                repetitions            INTEGER,
                cooldown_seconds       INTEGER,
                sample_interval_ms     BIGINT,
                prepare_timeout_seconds INTEGER,
                configuration_json     TEXT,
                state                  TEXT,
                created_at             BIGINT,
                started_at             BIGINT,
                finished_at            BIGINT,
                current_round          INTEGER,
                round_released_at      BIGINT,
                next_round_not_before  BIGINT,
                round_start_scheduled  INTEGER)''',
         '''CREATE TABLE runs (
                run_id             TEXT PRIMARY KEY,
                experiment_id      TEXT,
                agent_id           TEXT,
                benchmark          TEXT,
                parameters_json    TEXT,
                sample_interval_ms BIGINT,
                repetition         INTEGER,
                round              INTEGER,
                coordinated        INTEGER,
                state              TEXT,
                cancel_requested   INTEGER,
                error_message      TEXT,
                created_at         BIGINT,
                assigned_at        BIGINT,
                started_at         BIGINT,
                finished_at        BIGINT,
                ready_at           BIGINT,
                scheduled_start_at BIGINT,
                tool_version       TEXT,
                result_json        TEXT)''',
         'CREATE INDEX runs_experiment ON runs (experiment_id)',
         'CREATE INDEX runs_agent_benchmark ON runs (agent_id, benchmark, created_at)',
         'CREATE INDEX runs_state ON runs (state)',
         '''CREATE TABLE measurements (
                run_id       TEXT NOT NULL,
                metric_name  TEXT NOT NULL,
                metric_value DOUBLE PRECISION,
                unit         TEXT,
                source       TEXT,
                PRIMARY KEY (run_id, metric_name))''',
         'CREATE INDEX measurements_metric ON measurements (metric_name)'],
    ]

    static final List<String> TERMINAL_RUN_STATES = RunState.values().findAll { it.terminal }*.name()
    static final List<String> TERMINAL_EXPERIMENT_STATES = ExperimentState.values().findAll { it.terminal }*.name()

    final String url
    private final Sql sql
    private final boolean sqlite

    /**
     * @param url {@code jdbc:sqlite:/path/dbo.db} or {@code jdbc:postgresql://host/db}
     */
    JdbcStore(String url, String user = null, String password = null) {
        this.url = url
        this.sqlite = url.startsWith('jdbc:sqlite:')
        if (sqlite) {
            String file = url.substring('jdbc:sqlite:'.length())
            if (file && file != ':memory:') Files.createDirectories(Path.of(file).toAbsolutePath().parent)
        }
        Connection c = user ? DriverManager.getConnection(url, user, password) : DriverManager.getConnection(url)
        this.sql = new Sql(c)
        if (sqlite) {
            sql.execute('PRAGMA journal_mode=WAL')
            sql.execute('PRAGMA synchronous=NORMAL')
            sql.execute('PRAGMA busy_timeout=5000')
        }
        migrate()
    }

    static JdbcStore sqlite(Path file) {
        new JdbcStore("jdbc:sqlite:${file.toAbsolutePath()}")
    }

    int getSchemaVersion() {
        sql.firstRow('SELECT MAX(version) AS v FROM schema_version').v as Integer ?: 0
    }

    private synchronized void migrate() {
        sql.execute('CREATE TABLE IF NOT EXISTS schema_version (version INTEGER PRIMARY KEY, applied_at BIGINT)')
        int current = schemaVersion
        MIGRATIONS.eachWithIndex { List<String> statements, int i ->
            int version = i + 1
            if (version <= current) return
            sql.withTransaction {
                statements.each { sql.execute(it) }
                sql.executeInsert('INSERT INTO schema_version (version, applied_at) VALUES (?, ?)', [version, micros(Instant.now())])
            }
            log.info("database schema migrated to v${version}")
        }
    }

    // ---- writes ------------------------------------------------------------

    @Override
    synchronized void saveAll(Collection<AgentRecord> agents, Collection<ExperimentRecord> experiments, Collection<RunRecord> runs) {
        if (!agents && !experiments && !runs) return
        sql.withTransaction {
            agents.each { writeAgent(it) }
            experiments.each { writeExperiment(it) }
            runs.each { writeRun(it) }
        }
    }

    private void writeAgent(AgentRecord a) {
        Map info = a.info ?: [:]
        upsert('agents', 'agent_id', [
            agent_id       : a.agentId,
            session_id     : a.sessionId,
            hostname       : info.hostname,
            architecture   : info.architecture,
            os             : info.os,
            kernel         : info.kernel,
            cpu_model      : info.cpu?.model,
            core_count     : info.cpu?.cores as Integer,
            memory_total_mb: info.memory?.total_mb as Long,
            agent_version  : info.agent_version,
            remote_address : a.remoteAddress,
            info_json      : Json.write(info, false),
            registered_at  : micros(a.registeredAt),
            last_seen      : micros(a.lastSeen)])
    }

    private void writeExperiment(ExperimentRecord e) {
        upsert('experiments', 'experiment_id', [
            experiment_id          : e.experimentId,
            name                   : e.name,
            description            : e.description,
            benchmark              : e.benchmark,
            parameters_json        : Json.write(e.parameters, false),
            targets_json           : Json.write(e.targets, false),
            mode                   : e.mode,
            repetitions            : e.repetitions,
            cooldown_seconds       : e.cooldownSeconds,
            sample_interval_ms     : e.sampleIntervalMs,
            prepare_timeout_seconds: e.prepareTimeoutSeconds,
            configuration_json     : Json.write(e.definition, false),
            state                  : e.state.name(),
            created_at             : micros(e.createdAt),
            started_at             : micros(e.startedAt),
            finished_at            : micros(e.finishedAt),
            current_round          : e.currentRound,
            round_released_at      : micros(e.roundReleasedAt),
            next_round_not_before  : micros(e.nextRoundNotBefore),
            round_start_scheduled  : e.roundStartScheduled ? 1 : 0])
    }

    private void writeRun(RunRecord r) {
        upsert('runs', 'run_id', [
            run_id            : r.runId,
            experiment_id     : r.experimentId,
            agent_id          : r.agentId,
            benchmark         : r.benchmark,
            parameters_json   : Json.write(r.parameters, false),
            sample_interval_ms: r.sampleIntervalMs,
            repetition        : r.repetition,
            round             : r.round,
            coordinated       : r.coordinated ? 1 : 0,
            state             : r.state.name(),
            cancel_requested  : r.cancelRequested ? 1 : 0,
            error_message     : r.errorMessage,
            created_at        : micros(r.createdAt),
            assigned_at       : micros(r.assignedAt),
            started_at        : micros(r.startedAt),
            finished_at       : micros(r.finishedAt),
            ready_at          : micros(r.readyAt),
            scheduled_start_at: micros(r.scheduledStartAt),
            tool_version      : r.result?.benchmark?.tool_version,
            result_json       : r.result != null ? Json.write(r.result, false) : null])
        if (r.result != null) {
            sql.execute('DELETE FROM measurements WHERE run_id = ?', [r.runId])
            ((r.result.measurements ?: [:]) as Map).each { String name, Map m ->
                sql.executeInsert('INSERT INTO measurements (run_id, metric_name, metric_value, unit, source) VALUES (?, ?, ?, ?, ?)',
                    [r.runId, name, m.value as Double, m.unit, m.source])
            }
        }
    }

    private void upsert(String table, String key, Map<String, Object> row) {
        List<String> cols = row.keySet() as List
        String updates = cols.findAll { it != key }.collect { "${it} = EXCLUDED.${it}" }.join(', ')
        sql.executeUpdate("INSERT INTO ${table} (${cols.join(', ')}) VALUES (${cols.collect { '?' }.join(', ')}) " +
                          "ON CONFLICT (${key}) DO UPDATE SET ${updates}" as String, row.values() as List)
    }

    // ---- reads -------------------------------------------------------------

    @Override
    synchronized List<AgentRecord> loadAgents() {
        sql.rows('SELECT * FROM agents ORDER BY registered_at, agent_id').collect { toAgent(it) }
    }

    @Override
    synchronized List<ExperimentRecord> loadUnfinishedExperiments() {
        sql.rows("SELECT * FROM experiments WHERE state NOT IN (${placeholders(TERMINAL_EXPERIMENT_STATES)}) ORDER BY created_at, experiment_id" as String,
                 TERMINAL_EXPERIMENT_STATES).collect { toExperiment(it) }
    }

    @Override
    synchronized List<RunRecord> loadUnfinishedRuns() {
        List<String> active = loadUnfinishedExperiments()*.experimentId
        String q = "SELECT * FROM runs WHERE state NOT IN (${placeholders(TERMINAL_RUN_STATES)})" +
            (active ? " OR experiment_id IN (${placeholders(active)})" : '') + ' ORDER BY created_at, run_id'
        sql.rows(q, TERMINAL_RUN_STATES + active).collect { toRun(it) }
    }

    @Override
    synchronized RunRecord findRun(String runId) {
        def row = sql.firstRow('SELECT * FROM runs WHERE run_id = ?', [runId])
        row ? toRun(row) : null
    }

    @Override
    synchronized ExperimentRecord findExperiment(String experimentId) {
        def row = sql.firstRow('SELECT * FROM experiments WHERE experiment_id = ?', [experimentId])
        row ? toExperiment(row) : null
    }

    @Override
    synchronized List<RunRecord> runsOfExperiment(String experimentId) {
        List<String> targets = (parseJson(sql.firstRow('SELECT targets_json FROM experiments WHERE experiment_id = ?', [experimentId])?.targets_json) ?: []) as List
        sql.rows('SELECT * FROM runs WHERE experiment_id = ?', [experimentId]).collect { toRun(it) }
           .sort { runOrder(targets, it.round, it.agentId) }
    }

    /** Runs of one experiment were all created at once: order them by round, then by the agent's place in the targets. */
    private static long runOrder(List targets, Object round, Object agentId) {
        ((round ?: 0) as long) * 100_000L + targets.indexOf(agentId)
    }

    @Override
    synchronized List<RunRecord> listRuns(String agentId, String benchmark, String experimentId, int limit) {
        List<String> where = []
        List<Object> args = []
        if (agentId) { where << 'agent_id = ?'; args << agentId }
        if (benchmark) { where << 'benchmark = ?'; args << benchmark }
        if (experimentId) { where << 'experiment_id = ?'; args << experimentId }
        args << limit
        // Lists omit result_json, which can be large; findRun returns it.
        String cols = 'run_id, experiment_id, agent_id, benchmark, parameters_json, sample_interval_ms, repetition, round, coordinated, ' +
                      'state, cancel_requested, error_message, created_at, assigned_at, started_at, finished_at, ready_at, scheduled_start_at'
        sql.rows("SELECT ${cols} FROM runs ${where ? 'WHERE ' + where.join(' AND ') : ''} ORDER BY created_at DESC, run_id DESC LIMIT ?" as String,
                 args).collect { toRun(it) }
    }

    @Override
    synchronized List<ExperimentRecord> listExperiments(int limit) {
        sql.rows('SELECT * FROM experiments ORDER BY created_at DESC, experiment_id DESC LIMIT ?', [limit]).collect { toExperiment(it) }
    }

    @Override
    synchronized Map<String, Map<String, Integer>> runCounts(Collection<String> ids) {
        if (!ids) return [:]
        List<String> idList = ids as List
        Map<String, Map<String, Integer>> out = idList.collectEntries { [(it): [total: 0, completed: 0, failed: 0]] }
        sql.rows("SELECT experiment_id, state, COUNT(*) AS n FROM runs WHERE experiment_id IN (${placeholders(idList)}) GROUP BY experiment_id, state" as String,
                 idList).each { row ->
            Map<String, Integer> c = out[row.experiment_id as String]
            int n = row.n as int
            c.total += n
            if (row.state == 'COMPLETED') c.completed += n
            else if (row.state in TERMINAL_RUN_STATES) c.failed += n
        }
        out
    }

    @Override
    synchronized List<Map<String, Object>> metricHistory(String agentId, String benchmark, String metric, int limit) {
        List<Object> args = [metric, 'COMPLETED']
        String q = '''SELECT r.run_id, r.experiment_id, r.agent_id, r.benchmark, r.parameters_json, r.started_at, r.tool_version,
                             m.metric_value, m.unit
                      FROM measurements m JOIN runs r ON r.run_id = m.run_id
                      WHERE m.metric_name = ? AND r.state = ?'''
        if (agentId) { q += ' AND r.agent_id = ?'; args << agentId }
        if (benchmark) { q += ' AND r.benchmark = ?'; args << benchmark }
        q += ' ORDER BY r.started_at DESC, r.run_id DESC LIMIT ?'
        args << limit
        sql.rows(q, args).collect { row ->
            [run_id      : row.run_id, experiment_id: row.experiment_id, agent_id: row.agent_id, benchmark: row.benchmark,
             parameters  : parseJson(row.parameters_json) ?: [:], started_at: instant(row.started_at)?.toString(),
             tool_version: row.tool_version, value: row.metric_value as Double, unit: row.unit]
        }
    }

    @Override
    synchronized List<RunRecord> completedRuns(String benchmark, Collection<String> agentIds, int limit) {
        if (!agentIds) return []
        List<String> ids = agentIds as List
        sql.rows("SELECT * FROM runs WHERE state = 'COMPLETED' AND benchmark = ? AND agent_id IN (${placeholders(ids)}) " +
                 'ORDER BY started_at DESC, run_id DESC LIMIT ?' as String, [benchmark] + ids + [limit]).collect { toRun(it) }
    }

    @Override
    synchronized List<String> metricNames(String benchmark, String agentId) {
        List<Object> args = []
        String q = 'SELECT DISTINCT m.metric_name AS name FROM measurements m JOIN runs r ON r.run_id = m.run_id WHERE 1 = 1'
        if (benchmark) { q += ' AND r.benchmark = ?'; args << benchmark }
        if (agentId) { q += ' AND r.agent_id = ?'; args << agentId }
        sql.rows(q + ' ORDER BY name', args)*.name as List<String>
    }

    @Override
    synchronized void close() {
        sql.close()
    }

    // ---- mapping -----------------------------------------------------------

    private static AgentRecord toAgent(GroovyRowResult row) {
        new AgentRecord(agentId: row.agent_id, sessionId: row.session_id, info: (parseJson(row.info_json) ?: [:]) as Map,
                        registeredAt: instant(row.registered_at), lastSeen: instant(row.last_seen),
                        remoteAddress: row.remote_address)
    }

    private ExperimentRecord toExperiment(GroovyRowResult row) {
        def e = new ExperimentRecord(
            experimentId: row.experiment_id, name: row.name, description: row.description, benchmark: row.benchmark,
            parameters: (parseJson(row.parameters_json) ?: [:]) as Map, targets: (parseJson(row.targets_json) ?: []) as List,
            mode: row.mode, repetitions: row.repetitions as int, cooldownSeconds: row.cooldown_seconds as int,
            sampleIntervalMs: row.sample_interval_ms as Long, prepareTimeoutSeconds: row.prepare_timeout_seconds as int,
            definition: (parseJson(row.configuration_json) ?: [:]) as Map, state: ExperimentState.valueOf(row.state as String),
            createdAt: instant(row.created_at), startedAt: instant(row.started_at), finishedAt: instant(row.finished_at),
            currentRound: row.current_round as int, roundReleasedAt: instant(row.round_released_at),
            nextRoundNotBefore: instant(row.next_round_not_before), roundStartScheduled: (row.round_start_scheduled as int) == 1)
        // Rounds are rebuilt from the runs' round numbers.
        def runs = sql.rows('SELECT run_id, round, agent_id FROM runs WHERE experiment_id = ?', [e.experimentId])
        e.rounds = runs.sort { runOrder(e.targets, it.round, it.agent_id) }
                       .groupBy { it.round as int }.values().collect { it*.run_id as List<String> }
        e
    }

    private static RunRecord toRun(GroovyRowResult row) {
        def cols = row.keySet()
        new RunRecord(
            runId: row.run_id, experimentId: row.experiment_id, agentId: row.agent_id, benchmark: row.benchmark,
            parameters: (parseJson(row.parameters_json) ?: [:]) as Map, sampleIntervalMs: row.sample_interval_ms as Long,
            repetition: row.repetition as Integer, round: row.round as Integer, coordinated: (row.coordinated as int) == 1,
            state: RunState.valueOf(row.state as String), cancelRequested: (row.cancel_requested as int) == 1,
            errorMessage: row.error_message, createdAt: instant(row.created_at), assignedAt: instant(row.assigned_at),
            startedAt: instant(row.started_at), finishedAt: instant(row.finished_at), readyAt: instant(row.ready_at),
            scheduledStartAt: instant(row.scheduled_start_at),
            result: cols.contains('result_json') ? parseJson(row.result_json) as Map : null)
    }

    private static Object parseJson(Object text) {
        text ? Json.parse(text.toString()) : null
    }

    static Long micros(Instant i) {
        i == null ? null : Math.addExact(Math.multiplyExact(i.epochSecond, 1_000_000L), (long) i.nano.intdiv(1000))
    }

    static Instant instant(Object micros) {
        micros == null ? null : Instant.EPOCH.plusNanos(Math.multiplyExact(micros as long, 1000L))
    }

    private static String placeholders(List values) {
        values.collect { '?' }.join(', ')
    }
}
