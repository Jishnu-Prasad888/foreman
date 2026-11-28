package dbo.benchmark

class BenchmarkValidationException extends RuntimeException {
    final List<String> problems

    BenchmarkValidationException(List<String> problems) {
        super('Invalid benchmark configuration: ' + problems.join('; '))
        this.problems = problems.asImmutable()
    }
}
