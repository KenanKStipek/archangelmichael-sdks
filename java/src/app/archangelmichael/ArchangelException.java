package app.archangelmichael;

import java.util.Arrays;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The one error. Never a text, a value or the key in it. */
public final class ArchangelException extends RuntimeException {
    private static final long serialVersionUID = 1;

    private static final String TOO_MUCH =
            "Cut the long text into several messages and check them in one list: this is too much at once";
    private static final Map<String, String> SAYS = Map.ofEntries(
            Map.entry("unauthorized", "The service doesn't know this key"),
            Map.entry("plan_required", "The account has no plan and no trial"),
            Map.entry("hosted_paused", "The account's trial is used up, or its plan has ended"),
            Map.entry("scope_missing", "This key may not check texts: make one in the console that may"),
            Map.entry("known_too_large", "More names than one chat may have: leave that message out of the chat"),
            Map.entry("body_too_large", TOO_MUCH),
            Map.entry("too_many_messages", TOO_MUCH),
            Map.entry("text_too_long", "Take a live key: one for testing checks short texts only"),
            Map.entry("sdk_outdated", "This version of the SDK has a mistake: install the newest"),
            Map.entry("rate_limited", "Too many checks: wait, and try again"),
            Map.entry("http_error", "This wasn't an answer of the service's"));

    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_]{0,39}");
    private static final Pattern FIELD =
            Pattern.compile("(messages|known)(\\[[0-9]{1,6}\\])?(\\.[A-Za-z0-9_-]{1,40})?");
    private static final Pattern NUMBER = Pattern.compile("[0-9]+(?=\\])");
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final String code;
    private final int status;
    private final String id;
    private final String field;

    /** For your own tests: the SDK makes these itself. */
    public ArchangelException(String code, String sentence, int status, String id, String field) {
        super(sentence + " (" + joined(code, status == 0 ? "" : "HTTP " + status, id) + ")");
        this.code = code;
        this.status = status;
        this.id = id;
        this.field = field;
    }

    /** What went wrong, for your program: {@code refused}, {@code timeout}, {@code rate_limited} … */
    public String code() {
        return code;
    }

    /** The HTTP status of the answer; 0 if there was none. */
    public int status() {
        return status;
    }

    /** The id of the check, to name when you write to us; empty if there is none. */
    public String id() {
        return id;
    }

    /**
     * What it is about, as {@code messages[3].content}, numbered as in the list that you gave to this check; or empty.
     */
    public String field() {
        return field;
    }

    static ArchangelException of(String code, String sentence) {
        return new ArchangelException(code, sentence, 0, "", "");
    }

    static ArchangelException wrong(String field, String sentence) {
        return new ArchangelException("invalid_request", sentence, 0, "", field);
    }

    /**
     * What the service said instead of a finished check. Its own words aren't passed on, since they could repeat the
     * text: only what has the form of a code, a place, a number or an id.
     */
    static ArchangelException of(int status, Object body, String idOfHeader, int skipped) {
        String said = matching(member(body, "code"), CODE);
        String code = said.isEmpty() ? "http_error" : said;
        // Messages that weren't sent again count too: the program's list has them.
        String field = NUMBER.matcher(matching(member(body, "field"), FIELD))
                .replaceAll(n -> String.valueOf(Integer.parseInt(n.group()) + skipped));
        String limit = member(body, "limit") instanceof Long ? "at most " + member(body, "limit") : "";
        String id = idOf(body).isEmpty() ? matching(idOfHeader, ID) : idOf(body);
        String says = SAYS.getOrDefault(code, "The text was not checked");
        return new ArchangelException(code, joined(says, field, limit), status, id, field);
    }

    /** The service says 413 and hangs up while a large text is still being sent, so its answer is often lost. */
    static ArchangelException tooLarge() {
        return of("body_too_large", TOO_MUCH);
    }

    static ArchangelException badAnswer(String id) {
        return new ArchangelException("bad_answer", "The answer isn't a finished check", 200, matching(id, ID), "");
    }

    static String idOf(Object body) {
        return matching(member(body, "id"), ID);
    }

    private static Object member(Object body, String name) {
        return body instanceof Json.Members ? ((Json.Members) body).get(name) : null;
    }

    private static String matching(Object text, Pattern form) {
        return text instanceof String && form.matcher((String) text).matches() ? (String) text : "";
    }

    private static String joined(String... parts) {
        return Arrays.stream(parts).filter(part -> !part.isEmpty()).collect(Collectors.joining(", "));
    }
}
