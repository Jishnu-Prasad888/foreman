package dbo.dsl

/** Free-form tool parameters: any name is accepted; the agent's adapter validates them. */
class ParameterBag {
    Map<String, Object> values = new LinkedHashMap<>()

    void propertyMissing(String name, Object value) { values[name] = value }

    Object propertyMissing(String name) { values[name] }
}
