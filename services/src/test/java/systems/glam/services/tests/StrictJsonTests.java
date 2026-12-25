package systems.glam.services.tests;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// The reader decides whether a log event is JSON, so it must refuse what json-iterator lets pass.
final class StrictJsonTests {

  @Test
  void aDocumentIsReadWithItsNesting() {
    assertEquals(
        Map.of("a", Map.of("b", List.of("1", "-2.5e+3", "true", "null")), "c", "\"x\\\"\\u00e9 }\"", "d", Map.of(), "e", List.of()),
        StrictJson.parseObject("""
            {"a": {"b": [1, -2.5e+3, true, null]}, "c": "x\\"\\u00e9 }", "d": {}, "e": [ ]}
            """)
    );
  }

  @Test
  void whatIsNotOneObjectIsRefused() {
    for (final var json : List.of(
        "", " ", "[]", "1", "{", "{\"a\": 1", "{\"a\": {\"b\": 1}", "{\"a\": 1,}", "{,}", "{\"a\": 1}}", "{\"a\": 1} {}",
        "{\"a\" 1}", "{\"a\": }", "{\"a\"}", "{a: 1}", "{1: 1}", "{\"a\": x}", "{\"a\": 01}", "{\"a\": 1 2}", "{\"a\": [1,]}",
        "{\"a\": [1}", "{\"a\": \"b}", "{\"a\": \"\n\"}", "{\"a\": \"\\x\"}", "{\"a\": 1, \"a\": 2}", "{\"a\": 1 \"b\": 2}", "{'a': 1}"
    )) {
      assertThrows(IllegalArgumentException.class, () -> StrictJson.parseObject(json), json);
    }
  }
}
