// TCP throughput from each Pi to a server agent started with:
//   dbo agent --id x86-server --iperf-server
// The controller resolves target_agent to that agent's address and iperf3 port.
// One iperf3 server handles one test at a time, so this runs sequentially.
experiment("network-throughput") {
    description = "TCP upload throughput to the x86 server, 4 streams"

    benchmark {
        type = "network"
        duration = 20
        parameters {
            target_agent = "x86-server"
            protocol = "tcp"
            streams = 4
            direction = "upload"
        }
    }

    targets {
        agent("rpi4-node-01")
        agent("rpi5-node-01")
    }

    execution {
        mode = "sequential"
        repetitions = 3
        cooldown = 5
    }
}
