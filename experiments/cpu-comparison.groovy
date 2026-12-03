// First milestone: the same CPU workload on a Raspberry Pi 4 and a Pi 5,
// started at the same instant, repeated three times.
//
//   dbo remote experiment run --file experiments/cpu-comparison.groovy --wait
//
// Agent ids default to each Pi's hostname; change them to match `dbo remote agents`.
experiment("rpi-cpu-comparison") {
    description = "Compare CPU throughput across Raspberry Pi models"

    benchmark {
        type = "cpu"
        tool = "stress-ng"
        duration = 60
        workers = "all"
        parameters {
            cpuMethod = "matrixprod"
        }
    }

    targets {
        agent("rpi4-node-01")
        agent("rpi5-node-01")
    }

    execution {
        mode = "synchronized"
        repetitions = 3
        cooldown = 30
    }

    metrics {
        sampleInterval = 500
    }
}
