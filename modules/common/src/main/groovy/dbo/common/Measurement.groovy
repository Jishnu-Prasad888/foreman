package dbo.common

import groovy.transform.Immutable

/**
 * One named numeric observation. Units are always explicit so results from
 * different tools are never compared without knowing what they mean.
 */
@Immutable
class Measurement {
    String name
    double value
    String unit
    /** Where the number came from, e.g. "stress-ng" or "procfs". */
    String source

    Map<String, Object> toMap() {
        [value: value, unit: unit, source: source]
    }

    static Measurement fromMap(String name, Map m) {
        new Measurement(name, (m.value as Number).doubleValue(), m.unit as String, m.source as String)
    }
}
