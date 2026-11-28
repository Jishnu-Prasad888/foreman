package dbo.benchmark

import dbo.common.Measurement
import dbo.common.RunStatus

/** What an adapter reports back; {@link BenchmarkRunner} wraps it into a full result. */
class AdapterOutput {
    String toolVersion
    List<String> command = []
    Integer exitCode
    RunStatus status = RunStatus.COMPLETED
    String errorMessage
    List<Measurement> measurements = []
    List<String> warnings = []
    String rawOutput
}
