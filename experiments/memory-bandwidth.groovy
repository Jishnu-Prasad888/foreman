// Memory write bandwidth, single-threaded and then all cores, on each board.
// Run once per thread setting, e.g. with -p threads=all to override.
experiment("memory-bandwidth") {
    description = "Sequential 1 MiB writes with sysbench"

    benchmark {
        type = "memory"
        duration = 30
        parameters {
            threads = 1
            blockSize = "1M"
            operation = "write"
            accessMode = "seq"
        }
    }

    targets {
        agent("rpi4-node-01")
        agent("rpi5-node-01")
    }

    execution {
        mode = "sequential"     // one board at a time: no shared-network or thermal interference
        repetitions = 3
        cooldown = 10
    }
}
