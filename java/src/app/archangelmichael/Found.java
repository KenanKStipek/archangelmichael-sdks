package app.archangelmichael;

import java.util.List;

/** Something that was found in a message. */
public final class Found {
    private final int message;
    private final int start;
    private final int end;
    private final List<String> names;
    private final String text;

    Found(int message, int start, int end, List<String> names, String text) {
        this.message = message;
        this.start = start;
        this.end = end;
        this.names = names;
        this.text = text;
    }

    /** Which message it is in, from 0. */
    public int message() {
        return message;
    }

    /** Where it begins in the text that you gave, in bytes of UTF-8. */
    public int start() {
        return start;
    }

    /** Where it ends. */
    public int end() {
        return end;
    }

    /** What it is, such as {@code sensitive.email} or {@code pattern.instruction_override}. */
    public List<String> names() {
        return names;
    }

    /** What stands there now; null: it was left as it is. */
    public String text() {
        return text;
    }

    @Override
    public String toString() {
        return "Found[message=" + message + ", start=" + start + ", end=" + end + ", names=" + names + "]";
    }
}
