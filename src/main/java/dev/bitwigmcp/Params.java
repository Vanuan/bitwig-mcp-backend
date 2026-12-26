package dev.bitwigmcp;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

final class Params {
    private final Map<String, Object> values = new LinkedHashMap<>();

    static Params from(HttpExchange ex) throws IOException {
        Params p = new Params();
        String query = ex.getRequestURI().getRawQuery();
        if (query != null && !query.isEmpty()) p.parseForm(query);
        if ("POST".equalsIgnoreCase(ex.getRequestMethod())) {
            byte[] raw = ex.getRequestBody().readAllBytes();
            if (raw.length > 0) {
                String body = new String(raw, StandardCharsets.UTF_8).trim();
                if (body.startsWith("{")) p.parseJsonObject(body);
                else if (!body.isEmpty()) p.parseForm(body);
            }
        }
        return p;
    }

    static Map<String, Object> requestMap(HttpExchange ex) throws IOException {
        Map<String, Object> out = new LinkedHashMap<>();
        String query = ex.getRequestURI().getRawQuery();
        if (query != null && !query.isEmpty()) {
            Params p = new Params();
            p.parseForm(query);
            out.putAll(p.values);
        }
        String method = ex.getRequestMethod();
        if ("POST".equalsIgnoreCase(method) || "PUT".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method)) {
            byte[] raw = ex.getRequestBody().readAllBytes();
            if (raw.length > 0) {
                String body = new String(raw, StandardCharsets.UTF_8).trim();
                if (body.startsWith("{")) {
                    out.putAll(MiniJson.asObject(MiniJson.parse(body)));
                } else if (!body.isEmpty()) {
                    Params p = new Params();
                    p.parseForm(body);
                    out.putAll(p.values);
                }
            }
        }
        return out;
    }

    private void parseForm(String s) {
        for (String pair : s.split("&")) {
            if (pair.isEmpty()) continue;
            int i = pair.indexOf('=');
            String k = i >= 0 ? pair.substring(0, i) : pair;
            String v = i >= 0 ? pair.substring(i + 1) : "";
            values.put(decode(k), decode(v));
        }
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    private void parseJsonObject(String s) {
        int[] idx = {0};
        skipWs(s, idx);
        expect(s, idx, '{');
        skipWs(s, idx);
        if (idx[0] < s.length() && s.charAt(idx[0]) == '}') return;
        while (idx[0] < s.length()) {
            skipWs(s, idx);
            String key = parseString(s, idx);
            skipWs(s, idx);
            expect(s, idx, ':');
            skipWs(s, idx);
            values.put(key, parseValue(s, idx));
            skipWs(s, idx);
            if (idx[0] >= s.length()) break;
            char c = s.charAt(idx[0]++);
            if (c == '}') break;
            if (c != ',') throw new IllegalArgumentException("expected , or } in JSON object");
        }
    }

    private static Object parseValue(String s, int[] idx) {
        char c = s.charAt(idx[0]);
        if (c == '"') return parseString(s, idx);
        if (s.startsWith("true", idx[0])) { idx[0] += 4; return Boolean.TRUE; }
        if (s.startsWith("false", idx[0])) { idx[0] += 5; return Boolean.FALSE; }
        if (s.startsWith("null", idx[0])) { idx[0] += 4; return null; }
        int start = idx[0];
        while (idx[0] < s.length() && "-+.eE0123456789".indexOf(s.charAt(idx[0])) >= 0) idx[0]++;
        if (start == idx[0]) throw new IllegalArgumentException("unsupported JSON value at " + idx[0]);
        String num = s.substring(start, idx[0]);
        if (num.indexOf('.') >= 0 || num.indexOf('e') >= 0 || num.indexOf('E') >= 0) return Double.parseDouble(num);
        return Long.parseLong(num);
    }

    private static String parseString(String s, int[] idx) {
        expect(s, idx, '"');
        StringBuilder sb = new StringBuilder();
        while (idx[0] < s.length()) {
            char c = s.charAt(idx[0]++);
            if (c == '"') return sb.toString();
            if (c != '\\') { sb.append(c); continue; }
            if (idx[0] >= s.length()) break;
            char e = s.charAt(idx[0]++);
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
                    String hex = s.substring(idx[0], Math.min(s.length(), idx[0] + 4));
                    sb.append((char) Integer.parseInt(hex, 16));
                    idx[0] += 4;
                }
                default -> sb.append(e);
            }
        }
        throw new IllegalArgumentException("unterminated JSON string");
    }

    private static void skipWs(String s, int[] idx) {
        while (idx[0] < s.length() && Character.isWhitespace(s.charAt(idx[0]))) idx[0]++;
    }

    private static void expect(String s, int[] idx, char c) {
        if (idx[0] >= s.length() || s.charAt(idx[0]) != c) throw new IllegalArgumentException("expected '" + c + "' at " + idx[0]);
        idx[0]++;
    }

    boolean has(String key) {
        return values.containsKey(key);
    }

    String getString(String key, String def) {
        Object v = values.get(key);
        return v == null ? def : String.valueOf(v);
    }

    int getInt(String key, int def) {
        Object v = values.get(key);
        if (v == null) return def;
        if (v instanceof Number n) return n.intValue();
        return (int) Math.round(Double.parseDouble(v.toString().trim()));
    }

    double getDouble(String key, double def) {
        Object v = values.get(key);
        if (v == null) return def;
        if (v instanceof Number n) return n.doubleValue();
        return Double.parseDouble(v.toString().trim());
    }

    boolean getBool(String key, boolean def) {
        Object v = values.get(key);
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        String s = v.toString().trim();
        return s.equalsIgnoreCase("true") || s.equals("1") || s.equalsIgnoreCase("yes");
    }
}
