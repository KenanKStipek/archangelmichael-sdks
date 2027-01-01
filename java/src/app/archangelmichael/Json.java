package app.archangelmichael;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A small reader and writer of JSON, since Java has none. It reads a text into {@link Members}, List, String, Boolean,
 * Long (a whole number), Double and null, and nothing that isn't JSON.
 */
final class Json {
    /** It isn't JSON, or not what the contract says. It says nothing, so that it can't quote the text. */
    static final class Wrong extends RuntimeException {
        private static final long serialVersionUID = 1;
    }

    /** An object, which also knows how it was written. */
    static final class Members extends LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1;
        private final transient String all;
        private final int start;
        private int end;
        private String name; // of the member that is being read

        private Members(String all, int start) {
            this.all = all;
            this.start = start;
        }

        String written() {
            return all.substring(start, end);
        }

        /** Throws if there is none of this name, or one of another kind. */
        <T> T get(String name, Class<T> kind) {
            Object member = get(name);
            if (!kind.isInstance(member)) throw new Wrong();
            return kind.cast(member);
        }

        /** Throws if there is none of this name, or one that says something. Gives null. */
        <T> T expectNull(String name) {
            if (!containsKey(name) || get(name) != null) throw new Wrong();
            return null;
        }

        /** Where something stands: a whole number from 0. */
        int place(String name) {
            long place = get(name, Long.class);
            if (place < 0 || place > Integer.MAX_VALUE) throw new Wrong();
            return (int) place;
        }

        <T> List<T> list(String name, Class<T> kind) {
            List<T> all = new ArrayList<>();
            for (Object item : get(name, List.class)) {
                if (!kind.isInstance(item)) throw new Wrong();
                all.add(kind.cast(item));
            }
            return all;
        }
    }

    private final String text;
    private int at;

    private Json(String text) {
        this.text = text;
    }

    /** What stands in the text, or {@link Wrong}. */
    static Object read(String text) {
        Json json = new Json(text);
        Object value = json.value();
        json.next();
        if (json.at < text.length()) throw new Wrong(); // more behind it
        return value;
    }

    /** The next character that isn't a space, without taking it; at the end one that begins nothing. */
    private char next() {
        while (at < text.length() && " \t\r\n".indexOf(text.charAt(at)) >= 0) at++;
        return at < text.length() ? text.charAt(at) : 0;
    }

    private boolean takes(char wanted) {
        if (next() != wanted) return false;
        at++;
        return true;
    }

    private void expect(char wanted) {
        if (!takes(wanted)) throw new Wrong();
    }

    /** Doesn't call itself, or a text that is deep enough would end the thread's stack. */
    private Object value() {
        Deque<Object> open = new ArrayDeque<>();
        while (true) {
            Object done;
            char first = next();
            if (first == '{') {
                Members members = new Members(text, at++);
                if (!takes('}')) {
                    members.name = name();
                    open.push(members);
                    continue;
                }
                members.end = at;
                done = members;
            } else if (first == '[') {
                at++;
                List<Object> list = new ArrayList<>();
                if (!takes(']')) {
                    open.push(list);
                    continue;
                }
                done = list;
            } else {
                done = single(first);
            }
            // It goes into what is open, which may be done with it too.
            while (true) {
                if (open.isEmpty()) return done;
                if (open.peek() instanceof Members) {
                    Members members = (Members) open.peek();
                    members.put(members.name, done);
                    if (takes(',')) {
                        members.name = name();
                        break;
                    }
                    expect('}');
                    members.end = at;
                } else {
                    @SuppressWarnings("unchecked")
                    List<Object> list = (List<Object>) open.peek();
                    list.add(done);
                    if (takes(',')) break;
                    expect(']');
                }
                done = open.pop();
            }
        }
    }

    private String name() {
        if (next() != '"') throw new Wrong();
        String name = string();
        expect(':');
        return name;
    }

    private Object single(char first) {
        switch (first) {
            case '"':
                return string();
            case 't':
                return word("true", true);
            case 'f':
                return word("false", false);
            case 'n':
                return word("null", null);
            default:
                return number();
        }
    }

    private Object word(String word, Object means) {
        if (!text.startsWith(word, at)) throw new Wrong();
        at += word.length();
        return means;
    }

    private Object number() {
        int start = at;
        if (at < text.length() && text.charAt(at) == '-') at++;
        int first = at;
        if (digits() > 1 && text.charAt(first) == '0') throw new Wrong();
        int whole = at;
        if (at < text.length() && text.charAt(at) == '.') {
            at++;
            digits();
        }
        if (at < text.length() && "eE".indexOf(text.charAt(at)) >= 0) {
            at++;
            if (at < text.length() && "+-".indexOf(text.charAt(at)) >= 0) at++;
            digits();
        }
        String number = text.substring(start, at);
        if (at == whole && number.length() < 19) return Long.valueOf(number);
        return Double.valueOf(number);
    }

    /** Takes at least one, and gives how many. */
    private int digits() {
        int start = at;
        while (at < text.length() && text.charAt(at) >= '0' && text.charAt(at) <= '9') at++;
        if (at == start) throw new Wrong();
        return at - start;
    }

    private String string() {
        StringBuilder string = new StringBuilder();
        for (at++; at < text.length(); at++) {
            char c = text.charAt(at);
            if (c == '"') {
                at++;
                return string.toString();
            }
            if (c < ' ') throw new Wrong();
            string.append(c == '\\' ? escaped() : c);
        }
        throw new Wrong();
    }

    /** What stands behind a backslash. Ends at its last character. */
    private char escaped() {
        if (++at >= text.length()) throw new Wrong();
        char c = text.charAt(at);
        int plain = "\"\\/bfnrt".indexOf(c);
        if (plain >= 0) return "\"\\/\b\f\n\r\t".charAt(plain);
        if (c != 'u' || at + 4 >= text.length()) throw new Wrong();
        int code = 0;
        for (int i = 0; i < 4; i++) {
            char hex = text.charAt(++at);
            int digit = hex < 128 ? Character.digit(hex, 16) : -1; // digits of other alphabets count for it too
            if (digit < 0) throw new Wrong();
            code = code * 16 + digit;
        }
        return (char) code;
    }

    static boolean isJson(String text) {
        try {
            read(text);
            return true;
        } catch (Wrong e) {
            return false;
        }
    }

    /** The JSON with each string in it changed; a string that stays the same stays as it is written. */
    static String changeStrings(String json, UnaryOperator<String> change) {
        StringBuilder all = new StringBuilder();
        int done = 0;
        for (int start; (start = json.indexOf('"', done)) >= 0; ) {
            int end = start + 1;
            while (json.charAt(end) != '"') end += json.charAt(end) == '\\' ? 2 : 1;
            String written = json.substring(start, ++end);
            String text = (String) read(written);
            String changed = change.apply(text);
            all.append(json, done, start).append(changed.equals(text) ? written : quoted(valid(changed)));
            done = end;
        }
        return all.append(json, done, json.length()).toString();
    }

    /** A text as a string of JSON. Letters stay letters: as numbers they would take six bytes for two. */
    static String quoted(String text) {
        StringBuilder quoted = new StringBuilder(text.length() + 2).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int special = "\"\\\n\r\t".indexOf(c);
            if (special >= 0) quoted.append('\\').append("\"\\nrt".charAt(special));
            else if (c < ' ') quoted.append(String.format("\\u%04x", (int) c));
            else quoted.append(c);
        }
        return quoted.append('"').toString();
    }

    /** Half a character, as a cut emoji leaves one, becomes U+FFFD: it can't be sent. */
    static String valid(String text) {
        StringBuilder valid = new StringBuilder(text.length());
        text.codePoints().forEach(c -> valid.appendCodePoint(c >= 0xd800 && c <= 0xdfff ? 0xfffd : c));
        return valid.toString();
    }
}
