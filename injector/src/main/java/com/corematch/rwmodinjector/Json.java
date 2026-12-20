package com.corematch.rwmodinjector;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Minimal dependency-free JSON parser and serializer for control-plane data.
 */
public final class Json {

    private static final Pattern NUMBER = Pattern.compile(
            "-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");

    private final String s;
    private int i;

    private Json(String s) {
        this.s = s;
    }

    public static Object parse(String text) {
        Json p = new Json(text);
        p.ws();
        Object v = p.value(0);
        p.ws();
        if (p.i != p.s.length()) {
            throw new IllegalArgumentException("trailing JSON content at " + p.i);
        }
        return v;
    }

    public static String stringify(Object value) {
        StringBuilder out = new StringBuilder();
        writeValue(out, value);
        return out.toString();
    }

    private static void writeValue(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String) {
            writeString(out, (String) value);
        } else if (value instanceof Number || value instanceof Boolean) {
            String scalar = value.toString();
            if (value instanceof Number && !NUMBER.matcher(scalar).matches()) {
                throw new IllegalArgumentException("invalid JSON number: " + scalar);
            }
            out.append(scalar);
        } else if (value instanceof Map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                if (!(entry.getKey() instanceof String)) {
                    throw new IllegalArgumentException("JSON object key is not a string");
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(out, (String) entry.getKey());
                out.append(':');
                writeValue(out, entry.getValue());
            }
            out.append('}');
        } else if (value instanceof List) {
            out.append('[');
            boolean first = true;
            for (Object item : (List<?>) value) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeValue(out, item);
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException("unsupported JSON value: " + typeName(value));
        }
    }

    private static void writeString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\b': out.append("\\b"); break;
                case '\f': out.append("\\f"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        out.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int pad = hex.length(); pad < 4; pad++) {
                            out.append('0');
                        }
                        out.append(hex);
                    } else {
                        out.append(c);
                    }
            }
        }
        out.append('"');
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object v) {
        if (v instanceof Map) {
            return (Map<String, Object>) v;
        }
        throw new IllegalArgumentException("expected JSON object, got " + typeName(v));
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object v) {
        if (v instanceof List) {
            return (List<Object>) v;
        }
        throw new IllegalArgumentException("expected JSON array, got " + typeName(v));
    }

    public static String asString(Object v) {
        if (v instanceof String) {
            return (String) v;
        }
        throw new IllegalArgumentException("expected JSON string, got " + typeName(v));
    }

    public static long asLong(Object v) {
        if (v instanceof Long) {
            return (Long) v;
        }
        throw new IllegalArgumentException("expected JSON number, got " + typeName(v));
    }

    public static boolean asBoolean(Object v) {
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        throw new IllegalArgumentException("expected JSON boolean, got " + typeName(v));
    }

    private static String typeName(Object v) {
        return v == null ? "null" : v.getClass().getSimpleName();
    }

    private Object value(int depth) {
        if (depth > 64) {
            throw new IllegalArgumentException("JSON nesting limit exceeded");
        }
        if (i >= s.length()) {
            throw new IllegalArgumentException("unexpected end of JSON");
        }
        char c = s.charAt(i);
        switch (c) {
            case '{':
                return object(depth);
            case '[':
                return array(depth);
            case '"':
                return string();
            case 't':
                expect("true");
                return Boolean.TRUE;
            case 'f':
                expect("false");
                return Boolean.FALSE;
            case 'n':
                expect("null");
                return null;
            default:
                return number();
        }
    }

    private Map<String, Object> object(int depth) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        i++; // {
        ws();
        if (peek() == '}') {
            i++;
            return m;
        }
        while (true) {
            ws();
            String key = string();
            ws();
            if (s.charAt(i) != ':') {
                throw new IllegalArgumentException("expected ':' at " + i);
            }
            i++;
            ws();
            if (m.containsKey(key)) {
                throw new IllegalArgumentException("duplicate JSON property '" + key + "'");
            }
            m.put(key, value(depth + 1));
            ws();
            char c = s.charAt(i);
            if (c == ',') {
                i++;
                continue;
            }
            if (c == '}') {
                i++;
                return m;
            }
            throw new IllegalArgumentException("expected ',' or '}' at " + i);
        }
    }

    private List<Object> array(int depth) {
        List<Object> list = new ArrayList<Object>();
        i++; // [
        ws();
        if (peek() == ']') {
            i++;
            return list;
        }
        while (true) {
            ws();
            list.add(value(depth + 1));
            ws();
            char c = s.charAt(i);
            if (c == ',') {
                i++;
                continue;
            }
            if (c == ']') {
                i++;
                return list;
            }
            throw new IllegalArgumentException("expected ',' or ']' at " + i);
        }
    }

    private String string() {
        if (s.charAt(i) != '"') {
            throw new IllegalArgumentException("expected string at " + i);
        }
        i++;
        StringBuilder sb = new StringBuilder();
        while (true) {
            if (i >= s.length()) {
                throw new IllegalArgumentException("unterminated JSON string");
            }
            char c = s.charAt(i++);
            if (c == '"') {
                return sb.toString();
            }
            if (c == '\\') {
                char e = s.charAt(i++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u': {
                        char decoded = unicodeEscape();
                        if (Character.isHighSurrogate(decoded)) {
                            if (i + 2 > s.length() || s.charAt(i) != '\\' || s.charAt(i + 1) != 'u') {
                                throw new IllegalArgumentException("unpaired high surrogate in JSON string");
                            }
                            i += 2;
                            char low = unicodeEscape();
                            if (!Character.isLowSurrogate(low)) {
                                throw new IllegalArgumentException("invalid surrogate pair in JSON string");
                            }
                            sb.append(decoded).append(low);
                        } else if (Character.isLowSurrogate(decoded)) {
                            throw new IllegalArgumentException("unpaired low surrogate in JSON string");
                        } else {
                            sb.append(decoded);
                        }
                        break;
                    }
                    default:
                        throw new IllegalArgumentException("bad escape at " + i);
                }
            } else {
                if (c < 0x20) {
                    throw new IllegalArgumentException("invalid character in JSON string at " + (i - 1));
                }
                if (Character.isHighSurrogate(c)) {
                    if (i >= s.length() || !Character.isLowSurrogate(s.charAt(i))) {
                        throw new IllegalArgumentException("unpaired high surrogate in JSON string");
                    }
                    sb.append(c).append(s.charAt(i++));
                } else if (Character.isLowSurrogate(c)) {
                    throw new IllegalArgumentException("unpaired low surrogate in JSON string");
                } else {
                    sb.append(c);
                }
            }
        }
    }

    private char unicodeEscape() {
        if (i + 4 > s.length()) {
            throw new IllegalArgumentException("incomplete Unicode escape");
        }
        try {
            char decoded = (char) Integer.parseInt(s.substring(i, i + 4), 16);
            i += 4;
            return decoded;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("invalid Unicode escape at " + i);
        }
    }

    private Object number() {
        int start = i;
        while (i < s.length() && ",]} \t\r\n".indexOf(s.charAt(i)) < 0) {
            i++;
        }
        String num = s.substring(start, i);
        if (!NUMBER.matcher(num).matches()) {
            throw new IllegalArgumentException("bad number '" + num + "' at " + start);
        }
        try {
            if (num.indexOf('.') < 0 && num.indexOf('e') < 0 && num.indexOf('E') < 0) {
                return Long.valueOf(num);
            }
            double parsed = Double.parseDouble(num);
            if (Double.isInfinite(parsed) || Double.isNaN(parsed)) {
                throw new NumberFormatException("number out of range");
            }
            return Double.valueOf(parsed);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("bad number '" + num + "' at " + start);
        }
    }

    private void expect(String word) {
        if (!s.startsWith(word, i)) {
            throw new IllegalArgumentException("expected '" + word + "' at " + i);
        }
        i += word.length();
    }

    private char peek() {
        return s.charAt(i);
    }

    private void ws() {
        while (i < s.length() && " \t\r\n".indexOf(s.charAt(i)) >= 0) {
            i++;
        }
    }
}
