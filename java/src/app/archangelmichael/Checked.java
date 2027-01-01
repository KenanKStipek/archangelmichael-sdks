package app.archangelmichael;

import java.util.List;

/** What a check gave, and with it a chat as it stood then. Never changed: the next check makes a new one. */
final class Checked {
    final String id;
    /** Each message's text; null: refused. */
    final List<String> contents;
    final List<Found> found;
    final boolean attack;
    final List<String> secrets;
    final List<String> notInAnswers;
    final List<String> notInTools;
    final List<String> notInLinks;
    /** null: the chat has none yet. */
    final Known known;
    /** When all of the chat was sent, in milliseconds. */
    final long whole;

    Checked(
            String id,
            List<String> contents,
            List<Found> found,
            boolean attack,
            List<String> secrets,
            List<String> notInAnswers,
            List<String> notInTools,
            List<String> notInLinks,
            Known known,
            long whole) {
        this.id = id;
        this.contents = contents;
        this.found = found;
        this.attack = attack;
        this.secrets = secrets;
        this.notInAnswers = notInAnswers;
        this.notInTools = notInTools;
        this.notInLinks = notInLinks;
        this.known = known;
        this.whole = whole;
    }

    /** As it is for the whole chat, where this is the answer to its end. */
    Checked with(List<String> contents, List<Found> found, boolean attack, Known known, long whole) {
        return new Checked(
                id, contents, List.copyOf(found), attack, secrets, notInAnswers, notInTools, notInLinks, known, whole);
    }

    /** What goes in for a name. In the query of a web address an email address has %2B: a server reads + as a space. */
    String valueOf(String name, boolean inQuery) {
        String value = known == null ? null : known.values.get(name);
        return value != null && inQuery && name.startsWith("EMAIL_") ? value.replace("+", "%2B") : value;
    }
}
