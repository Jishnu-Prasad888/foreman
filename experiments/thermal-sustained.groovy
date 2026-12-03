// Sustained load (§6.1, §16.1): 15 minutes of CPU work per board, to see when
// throttling sets in. Compare cpu_frequency_mhz_min and cpu_temperature_c_max
// in the report, and the samples in each run's result for the time series.
experiment("thermal-sustained") {
    description = "15-minute sustained CPU load; watch temperature and frequency"

    benchmark {
        type = "cpu"
        duration = 900
        workers = "all"
        parameters { cpuMethod = "matrixprod" }
    }

    targets {
        agent("rpi4-node-01")
        agent("rpi5-node-01")
    }

    execution {
        mode = "synchronized"
        repetitions = 1
    }

    metrics { sampleInterval = 1000 }
}
