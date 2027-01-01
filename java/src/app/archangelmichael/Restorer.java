package app.archangelmichael;

import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Puts the values back in one pass: what was put in isn't looked at again. The text may come in parts, cut between words.
 */
final class Restorer {
    // A word, or before it an escape that code has in a text (`\nEMAIL_1`, `%20EMAIL_1`), whose letters aren't the word's.
    private static final Pattern FINDS =
            Pattern.compile("\\\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[A-Za-z0-9_]+");
    private static final Pattern UNDERSCORES = Pattern.compile("\\A_{1,3}|_{1,3}\\z");

    // Nothing but one fence, as most AIs write JSON.
    private static final Pattern FENCE = Pattern.compile(
            "[ \\t\\r\\n]*```(?:[Jj][Ss][Oo][Nn])?\\r?\\n(.*)```[ \\t\\r\\n]*", Pattern.DOTALL);
    private static final Pattern LOOKS_LIKE_JSON = Pattern.compile("[ \\t\\r\\n]*[{\\[]");

    /** No name is as long as this, with an escape before it and three underscores on each side. */
    private static final int LONGEST = 300;

    interface ValueOf {
        /** The value for a name, which stands in a web address or in its query or not; null: leave the name. */
        String get(String name, boolean inAddress, boolean inQuery);
    }

    private final ValueOf valueOf;
    // An address begins at http:, https: or a // without a : before it, and ends with the next character up to the space. But
    // if a sign stands right before it, as in <https://…> and "https://…", it goes on to the one that closes it, or to the
    // end of the line. One can stand in another.
    private boolean isInPlain; // in one that ends with the next space
    private int awaited; // the signs that others go on to
    private int place; // see placeBehind
    private String last = " "; // the three characters before, since `\"//` can come in four pieces

    private Restorer(ValueOf valueOf) {
        this.valueOf = valueOf;
    }

    /**
     * The text with the values back in it. In a JSON object or list, also one in a code fence, they are written as JSON.
     */
    static String putBack(String text, ValueOf valueOf) {
        Matcher fence = FENCE.matcher(text);
        String json = fence.matches() ? fence.group(1) : text;
        return LOOKS_LIKE_JSON.matcher(json).lookingAt() && Json.isJson(json)
                ? putBackInStrings(text, valueOf) // no quote stands outside of the JSON
                : putBackInText(text, valueOf);
    }

    static String putBackInText(String text, ValueOf valueOf) {
        return new Restorer(valueOf).next(text);
    }

    /** Any name of the kinds that these have, such as EMAIL. There are few: a look for each word takes much longer. */
    static Pattern namesLike(Set<String> names) {
        return Pattern.compile(names.stream()
                .map(name -> name.substring(0, name.lastIndexOf('_')))
                .distinct()
                .collect(Collectors.joining("|", "(?:", ")_[1-9][0-9]*")));
    }

    /**
     * Only to look into: the text with these values in it, whatever stands around their names. Null: it would be longer
     * than {@code most}.
     */
    static String withValues(String text, Pattern names, Map<String, String> values, int most) {
        long[] left = {most - text.length()};
        String whole = names.matcher(text).replaceAll(found -> {
            String value = values.getOrDefault(found.group(), "");
            left[0] -= value.length();
            return value.isEmpty() || left[0] < 0 ? found.group() : Matcher.quoteReplacement(value);
        });
        return left[0] < 0 ? null : whole;
    }

    /** The JSON that an AI wrote for a tool, with the values in its strings. */
    static String putBackInJson(String json, ValueOf valueOf) {
        if (json.isBlank()) return json;
        if (!Json.isJson(json)) throw ArchangelException.of("not_json", "The tool's input isn't JSON");
        return putBackInStrings(json, valueOf);
    }

    /** Each string is a text of its own. Everything else stays as it is written, long numbers too. */
    private static String putBackInStrings(String json, ValueOf valueOf) {
        return Json.changeStrings(json, text -> putBackInText(text, valueOf));
    }

    /** The same for a text in pieces. A piece is read when somebody asks for the next one. */
    static Stream<String> putBackInStream(Stream<String> pieces, ValueOf valueOf) {
        Spliterator<String> source = pieces.spliterator();
        Restorer restorer = new Restorer(valueOf);
        Spliterator<String> restored = new Spliterators.AbstractSpliterator<>(
                Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL) {
            private String held = "";

            @Override
            public boolean tryAdvance(Consumer<? super String> next) {
                String[] certain = {""};
                while (certain[0].isEmpty()) {
                    if (!source.tryAdvance(piece -> certain[0] = add(piece))) {
                        certain[0] = restorer.next(held);
                        held = "";
                        if (certain[0].isEmpty()) return false;
                    }
                }
                next.accept(certain[0]);
                return true;
            }

            /** What is certain now. A word at the end of a piece waits: it may go on in the next. */
            private String add(String piece) {
                held += piece;
                int word = held.length();
                while (word > 0 && isOfWord(held.charAt(word - 1))) word--;
                if (word > 0 && "\\%".indexOf(held.charAt(word - 1)) >= 0) word--; // or it is an escape
                // A longer word is no name, so its beginning passes as it is.
                int cut = Math.max(word, held.length() - LONGEST);
                String certain = restorer.next(held.substring(0, word)) + held.substring(word, cut);
                held = held.substring(cut);
                return certain;
            }
        };
        return StreamSupport.stream(restored, false).onClose(pieces::close);
    }

    private static boolean isOfWord(char c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_';
    }

    private boolean isInAddress() {
        return isInPlain || awaited != 0;
    }

    /** Whether a + is read as a space here. */
    private boolean isInQuery() {
        return place == 2 || place == 6;
    }

    private String next(String part) {
        String all = last + part;
        StringBuilder restored = new StringBuilder();
        int done = last.length();
        for (int at = done; at < all.length(); at++) {
            boolean wasInAddress = isInAddress();
            boolean wasInQuery = isInQuery();
            char c = all.charAt(at);
            if (c <= ' ') {
                isInPlain = false;
                place = 0;
                if (c == '\n' || c == '\r') awaited = 0;
            } else if (c == '>' || c == '"' || c == '\'') {
                awaited &= ~signAt(all, at, '>');
                place = 0;
            } else if (c == ':' || c == '/') {
                int begins = beginningAt(all, at);
                if (begins < 0) continue;
                awaited |= signAt(all, begins - 1, '<');
                if (awaited == 0) isInPlain = true;
                place = isInQuery() ? place : 1;
            } else if (!(c == ';' && all.startsWith("&amp", at - 4))) {
                place = placeBehind(c, place);
            }
            boolean isSame = isInAddress() == wasInAddress;
            if (isSame && isInQuery() == wasInQuery) continue;
            // Before a backslash that ends a query, since a name can stand behind it (`\nEMAIL_1`).
            int end = isSame ? at : at + 1;
            restored.append(put(all.substring(done, end), wasInAddress, wasInQuery));
            done = end;
        }
        restored.append(put(all.substring(done), isInAddress(), isInQuery()));
        last = all.substring(Math.max(0, all.length() - 3));
        return restored.toString();
    }

    /**
     * Where it goes on behind a letter. 0: in no address. 1: in one, before its {@code ?}. 2: in its query, before
     * the {@code =} of a field. 6: in that field's value. 3 and 4: before the {@code ?} and behind it, but a sign
     * came that can stand in an address and behind one, such as a comma. 5: the name of a field has begun that
     * leads back into the query with its {@code =}. Brackets and {@code $} belong to a field's name ({@code
     * filter[email]=}, {@code $filter=}), never to its value.
     */
    private static int placeBehind(char c, int place) {
        if (place == 0 || "\"'<>`\\".indexOf(c) >= 0) return 0;
        if (isOfWord(c) || "-.~:/#%@+".indexOf(c) >= 0) return place;
        if (c == '?') return place == 1 ? 2 : place == 3 || place == 4 ? 5 : place;
        if (c == '&') return place == 4 ? 5 : place == 6 ? 2 : place;
        if (c == '=') return place == 2 || place == 5 ? 6 : place;
        if ((c == '[' || c == '$') && (place == 2 || place == 5) || c == ']' && place == 5) return 5;
        return place == 1 || place == 3 ? 3 : 4;
    }

    /** Where the address begins that one can see at the : of http: or https:, or at the second / of //; or -1. */
    private static int beginningAt(String text, int at) {
        char before = at > 0 ? text.charAt(at - 1) : 0;
        if (text.charAt(at) == '/') return before == '/' && (at < 2 || text.charAt(at - 2) != ':') ? at - 1 : -1;
        int begins = before == 's' || before == 'S' ? at - 5 : at - 4;
        return text.regionMatches(true, begins, "http", 0, 4) ? begins : -1;
    }

    /** A bit for each kind of sign, 0 for none. One behind a backslash is a kind of its own, as in HTML in JSON. */
    private static int signAt(String text, int at, char bracket) {
        if (at < 0) return 0;
        char c = text.charAt(at);
        int sign = c == bracket ? 1 : c == '"' ? 2 : c == '\'' ? 4 : 0;
        return at > 0 && text.charAt(at - 1) == '\\' ? sign << 3 : sign;
    }

    private String put(String text, boolean inAddress, boolean inQuery) {
        return FINDS.matcher(text).replaceAll(found -> Matcher.quoteReplacement(one(found, inAddress, inQuery)));
    }

    private String one(MatchResult found, boolean inAddress, boolean inQuery) {
        String find = found.group();
        String name = UNDERSCORES.matcher(find).replaceAll(""); // Markdown's _EMAIL_1_
        String value = valueOf.get(name, inAddress, inQuery);
        return value == null ? find : find.replace(name, value);
    }
}
