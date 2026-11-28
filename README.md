# Foreman — Distributed Benchmark Orchestrator (DBO)

Runs, coordinates and records performance benchmarks across Raspberry Pis and
Linux machines from one Groovy controller. Phases 1 (local engine) and 2
(remote agents) are implemented.

## Status

| Phase | Scope | State |
|---|---|---|
| 1 | Local engine: `Benchmark` interface, stress-ng CPU adapter, JSON results, procfs metrics, CLI | **done** |
| 2 | Agent: registration, heartbeat, remote execution, cancellation | **done** |
| 3 | Multi-agent: experiments across agents, prepare-and-start sync, repetitions | next |
| 4 | Memory / storage (fio) / network (iperf3) adapters | |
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

Run lifecycle: `QUEUED → ASSIGNED → RUNNING → COMPLETED | FAILED | TIMED_OUT | CANCELLED`.

Failure handling:
- **Lost messages.** An assignment is re-sent until the agent lists it as known,
  and the agent ignores run ids it has already seen. Results are retried until
  acknowledged, and duplicates are no-ops.
- **Missed heartbeats.** An agent is ONLINE within 3 intervals, STALE up to 12,
  then OFFLINE. Its runs are left alone, because a late result is still accepted.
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
  controller/             agent registry, run lifecycle, HTTP API (JDK HttpServer)
  agent/                  heartbeat loop, run worker, result retry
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
- Pi throttling flags (`vcgencmd get_throttled`) are not collected yet. Use the
  frequency minimum as a proxy for now.
