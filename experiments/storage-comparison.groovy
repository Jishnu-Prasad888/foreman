// 4k random reads on each board's storage (SD card, USB SSD, NVMe...).
// Agents only write inside their --storage-dir (default /var/tmp/dbo-bench);
// point it at the device you want to test.
experiment("storage-comparison") {
    description = "4k random read IOPS and tail latency with fio"

    benchmark {
        type = "storage"
        duration = 30
        parameters {
            pattern = "randread"
            blockSize = "4k"
            size = "1G"
            ioDepth = 16
        }
    }

    targets {
        agent("rpi4-node-01")
        agent("rpi5-node-01")
    }

    execution {
        mode = "sequential"
        repetitions = 3
        cooldown = 15
    }
}
