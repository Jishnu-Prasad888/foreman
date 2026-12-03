package dbo.reporting

import groovy.transform.Immutable

/** Descriptive statistics over repeated measurements (§11.1). */
@Immutable
class Stats {
    int n
    double mean
    double median
    double min
    double max
    /** Sample standard deviation (n-1); 0 for a single value. */
    double stddev
    double p90
    double p95
    double p99

    /** Coefficient of variation in percent; how noisy the repetitions were. */
    double getCvPercent() { mean == 0d ? 0d : 100d * stddev / Math.abs(mean) }

    static Stats of(Collection<? extends Number> values) {
        List<Double> v = values.findAll { it != null }.collect { it.doubleValue() }.sort()
        if (!v) return null
        int n = v.size()
        double mean = (v.sum() as double) / n
        double var = n > 1 ? (v.collect { (it - mean) * (it - mean) }.sum() as double) / (n - 1) : 0d
        new Stats(n, mean, percentile(v, 50), v.first(), v.last(), Math.sqrt(var),
                  percentile(v, 90), percentile(v, 95), percentile(v, 99))
    }

    /** Linear interpolation between closest ranks; {@code sorted} must be ascending. */
    static double percentile(List<Double> sorted, double p) {
        if (sorted.size() == 1) return sorted[0]
        double rank = (p / 100d) * (sorted.size() - 1)
        int lo = (int) Math.floor(rank)
        int hi = (int) Math.ceil(rank)
        sorted[lo] + (sorted[hi] - sorted[lo]) * (rank - lo)
    }

    Map<String, Object> toMap() {
        [n: n, mean: mean, median: median, min: min, max: max, stddev: stddev, cv_percent: cvPercent,
         p90: p90, p95: p95, p99: p99]
    }
}
