package app.archangelmichael;

import java.util.Objects;

/** One message of a chat. It never changes: {@code withToolCallId} and the others give a new one. */
public final class Message {
    private final String role;
    private final String content;
    private final String name;
    private final String toolCallId;
    private final String id;

    /**
     * @param role {@code user}, {@code assistant}, {@code system}, {@code developer}, {@code tool}, or {@code document}
     *     for anything to read: a page, a mail, a file
     * @param content its text
     */
    public Message(String role, String content) {
        this(role, content, null, null, null);
    }

    private Message(String role, String content, String name, String toolCallId, String id) {
        this.role = role;
        this.content = content;
        this.name = name;
        this.toolCallId = toolCallId;
        this.id = id;
    }

    /** Who says it. */
    public String role() {
        return role;
    }

    /** Its text. */
    public String content() {
        return content;
    }

    /** null if there is none. */
    public String name() {
        return name;
    }

    /** Which call of the AI's this answers; null if none. */
    public String toolCallId() {
        return toolCallId;
    }

    /** null if there is none. */
    public String id() {
        return id;
    }

    /** The same with a name. It stays with the message; it isn't sent to us, so it isn't checked. */
    public Message withName(String name) {
        return new Message(role, content, name, toolCallId, id);
    }

    /** The same as the answer to a call of the AI's. It isn't sent to us, so it isn't checked. */
    public Message withToolCallId(String toolCallId) {
        return new Message(role, content, name, toolCallId, id);
    }

    /** The same with an id. It stays with the message; it isn't sent to us, so it isn't checked. */
    public Message withId(String id) {
        return new Message(role, content, name, toolCallId, id);
    }

    Message with(String role, String content) {
        return new Message(role, content, name, toolCallId, id);
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof Message)) return false;
        Message m = (Message) other;
        return Objects.equals(role, m.role) && Objects.equals(content, m.content) && Objects.equals(name, m.name)
                && Objects.equals(toolCallId, m.toolCallId) && Objects.equals(id, m.id);
    }

    @Override
    public int hashCode() {
        return Objects.hash(role, content, name, toolCallId, id);
    }

    /** Without the text, so that none gets into a log by mistake. */
    @Override
    public String toString() {
        return "Message[role=" + role + "]";
    }
}
