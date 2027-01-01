package app.archangelmichael;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Checks texts before they go to an AI. One for the whole program is enough: any number of threads can use it, virtual
 * ones too.
 */
public final class ArchangelMichael {
    private static final long HOUR = TimeUnit.HOURS.toMillis(1);

    private final transient Service service; // transient: Gson, which reads private fields too, leaves it out

    /** With the key in ARCHANGEL_API_KEY. */
    public ArchangelMichael() {
        this(null, null);
    }

    /** With this key. */
    public ArchangelMichael(String key) {
        this(key, null);
    }

    /**
     * @param key null: the one in ARCHANGEL_API_KEY
     * @param url for tests; null: ARCHANGEL_API_URL, or our service
     */
    public ArchangelMichael(String key, String url) {
        String given = (key == null ? env("ARCHANGEL_API_KEY", "") : key).trim();
        if (given.isEmpty() || !given.chars().allMatch(c -> c >= '!' && c <= '~'))
            throw ArchangelException.of("no_key", "Set ARCHANGEL_API_KEY to a key from the console");
        String address = url == null ? env("ARCHANGEL_API_URL", "https://api.archangelmichael.app") : url;
        service = new Service(address, given);
    }

    private static String env(String name, String otherwise) {
        String value = System.getenv(name);
        return value == null || value.isEmpty() ? otherwise : value;
    }

    /** Checks a text that a person typed. */
    public Safe check(String text) {
        return check(text, null);
    }

    /** Checks a chat. Send it whole each time: only what is new goes to us. */
    public Safe check(List<Message> messages) {
        return check(messages, null);
    }

    /**
     * Checks what a person typed next in a chat that you keep yourself.
     *
     * @param known what {@link Safe#known} gave; null if the chat has none yet
     */
    public Safe check(String text, String known) {
        return check(List.of(new Message("user", text)), known);
    }

    /**
     * Checks what is new in a chat that you keep yourself.
     *
     * @param known what {@link Safe#known} gave; null if the chat has none yet
     */
    public Safe check(List<Message> messages, String known) {
        List<Message> sent = prepared(messages);
        Checked now = known == null ? checkOnlyNew(sent) : Parts.check(service, sent, knownOf(known), Service.end(), null);
        return new Safe(new Chat(service, now), sent, now);
    }

    /** Checks a chat that comes whole each time, without sending again what was checked before. */
    private Checked checkOnlyNew(List<Message> messages) {
        long end = Service.end();
        List<String> keys = Memory.keysOf(service.address, service.key, messages);
        int count = messages.size(); // of the longest beginning that is remembered
        Checked before = null;
        while (count > 0 && (before = Memory.recall(keys.get(count - 1))) == null) count--;

        // Once an hour all of it, so that changed guardrails reach old messages too.
        boolean isFresh = before != null && Memory.clock.millis() - before.whole < HOUR;
        if (isFresh && count == messages.size()) return before;
        Checked now = Parts.check(
                service, messages, before == null ? null : before.known, end, isFresh ? before : null);
        if (now.contents != null)
            Memory.remember(keys.get(keys.size() - 1), now, count > 0 ? keys.get(count - 1) : null);
        return now;
    }

    /** The messages as they are now, whatever the program does with its list later. */
    static List<Message> prepared(List<Message> messages) {
        if (messages == null) throw ArchangelException.wrong("messages", "check takes a text or a list of messages");
        List<Message> sent = new ArrayList<>();
        for (Message message : messages) {
            String at = "messages[" + sent.size() + "]";
            if (message == null) throw ArchangelException.wrong(at, at + " is null");
            if (message.role() == null)
                throw ArchangelException.wrong(at + ".role", at + ".role has to be a text, such as user");
            if (message.content() == null)
                throw ArchangelException.wrong(
                        at + ".content", at + ".content has to be a text. Leave out a message without one");
            sent.add(message.with(Json.valid(message.role()), Json.valid(message.content())));
        }
        if (sent.isEmpty()) throw ArchangelException.wrong("messages", "There is no message to check");
        return sent;
    }

    private static Known knownOf(String known) {
        try {
            Object read = Json.read(Json.valid(known));
            if (read instanceof Json.Members) return Known.of((Json.Members) read);
        } catch (Json.Wrong e) {
            // Said below.
        }
        throw ArchangelException.wrong("known", "known has to be what known() gave");
    }
}
