package dbo.benchmark

import dbo.common.Measurement
import dbo.common.RunStatus

/** What an adapter reports back; {@link BenchmarkRunner} wraps it into a full result. */
class AdapterOutput {
    List<String> command = []
    Integer exitCode
    RunStatus status = RunStatus.COMPLETED
    String errorMessage
    List<Measurement> measurements = []
    List<String> warnings = []
    String rawOutput
    /** Non-numeric facts about the run, e.g. the network path or the filesystem tested. */
    Map<String, Object> details = [:]
}
