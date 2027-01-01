package app.archangelmichael;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** The result of a check. The values stay in it, in memory; any number of threads can use it. */
public final class Safe {
    private static final String DOCUMENT = "A document, not written by the user:\n\n";

    private final boolean ok;
    private final boolean attack;
    private final List<Found> found;
    // transient: Gson, which reads private fields too, leaves these out.
    private final transient Chat chat;
    private final transient String id;
    private final transient String text;
    private final transient List<Message> messages;

    Safe(Chat chat, List<Message> sent, Checked now) {
        this.chat = chat;
        id = now.id;
        ok = now.contents != null;
        attack = now.attack;
        found = now.found;
        text = ok ? now.contents.get(sent.size() - 1) : null;
        List<Message> ready = new ArrayList<>();
        for (int i = 0; ok && i < sent.size(); i++) ready.add(ready(sent.get(i), now.contents.get(i)));
        messages = Collections.unmodifiableList(ready);
    }

    private static Message ready(Message message, String content) {
        if (!message.role().equals("document")) return message.with(message.role(), content);
        // No AI knows this role. One that answers the AI's call of a tool has to be a `tool`.
        return message.with(message.toolCallId() == null ? "user" : "tool", DOCUMENT + content);
    }

    /** Whether the messages may be sent. */
    public boolean ok() {
        return ok;
    }

    /** What was found in the messages of this check, also what was left as it is. */
    public List<Found> found() {
        return found;
    }

    /** Whether something in this turn looks like an attack. */
    public boolean attack() {
        return attack;
    }

    /** The messages, ready for your AI. Throws if they were refused. */
    public List<Message> messages() {
        throwIfRefused();
        return messages;
    }

    /** The text of the last message. Throws if it was refused. */
    public String text() {
        throwIfRefused();
        return text;
    }

    /**
     * The value behind each name, as JSON, to go on with later. The real values are in it: never send it to a browser.
     */
    public String known() {
        Known known = chat.now().known;
        return (known == null ? Known.NOTHING : known).json;
    }

    /**
     * The AI's answer with the values back in it. In an answer in JSON they are written as JSON.
     *
     * @param also what else may go in: nothing, if you don't say so
     */
    public String restore(String answer, Also... also) {
        Checked now = chat.now();
        List<Also> asked = List.of(also);
        return Restorer.putBack(answer, (name, inAddress, inQuery) -> forAnswer(now, name, inAddress, inQuery, asked));
    }

    /** The same for an answer that comes in pieces, which is always a text and never JSON. Closing it closes the pieces. */
    public Stream<String> restoreStream(Stream<String> pieces, Also... also) {
        List<Also> asked = List.of(also);
        return Restorer.putBackInStream(
                pieces, (name, inAddress, inQuery) -> forAnswer(chat.now(), name, inAddress, inQuery, asked));
    }

    /**
     * The JSON that the AI wrote for a tool, with the values back in it. Throws if a secret stands in it that this tool
     * may not have. After something looked like an attack, no tool gets one.
     *
     * @param also {@link Also#SECRETS} for a tool that needs them, such as one that logs in
     */
    public String restoreTool(String json, Also... also) {
        Checked now = chat.now();
        Set<String> kept = new LinkedHashSet<>();
        String back = restoreTool(now, json, List.of(also), kept);
        if (kept.isEmpty()) return back;
        String why = Collections.disjoint(kept, now.notInTools)
                ? "This tool gets no secrets, unless your program says Also.SECRETS"
                : "Something in this chat looked like an attack, so no tool gets a secret";
        throw ArchangelException.of("secret_in_tool", why + ": " + String.join(", ", kept));
    }

    /** The same, but doesn't throw: a secret that this tool may not have leaves its name there. */
    public String restoreToolLeavingNames(String json, Also... also) {
        return restoreTool(chat.now(), json, List.of(also), new LinkedHashSet<>());
    }

    private static String restoreTool(Checked now, String json, List<Also> also, Set<String> kept) {
        return Restorer.putBackInJson(json, (name, inAddress, inQuery) -> {
            boolean isSecret = !also.contains(Also.SECRETS) && now.secrets.contains(name);
            String value = now.valueOf(name, inQuery);
            if (value == null || !isSecret && !now.notInTools.contains(name)) return value;
            kept.add(name);
            return null;
        });
    }

    /** Checks what a person typed next in this chat. */
    public Safe check(String next) {
        return check(List.of(new Message("user", next)));
    }

    /**
     * Checks what comes next in this chat: only what is new. A chat is one person's: never check two people's texts with
     * the same result.
     */
    public Safe check(List<Message> next) {
        List<Message> sent = ArchangelMichael.prepared(next);
        return new Safe(chat, sent, chat.check(sent));
    }

    /** Without the text, so that none gets into a log by mistake. */
    @Override
    public String toString() {
        return "Safe[ok=" + ok + ", attack=" + attack + ", found=" + found.size() + "]";
    }

    private static String forAnswer(
            Checked now, String name, boolean inAddress, boolean inQuery, List<Also> also) {
        if (!also.contains(Also.SECRETS) && now.notInAnswers.contains(name)) return null;
        if (!also.contains(Also.LINKS) && inAddress && now.notInLinks.contains(name)) return null;
        return now.valueOf(name, inQuery);
    }

    private void throwIfRefused() {
        if (ok) return;
        String names = found.stream()
                .flatMap(f -> f.names().stream())
                .filter(name -> name.matches("[a-z0-9_.]+"))
                .distinct()
                .limit(5)
                .collect(Collectors.joining(", "));
        throw new ArchangelException("refused", "The text was refused: " + names, 200, id, "");
    }
}
