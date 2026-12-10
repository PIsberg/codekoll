package io.codekoll.report;

/**
 * A strict JSON syntax check (RFC 8259) for the reporters' hand-written output, so a test fails on a
 * missing comma or an unescaped quote rather than on a substring that happens to be present. It
 * validates only; it builds no tree.
 */
final class JsonSyntax {

  private final String text;
  private int at;

  private JsonSyntax(String text) {
    this.text = text;
  }

  /** Throws IllegalArgumentException naming the offset of the first syntax error in {@code text}. */
  static void check(String text) {
    JsonSyntax parser = new JsonSyntax(text);
    parser.value();
    parser.space();
    if (parser.at != text.length()) {
      throw parser.error("trailing text");
    }
  }

  private void value() {
    space();
    if (at >= text.length()) {
      throw error("value expected");
    }
    char c = text.charAt(at);
    switch (c) {
      case '{' -> object();
      case '[' -> array();
      case '"' -> string();
      case 't' -> literal("true");
      case 'f' -> literal("false");
      case 'n' -> literal("null");
      default -> number();
    }
  }

  private void object() {
    at++;
    space();
    if (peek('}')) {
      at++;
      return;
    }
    while (true) {
      space();
      string();
      space();
      expect(':');
      value();
      space();
      if (peek(',')) {
        at++;
      } else {
        expect('}');
        return;
      }
    }
  }

  private void array() {
    at++;
    space();
    if (peek(']')) {
      at++;
      return;
    }
    while (true) {
      value();
      space();
      if (peek(',')) {
        at++;
      } else {
        expect(']');
        return;
      }
    }
  }

  private void string() {
    expect('"');
    while (at < text.length()) {
      char c = text.charAt(at++);
      if (c == '"') {
        return;
      }
      if (c < 0x20) {
        throw error("unescaped control character");
      }
      if (c == '\\') {
        if (at >= text.length()) {
          break;
        }
        char e = text.charAt(at++);
        if (e == 'u') {
          for (int i = 0; i < 4; i++) {
            if (at >= text.length() || Character.digit(text.charAt(at++), 16) < 0) {
              throw error("bad unicode escape");
            }
          }
        } else if ("\"\\/bfnrt".indexOf(e) < 0) {
          throw error("bad escape");
        }
      }
    }
    throw error("unterminated string");
  }

  private void number() {
    int start = at;
    if (peek('-')) {
      at++;
    }
    int digits = at;
    while (at < text.length() && Character.isDigit(text.charAt(at))) {
      at++;
    }
    if (at == digits || text.charAt(digits) == '0' && at - digits > 1) {
      at = start;
      throw error("value expected");
    }
  }

  private void literal(String word) {
    if (!text.startsWith(word, at)) {
      throw error(word + " expected");
    }
    at += word.length();
  }

  private void space() {
    while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) {
      at++;
    }
  }

  private boolean peek(char c) {
    return at < text.length() && text.charAt(at) == c;
  }

  private void expect(char c) {
    if (!peek(c)) {
      throw error("'" + c + "' expected");
    }
    at++;
  }

  private IllegalArgumentException error(String what) {
    return new IllegalArgumentException(what + " at offset " + at + ": "
        + text.substring(Math.max(0, at - 30), Math.min(text.length(), at + 30)));
  }
}
