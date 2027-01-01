package app.archangelmichael;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** What a chat knows: the value behind each name, and the JSON as it came, also with fields that are new. */
final class Known {
    private static final Pattern NAME = Pattern.compile("[A-Z][A-Z0-9_]*_[1-9][0-9]*");
    static final Known NOTHING = new Known("{\"values\":{},\"state\":\"\"}", Map.of());

    final String json;
    final Map<String, String> values;

    private Known(String json, Map<String, String> values) {
        this.json = json;
        this.values = values;
    }

    static boolean isName(String text) {
        return NAME.matcher(text).matches();
    }

    /** Throws {@link Json.Wrong} if it isn't what the contract says. */
    static Known of(Json.Members known) {
        known.get("state", String.class);
        Json.Members given = known.get("values", Json.Members.class);
        Map<String, String> values = new HashMap<>();
        for (String name : given.keySet()) {
            String value = given.get(name, String.class);
            if (!isName(name) || value.isEmpty()) throw new Json.Wrong();
            values.put(name, value);
        }
        return new Known(known.written(), values);
    }
}
