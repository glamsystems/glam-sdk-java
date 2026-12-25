package systems.glam.services.tests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/// Reads one JSON document as RFC 8259 has it and throws on anything else. json-iterator reads fields
/// on demand, so it does not notice a missing brace or a trailing comma behind the last field it is
/// asked for. Numbers are kept as text.
public final class StrictJson {

  private static final Pattern TOKEN = Pattern.compile("""
      [ \\t\\r\\n]*([{}\\[\\],:]|true|false|null|-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?\
      |"(?:[^"\\\\\\x00-\\x1f]|\\\\["\\\\/bfnrt]|\\\\u[0-9a-fA-F]{4})*+")[ \\t\\r\\n]*""");

  private final List<String> tokens = new ArrayList<>();
  private int next;

  private StrictJson(final String json) {
    final var matcher = TOKEN.matcher(json);
    int from = 0;
    for (; from < json.length() && matcher.find(from) && matcher.start() == from; from = matcher.end()) {
      tokens.add(matcher.group(1));
    }
    if (from != json.length()) {
      throw new IllegalArgumentException("not JSON at " + from + ": " + json);
    }
  }

  /// The members of a JSON object: maps, lists, and strings with their quotes and escapes as written.
  public static Map<String, Object> parseObject(final String json) {
    final var reader = new StrictJson(json);
    try {
      reader.expect("{");
      final var object = reader.object();
      if (reader.next == reader.tokens.size()) {
        return object;
      }
    } catch (final IllegalArgumentException | IndexOutOfBoundsException e) {
      throw new IllegalArgumentException("not one JSON object: " + json, e);
    }
    throw new IllegalArgumentException("more than one JSON object: " + json);
  }

  private String take() {
    return tokens.get(next++);
  }

  private void expect(final String token) {
    final var taken = take();
    if (!token.equals(taken)) {
      throw new IllegalArgumentException("expected " + token + " but was " + taken);
    }
  }

  private boolean another(final String end) {
    final var taken = take();
    if (!end.equals(taken) && !",".equals(taken)) {
      throw new IllegalArgumentException("expected , or " + end + " but was " + taken);
    }
    return ",".equals(taken);
  }

  private Map<String, Object> object() {
    final var members = new LinkedHashMap<String, Object>();
    if ("}".equals(tokens.get(next))) {
      ++next;
      return members;
    }
    do {
      final var name = take();
      if (name.charAt(0) != '"') {
        throw new IllegalArgumentException("expected a name but was " + name);
      }
      expect(":");
      if (members.put(name.substring(1, name.length() - 1), value()) != null) {
        throw new IllegalArgumentException(name + " is written twice");
      }
    } while (another("}"));
    return members;
  }

  private List<Object> array() {
    final var elements = new ArrayList<>();
    if ("]".equals(tokens.get(next))) {
      ++next;
      return elements;
    }
    do {
      elements.add(value());
    } while (another("]"));
    return elements;
  }

  private Object value() {
    final var token = take();
    return switch (token) {
      case "{" -> object();
      case "[" -> array();
      case "}", "]", ",", ":" -> throw new IllegalArgumentException("expected a value but was " + token);
      default -> token;
    };
  }
}
