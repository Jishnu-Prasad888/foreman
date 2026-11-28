package dbo.common

import groovy.json.JsonGenerator
import groovy.json.JsonOutput
import groovy.json.JsonSlurper

import java.time.Instant

/** JSON (de)serialization for results and other wire types. */
final class Json {
    private static final JsonGenerator GENERATOR = new JsonGenerator.Options()
        .addConverter(Instant) { Instant i -> i.toString() }
        .addConverter(Enum) { Enum en -> en.name() }
        .build()

    private Json() {}

    static String write(Object value, boolean pretty = true) {
        Object v = value instanceof BenchmarkResult ? value.toMap() : value
        String json = GENERATOR.toJson(v)
        pretty ? JsonOutput.prettyPrint(json) : json
    }

    static Object parse(String text) {
        new JsonSlurper().parseText(text)
    }

    static BenchmarkResult readResult(String text) {
        BenchmarkResult.fromMap(parse(text) as Map)
    }
}
