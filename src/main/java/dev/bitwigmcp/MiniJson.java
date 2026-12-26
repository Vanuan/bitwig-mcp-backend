package dev.bitwigmcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Minimal JSON parser for clip spec files (objects, arrays, strings, numbers, booleans, null). */
public final class MiniJson {
    private MiniJson() {}

    public static Object parse(String text) {
        Parser p = new Parser(text);
        p.skipWs();
        Object v = p.value();
        p.skipWs();
        if (!p.eof()) throw new IllegalArgumentException("trailing JSON content at " + p.pos);
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object o) {
        if (o instanceof Map<?, ?> m) return (Map<String, Object>) m;
        throw new IllegalArgumentException("expected JSON object");
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object o) {
        if (o instanceof List<?> l) return (List<Object>) l;
        throw new IllegalArgumentException("expected JSON array");
    }

    public static String asString(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    public static double asDouble(Object o, double def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.doubleValue();
        return Double.parseDouble(String.valueOf(o).trim());
    }

    public static int asInt(Object o, int def) {
        if (o == null) return def;
        if (o instanceof Number n) return n.intValue();
        return (int) Math.round(Double.parseDouble(String.valueOf(o).trim()));
    }

    public static boolean asBool(Object o, boolean def) {
        if (o == null) return def;
        if (o instanceof Boolean b) return b;
        String s = String.valueOf(o).trim();
        return s.equalsIgnoreCase("true") || s.equals("1");
    }

    private static final class Parser {
        final String s;
        int pos;

        Parser(String s) {
            this.s = s;
        }

        boolean eof() {
            return pos >= s.length();
        }

        void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        Object value() {
            skipWs();
            if (eof()) throw new IllegalArgumentException("unexpected end of JSON");
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        Map<String, Object> object() {
            Map<String, Object> out = new LinkedHashMap<>();
            pos++; // {
            skipWs();
            if (!eof() && s.charAt(pos) == '}') {
                pos++;
                return out;
            }
            while (!eof()) {
                skipWs();
                String key = string();
                skipWs();
                if (eof() || s.charAt(pos) != ':') throw new IllegalArgumentException("expected ':' in object");
                pos++;
                Object val = value();
                out.put(key, val);
                skipWs();
                if (!eof() && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (!eof() && s.charAt(pos) == '}') {
                    pos++;
                    return out;
                }
                throw new IllegalArgumentException("expected ',' or '}' in object");
            }
            throw new IllegalArgumentException("unterminated object");
        }

        List<Object> array() {
            List<Object> out = new ArrayList<>();
            pos++; // [
            skipWs();
            if (!eof() && s.charAt(pos) == ']') {
                pos++;
                return out;
            }
            while (!eof()) {
                out.add(value());
                skipWs();
                if (!eof() && s.charAt(pos) == ',') {
                    pos++;
                    continue;
                }
                if (!eof() && s.charAt(pos) == ']') {
                    pos++;
                    return out;
                }
                throw new IllegalArgumentException("expected ',' or ']' in array");
            }
            throw new IllegalArgumentException("unterminated array");
        }

        String string() {
            if (eof() || s.charAt(pos) != '"') throw new IllegalArgumentException("expected string at " + pos);
            pos++;
            StringBuilder sb = new StringBuilder();
            while (!eof()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
                if (eof()) break;
                char e = s.charAt(pos++);
                switch (e) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (pos + 4 > s.length()) throw new IllegalArgumentException("bad unicode escape");
                        sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> sb.append(e);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        Object literal(String word, Object value) {
            if (!s.startsWith(word, pos)) throw new IllegalArgumentException("unexpected token at " + pos);
            pos += word.length();
            return value;
        }

        Object number() {
            int start = pos;
            while (!eof() && "-+.eE0123456789".indexOf(s.charAt(pos)) >= 0) pos++;
            if (start == pos) throw new IllegalArgumentException("unexpected character '" + s.charAt(pos) + "' at " + pos);
            String num = s.substring(start, pos);
            if (num.indexOf('.') >= 0 || num.indexOf('e') >= 0 || num.indexOf('E') >= 0) return Double.parseDouble(num);
            return Long.parseLong(num);
        }
    }
}
