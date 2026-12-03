# Foreman — Distributed Benchmark Orchestrator (DBO)

Runs, coordinates and records performance benchmarks across Raspberry Pis and
Linux machines from one Groovy controller. All six roadmap phases are implemented: the
local engine, remote agents, multi-agent experiments with synchronized starts
and comparison reports, CPU, memory, storage, network and latency benchmarks,
a database (SQLite or PostgreSQL) with history and cross-run device comparisons,
and a web dashboard served by the controller.

## Status

| Phase | Scope | State |
|---|---|---|
| 1 | Local engine: `Benchmark` interface, stress-ng CPU adapter, JSON results, procfs metrics, CLI | **done** |
| 2 | Agent: registration, heartbeat, remote execution, cancellation | **done** |
| 3 | Multi-agent experiments: modes, prepare-and-start sync, repetitions, reports, DSL | **done** |
| 4 | Memory (sysbench), storage (fio), network (iperf3), latency (ping) adapters | **done** |
| 5 | Persistence (SQLite / PostgreSQL), restart recovery, history, device comparisons, CSV/JSON export | **done** |
| 6 | Dashboard (React + Chart.js): agents, live resources, experiment creation and status, comparisons, history, export | **done** |

## Requirements

- JDK 17+ (builds target Java 17 bytecode so they run on Raspberry Pi OS)
- The tools for the benchmarks you want, on each benchmark machine:
  `sudo apt install stress-ng sysbench fio iperf3` (`ping` is usually present).
  `dbo benchmark list` shows which are installed; agents advertise only those.

## Usage

```sh
./gradlew build installDist
alias dbo=modules/cli/build/install/dbo/bin/dbo

dbo benchmark list
dbo benchmark run cpu --workers 4 --duration 60 --output result.json
dbo benchmark run cpu --method int64 --sample-interval 1000
dbo sysinfo
```

Parameters are passed as `-p key=value` (repeatable). `--duration`, and for
cpu `--workers` / `--method`, are shortcuts. Common options: `--sample-interval <ms>`
(≥50, default 500), `--no-metrics`, `--no-raw`, `--output <file>`.

```sh
dbo benchmark run memory  -p threads=all -p operation=write -p duration=30
dbo benchmark run storage --storage-dir /mnt/ssd/dbo -p pattern=randrw -p rwmixread=70 -p size=2G
dbo benchmark run latency -p host=192.168.1.20 -p count=50
dbo benchmark run network -p host=192.168.1.20 -p streams=4 -p duration=20
```

## Benchmarks

| Type | Tool | Parameters (defaults) | Main measurements |
|---|---|---|---|
| `cpu` | stress-ng | `duration` 60, `workers` all, `cpuMethod` matrixprod | bogo ops/s (real and CPU time) |
| `memory` | sysbench | `duration` 30, `threads` 1, `blockSize` 1M, `operation` write\|read, `accessMode` seq\|rnd | MiB/s, ops/s, latency avg/p95/max |
| `storage` | fio | `pattern` randread (seqread, seqwrite, randread, randwrite, randrw), `blockSize` 4k / 1M for sequential, `size` 1G, `duration` 30, `ioDepth` 16, `numJobs` 1, `ioEngine` libaio, `direct` true, `rwmixread` 70, `directory` | read/write MiB/s, IOPS, mean latency, completion latency p50/p95/p99/p99.9 |
| `network` | iperf3 | `target_agent` or `host`, `port` (advertised, else 5201), `duration` 10, `protocol` tcp\|udp, `streams` 1, `bitrate` 100M (UDP), `direction` upload\|download\|bidir | TCP: sent/received Mbit/s, retransmits; UDP: Mbit/s, jitter, loss; CPU on both ends |
| `latency` | ping | `target_agent` or `host`, `count` 20, `interval` 0.2 s, `packetSize` 56, `timeout` 1 s | RTT min/avg/max, jitter (mdev), loss % |

Every adapter rejects unknown parameters, so a typo fails before anything runs.
Each records its tool version, its exact command and the raw tool output.

**Storage safety (§6.3).** Tests are file-based only; raw block devices are never
used. The test file's directory must resolve, after following symlinks, inside
one of the agent's `--storage-dir`s (default `/var/tmp/dbo-bench`). The size is
capped by `--max-storage-size` (default 8G). Free space (size + 512 MiB) is
checked first, and the test file and fio's output are deleted afterwards,
whether the run succeeded or not. The result's `details` names the
filesystem and device tested.

**Network targets.** Start the server side with `dbo agent --iperf-server`
(`--iperf-port`, default 5201): it keeps an `iperf3 -s` running, the only
listening port an agent opens, and opt-in. A run or experiment with
`-p target_agent=<id>` gets that agent's address (`--advertise-address`, else the
address the controller sees it connect from) and advertised port filled in by
the controller. One iperf3 server serves one test at a time, so run several
clients against the same server in `sequential` mode. Network results record the
route, the outgoing interface's type, link speed, duplex and MTU, and its error
and drop counters before and after the test (§6.4). Every result's environment
lists the machine's up interfaces.

**Caveat on memory reads.** sysbench's read loop is easily optimized, and on many
CPUs it reports cache-level rather than DRAM bandwidth. Writes and random access
are more representative.

Exit codes: `0` completed, `1` the run failed or timed out (the result is
still written), `2` usage or validation error (nothing ran).

## Running across machines

Use the same secret everywhere. It is read from `DBO_TOKEN` or `--token-file`, never from
a command-line argument (anyone on the machine can read those from the process list).

```sh
# controller (any machine)
export DBO_TOKEN=$(head -c 24 /dev/urandom | base64)
dbo controller --port 8420 --data-dir ./dbo-data      # or --db jdbc:postgresql://...

# each Pi
export DBO_TOKEN=... DBO_CONTROLLER=http://controller-host:8420
dbo agent --id rpi5-node-01 --storage-dir /mnt/ssd/dbo-bench   # id defaults to the hostname

# a machine other agents measure network throughput against
dbo agent --id x86-server --iperf-server

# anywhere
export DBO_TOKEN=... DBO_CONTROLLER=http://controller-host:8420
dbo remote agents
dbo remote run cpu --agent rpi5-node-01 --duration 60 --workers all --wait --output rpi5.json
dbo remote runs
dbo remote show <run-id> --output result.json
dbo remote cancel <run-id>
```

## Experiments

An experiment runs one benchmark on several agents, repeated, and compares them.
Define one in Groovy (see `experiments/`):

```groovy
experiment("rpi-cpu-comparison") {
    benchmark {
        type = "cpu"
        duration = 60
        workers = "all"
        parameters { cpuMethod = "matrixprod" }
    }
    targets { agent("rpi4-node-01"); agent("rpi5-node-01") }
    execution { mode = "synchronized"; repetitions = 3; cooldown = 30 }
    metrics { sampleInterval = 500 }
}
```

```sh
dbo remote experiment run --file experiments/cpu-comparison.groovy --wait
dbo remote experiment run cpu --agents rpi4-node-01,rpi5-node-01 --mode parallel -r 5 --duration 30 --wait
dbo remote experiments
dbo remote experiment show <id>
dbo remote experiment report <id> [--format text|json|csv] [--output file]
dbo remote experiment cancel <id>
```

Command-line flags override values from the file. A `.json` file with the API
payload works too. The DSL is evaluated by the CLI on your machine, and the
controller only ever receives JSON. `warmup` and agent `group(...)` from the
proposal are rejected with a clear message for now.

**Modes**

| Mode | Rounds | Use for |
|---|---|---|
| `sequential` | one run at a time, visiting each agent in turn | isolated device comparison |
| `parallel` | one round per repetition, all agents at once | aggregate load, contention |
| `synchronized` | like parallel, with a coordinated start | timing-sensitive multi-machine runs |

Each round starts once the previous round has fully finished and `cooldown`
seconds have passed.

**Synchronized start (prepare-and-start).** Each agent prepares its run:
validation, tool-version probe, environment snapshot, sampler warm-up. It then
reports READY. Once every agent is READY, the controller picks a start time
`2 × heartbeat + 1 s` ahead. Agents that aren't ready within
`prepare_timeout_seconds` (default 60) are dropped from that round. Agents
translate the start time to their own clock using an NTP-style offset estimate
from heartbeat round trips (minimum-RTT sample of the last 16), so NTP is not
required. Each result records `scheduled_start_at`, `actual_start_at`,
`start_error_ms` and `clock_uncertainty_ms` (±RTT/2). With two agents on one
machine and a 1 s heartbeat, rounds started within 0.01–4 ms of each other, and
within 1 ms of the target after the first round.

**Report.** For each agent: hardware, kernel, governor, tool version, and every
measurement's n / mean / median / sd / CV / percentiles. A comparison table shows
each agent relative to the first. The synchronization section gives the start
spread per round. Warnings flag differing tool versions, governors or kernels,
noisy repetitions (CV > 5% on throughput), frequency drops (possible
throttling), and tool warnings. CSV gives one row per run per measurement.

Experiment states: `QUEUED → RUNNING → COMPLETED | PARTIAL | FAILED | CANCELLED`
(PARTIAL: finished, but some runs did not complete).

## Dashboard

The controller serves a web dashboard at its own address (`http://controller-host:8420/`).
Sign in with the controller's token; it is kept only for that browser tab.

- **Agents:** status, hardware, benchmarks, current activity, temperature. Each agent page has
  live graphs of CPU utilization, temperature, frequency, load and memory from its heartbeats
  (the last hour, held in the controller's memory), plus its recent runs.
- **Experiments:** list with progress, and a form to start one (benchmark, parameters with the
  adapters' defaults as hints, targets, mode, repetitions, cooldown). An experiment's page shows
  its round × agent execution grid as it runs, then the comparison (mean ± sd bars and the
  full metric table), start synchronization and warnings, exportable as CSV or JSON.
- **Runs:** filterable list; a run's page has its measurements, the metrics sampled during
  the run, environment, adapter details, command and raw output.
- **History & comparison:** one metric over time per agent (chart or table), per-tool-version
  statistics, and devices compared over all their runs, grouped by parameters; CSV export.

Each agent keeps the same color on every page. Light and dark follow the system setting or the
toggle. The files are served without the token; every API call carries it.

Building it needs Node 18+; `./gradlew` alone builds everything else, and the controller says
"dashboard not built" if it wasn't:

```sh
cd dashboard && npm ci && npm run build && cd ..   # writes dashboard/dist
./gradlew installDist                              # packages dashboard/dist into the controller
cd dashboard && npm test                           # unit tests (vitest)
DBO_CONTROLLER=http://127.0.0.1:8420 npm run dev   # live-reload UI against a running controller
```

## Database, history and comparisons

The controller writes every change to a database before answering, so it can be
stopped or killed at any point and pick up where it was:

```sh
dbo controller --data-dir ./dbo-data                     # SQLite: ./dbo-data/dbo.db (default)
DBO_DB_PASSWORD=... dbo controller --db jdbc:postgresql://db-host/dbo --db-user dbo
```

SQLite is a single file and fine on a Raspberry Pi; PostgreSQL suits a shared or
long-lived controller. The schema is created and migrated on startup
(`schema_version` table). Tables:

| Table | Holds |
|---|---|
| `agents` | registration: hardware, CPU, cores, memory, OS, kernel, agent version, address, full description (JSON) |
| `experiments` | the definition as submitted, mode, repetitions, state and scheduling progress |
| `runs` | one execution: agent, parameters, state, timestamps, tool version, error, full result JSON |
| `measurements` | one row per run and metric (`metric_name`, `metric_value`, `unit`, `source`) for queries across runs |

Definitions and runs are separate, so the same experiment can be run again
and compared over time. Raw tool output stays in the stored result.

```sh
# one metric over time, per agent and per tool version
dbo remote history cpu --metric bogo_ops_per_second_real_time [--agent rpi5-node-01] [--format csv]

# devices across all their completed runs, grouped by identical parameters
dbo remote compare storage --agents rpi4-node-01,rpi5-node-01 [--format csv|json]

dbo remote metrics storage                     # metric names recorded for a benchmark
dbo remote runs --agent rpi5-node-01 --benchmark cpu --limit 20
dbo remote experiments --limit 20
```

`compare` only puts runs side by side if their parameters are the same
(`target_host` and `target_services` are ignored, since the controller fills
them in). It shows mean ± sd (n) and the ratio to the first agent, and it warns
about differing tool versions, kernels or governors, fewer than 3 runs, or noisy
repetitions. `history` breaks statistics down by tool version, because a tool
upgrade is the usual cause of a step change.

### Protocol

Agents **pull**: they open no port. An agent registers, then sends a heartbeat
every interval (the controller sets it, default 2 s). Each heartbeat response
carries runs to start and runs to cancel.

| Endpoint | Caller | Purpose |
|---|---|---|
| `POST /api/agent/register` | agent | machine description and capabilities; returns heartbeat interval |
| `POST /api/agent/heartbeat` | agent | load, temperature, known runs; returns `assignments` and `cancel` |
| `POST /api/agent/status` | agent | run has started |
| `POST /api/agent/result` | agent | full result; idempotent by run id |
| `GET /api/agents` | user | agents with ONLINE / STALE / OFFLINE status |
| `GET /api/agents/{id}/telemetry?since=` | user | recent heartbeat readings (CPU, temperature, frequency, load, memory) |
| `POST /api/runs` | user | `{agent_id, benchmark, parameters, sample_interval_ms?, experiment_id?}` |
| `GET /api/runs`, `GET /api/runs/{id}` | user | run state, and the result once finished |
| `POST /api/runs/{id}/cancel` | user | cancel queued (immediate) or running (relayed to agent) |
| `POST /api/experiments` | user | `{name, benchmark, parameters, targets, mode, repetitions, cooldown_seconds, sample_interval_ms, prepare_timeout_seconds}` |
| `GET /api/experiments`, `GET /api/experiments/{id}` | user | experiment state and its runs |
| `GET /api/experiments/{id}/report` | user | comparison report (JSON) |
| `POST /api/experiments/{id}/cancel` | user | cancel all of its unfinished runs |
| `GET /api/runs?agent=&benchmark=&experiment=&limit=` | user | stored runs, newest first, filtered |
| `GET /api/history?benchmark=&metric=&agent=&limit=` | user | one metric across completed runs, with per-agent and per-tool-version statistics |
| `GET /api/compare?benchmark=&agents=a,b&limit=` | user | devices compared across all their runs, grouped by parameters |
| `GET /api/metrics?benchmark=&agent=` | user | metric names recorded |

Run lifecycle: `[PENDING →] QUEUED → ASSIGNED → [READY →] RUNNING → COMPLETED | FAILED | TIMED_OUT | CANCELLED`
(PENDING: waiting for its experiment round; READY: synchronized run prepared, waiting for its start time).

Heartbeat responses also carry `start` (coordinated start times) and
`server_time` (for clock-offset estimation). Heartbeats carry `ready_runs`,
`active_run` and the agent's clock offset, which back up the separate status calls.

Failure handling:
- **Lost messages.** An assignment is re-sent until the agent lists it as known,
  and the agent ignores run ids it has already seen. Results are retried until
  acknowledged, and duplicates are no-ops.
- **Missed heartbeats.** An agent is ONLINE within 3 intervals, STALE up to 12,
  then OFFLINE. An OFFLINE agent's in-progress runs, and its experiment runs
  still in the queue, are marked FAILED so experiments don't wait forever. If the
  agent comes back with a result, the real outcome replaces the FAILED state.
- **Agent restart.** Detected by a new session id. Runs it had not started go back to
  the queue; runs it was executing are marked FAILED ("outcome unknown").
- **Controller restart.** Agents, experiments and unfinished runs are reloaded
  from the database. Agents keep their sessions and carry on heartbeating, and
  results they finished during the outage are delivered by their retry loop.
  Reloaded agents count as STALE, not OFFLINE, until they have had time to
  heartbeat, so the controller's own downtime doesn't fail their runs.

One run executes at a time per agent, so workloads never contend with each
other. Parameter validation happens on the agent, because the controller knows
nothing about benchmark tools; an invalid run fails with the adapter's message.

## Result format

Each run writes one JSON document (`schema_version: 1`):

- `benchmark`: type, tool, tool version, validated parameters, and the exact argv run
- `details`: adapter-specific facts that aren't measurements (filesystem tested, network route and interface)
- `execution`: wall-clock `started_at`/`finished_at` for correlating machines, and
  `duration_seconds` from the monotonic clock for elapsed time
- `measurements`: `{name: {value, unit, source}}`, covering tool metrics (`bogo_ops_per_second_real_time`, …)
  and summaries of the sampled metrics (`cpu_temperature_c_max`, `cpu_frequency_mhz_min`, …)
- `samples`: the time series of CPU utilization, temperature and frequency
- `environment`: hostname, kernel, OS, arch, hardware model, CPU model, governor,
  memory, load, starting temperature, and the sampling interval
- `status`, `error_message`, `warnings`, and `raw_output` (the unmodified tool output, so it can be re-parsed)

## Layout

```
modules/
  common/                 result model, JSON, ids
  metrics/                procfs/sysfs probe, sampler, system info
  benchmark-core/         Benchmark interface, BenchmarkRunner, ProcessRunner
  benchmark-adapters/
    cpu/                  stress-ng
    memory/               sysbench memory
    storage/              fio, with directory confinement and cleanup
    network/              iperf3 and ping, plus network-path recording
  reporting/              statistics, experiment reports, cross-run device comparisons, metric history
  experiment-dsl/         Groovy experiment DSL -> experiment JSON
  controller/             agent registry, run and experiment scheduling, HTTP API (JDK HttpServer),
                          SQLite/PostgreSQL store (store/)
  agent/                  heartbeat loop, clock-offset estimation, run worker, result retry
  cli/                    `dbo` command
dashboard/                React + Chart.js web UI (npm), served by the controller
experiments/              example experiment definitions
```

`BenchmarkRunner` handles timing, environment capture and sampling, so every
adapter is measured the same way. An adapter only validates its config, builds
an argv and parses its tool's output. Processes are started with an explicit
argument list (never a shell), killed as a process tree on timeout, and
parameters are checked against allowlists before anything runs.

## Notes on measurements

- `cpu_utilization_percent` is system-wide: 4 workers on a 16-core host reads about 25%.
- Temperature comes from the thermal zone whose type names the CPU
  (`cpu-thermal` on Pi, `x86_pkg_temp` on Intel). Missing sensors are left out rather than reported as zero.
- Heartbeats keep running during a benchmark: one small HTTP request and a few
  procfs reads per interval. This is negligible for CPU runs, but worth measuring (§16.5).
- The agent runs a no-op benchmark at startup. That warms the JVM, so a fresh
  agent's first synchronized start is about 5 ms late instead of about 50 ms.
- Pi throttling flags (`vcgencmd get_throttled`) are not collected yet. Use the
  frequency minimum as a proxy for now.

## Development

```sh
./gradlew build            # all tests; persistence tests run on SQLite
# the same persistence tests on PostgreSQL:
docker run -d --rm --name dbo-pg -e POSTGRES_PASSWORD=dbotest -e POSTGRES_DB=dbo_test -p 127.0.0.1:55432:5432 postgres:16-alpine
DBO_TEST_POSTGRES_URL=jdbc:postgresql://127.0.0.1:55432/dbo_test DBO_TEST_POSTGRES_USER=postgres \
  DBO_TEST_POSTGRES_PASSWORD=dbotest ./gradlew :controller:test
```
