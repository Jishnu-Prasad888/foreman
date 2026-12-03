# Foreman — Distributed Benchmark Orchestrator (DBO)

Runs, coordinates and records performance benchmarks across Raspberry Pis and
Linux machines from one Groovy controller. Phases 1–3 are implemented: the
local engine, remote agents, and multi-agent experiments with synchronized starts
and comparison reports.

## Status

| Phase | Scope | State |
|---|---|---|
| 1 | Local engine: `Benchmark` interface, stress-ng CPU adapter, JSON results, procfs metrics, CLI | **done** |
| 2 | Agent: registration, heartbeat, remote execution, cancellation | **done** |
| 3 | Multi-agent experiments: modes, prepare-and-start sync, repetitions, reports, DSL | **done** |
| 4 | Memory / storage (fio) / network (iperf3) adapters | next |
| 5 | Persistence and reporting | |
| 6 | Dashboard | |

## Requirements

- JDK 17+ (builds target Java 17 bytecode so they run on Raspberry Pi OS)
- `stress-ng` on the benchmark machine: `sudo apt install stress-ng`

## Usage

```sh
./gradlew build installDist
alias dbo=modules/cli/build/install/dbo/bin/dbo

dbo benchmark list
dbo benchmark run cpu --workers 4 --duration 60 --output result.json
dbo benchmark run cpu --method int64 --sample-interval 1000
dbo sysinfo
```

`run` options: `--duration <s>` (1–3600, default 60), `--workers <n|all>`
(default all, max 4×cores), `--method <stress-ng cpu method>` (default
`matrixprod`), `--sample-interval <ms>` (≥50, default 500), `--no-metrics`,
`--no-raw`, `--experiment <id>`.

Exit codes: `0` completed, `1` the run failed or timed out (the result is
still written), `2` usage or validation error (nothing ran).

## Running across machines

Use the same secret everywhere. It is read from `DBO_TOKEN` or `--token-file`, never from
a command-line argument (anyone on the machine can read those from the process list).

```sh
# controller (any machine)
export DBO_TOKEN=$(head -c 24 /dev/urandom | base64)
dbo controller --port 8420 --data-dir ./dbo-data

# each Pi
export DBO_TOKEN=... DBO_CONTROLLER=http://controller-host:8420
dbo agent --id rpi5-node-01            # id defaults to the hostname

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

Results are also written to `<data-dir>/results/<run_id>.json`. Run state is
held in memory until the database arrives in Phase 5, so restarting the
controller forgets queued and running runs.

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
| `POST /api/runs` | user | `{agent_id, benchmark, parameters, sample_interval_ms?, experiment_id?}` |
| `GET /api/runs`, `GET /api/runs/{id}` | user | run state, and the result once finished |
| `POST /api/runs/{id}/cancel` | user | cancel queued (immediate) or running (relayed to agent) |
| `POST /api/experiments` | user | `{name, benchmark, parameters, targets, mode, repetitions, cooldown_seconds, sample_interval_ms, prepare_timeout_seconds}` |
| `GET /api/experiments`, `GET /api/experiments/{id}` | user | experiment state and its runs |
| `GET /api/experiments/{id}/report` | user | comparison report (JSON) |
| `POST /api/experiments/{id}/cancel` | user | cancel all of its unfinished runs |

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
- **Controller restart.** Agents get `409`, re-register, and drop results for runs
  the controller no longer knows (the JSON is logged on the agent).

One run executes at a time per agent, so workloads never contend with each
other. Parameter validation happens on the agent, because the controller knows
nothing about benchmark tools; an invalid run fails with the adapter's message.

## Result format

Each run writes one JSON document (`schema_version: 1`):

- `benchmark`: type, tool, tool version, validated parameters, and the exact argv run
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
  benchmark-adapters/cpu/ stress-ng adapter and output parser
  reporting/              statistics and experiment comparison reports
  experiment-dsl/         Groovy experiment DSL -> experiment JSON
  controller/             agent registry, run and experiment scheduling, HTTP API (JDK HttpServer)
  agent/                  heartbeat loop, clock-offset estimation, run worker, result retry
experiments/              example experiment definitions
  cli/                    `dbo` command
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
