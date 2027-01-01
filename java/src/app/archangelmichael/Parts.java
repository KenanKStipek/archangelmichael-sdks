package app.archangelmichael;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;

/** A check of any length: in parts, one after the other, where the service takes no more at once. */
final class Parts {
    // What the service takes today.
    private static final int MOST_MESSAGES = 1000;
    private static final int MOST_BYTES = 1024 * 1024;

    private static final int MOST_TO_SEARCH = 20_000_000;
    private static final int SHORTEST_PIECE = 4; // shorter ones stand everywhere

    // They end by themselves: the service seldom needs a third or a fourth.
    private static final int MOST_ROUNDS = 5;

    // Only the last `user` message of a request can refuse all of it. An old one shall be withheld, as if all went at once.
    private static final Message NOBODY = new Message("user", "");

    private Parts() {}

    /**
     * Checks the messages as one. If a value that is new stands in what went before anybody knew it, all of them go
     * again, with what is known by then, until there is none: what is known goes to no AI in clear.
     *
     * @param given what the chat knows so far
     * @param before what a check of the first ones gave, so that they needn't go; or null
     */
    static Checked check(Service service, List<Message> messages, Known given, long time, Checked before) {
        Known known = given;
        for (int round = 1; ; round++, before = null) {
            List<String> contents = new ArrayList<>();
            List<Found> found = new ArrayList<>();
            List<Integer> ends = new ArrayList<>(); // how far it had gone,
            List<Checked> thens = new ArrayList<>(); // and what was known then
            if (before != null) {
                contents.addAll(before.contents);
                ends.add(contents.size());
                thens.add(before);
            }
            long whole = before == null ? Memory.clock.millis() : before.whole;
            boolean attack = before != null && before.attack;
            Checked now;
            do {
                int begin = contents.size();
                int end = endOfPart(messages, begin, known);
                List<Message> part = messages.subList(begin, end);
                List<Message> sent = new ArrayList<>(part);
                if (has("user", messages.subList(end, messages.size()))) sent.add(NOBODY);
                now = service.check(sent, known, time, begin);
                for (Found one : now.found) if (one.message() < end) found.add(one);
                // `attack` is about all that came after the AI's last message.
                attack = now.attack || attack && !has("assistant", part);
                // A refusal changes nothing.
                if (now.contents == null) return now.with(null, found, attack, given, whole);
                contents.addAll(now.contents.subList(0, part.size()));
                known = now.known;
                ends.add(end);
                thens.add(now);
            } while (contents.size() < messages.size());
            if (!givesAway(ends, thens, contents, messages)) {
                return now.with(contents, found, attack, known, whole);
            }
            if (round == MOST_ROUNDS) throw ArchangelException.badAnswer(now.id);
        }
    }

    private static boolean has(String role, List<Message> messages) {
        return messages.stream().anyMatch(m -> m.role().equals(role));
    }

    /** Which messages from {@code from} on fit into one request; one always does. */
    private static int endOfPart(List<Message> messages, int from, Known known) {
        int left = MOST_BYTES - sizeOf(Service.body(List.of(), known));
        int room = sizeOf(Service.written(NOBODY)) + 1;
        int last = from + 1; // of the most that fits with NOBODY behind it
        int end = from;
        for (; end < messages.size() && end < from + MOST_MESSAGES; end++) {
            left -= sizeOf(Service.written(messages.get(end))) + (end > from ? 1 : 0); // a comma
            if (left < 0) break;
            if (left >= room && end < from + MOST_MESSAGES - 1) last = end + 1;
        }
        return end == messages.size() ? end : last;
    }

    private static int sizeOf(String json) {
        return json.getBytes(UTF_8).length;
    }

    // What parts the runs of plain letters and digits. An escape does as a whole: no other spelling of `%2B` has the 2B;
    // and so does a letter with an accent behind it, which can be one character elsewhere.
    private static final Pattern BETWEEN = Pattern.compile("[A-Za-z0-9][\\u0300-\\u036F]"
            + "|&[#A-Za-z0-9]{1,10};"
            + "|\\\\(?:u[0-9A-Fa-f]{4}|x[0-9A-Fa-f]{2}|[nrt])|%[0-9A-Fa-f]{2}|[^A-Za-z0-9]");
    private static final String HEX = "(?:3[0-9]|[46][1-9A-Fa-f]|[57][0-9Aa])";
    // A letter or a digit of full width, or as an escape: `&#120;`, `&#x78;`, `%78`, and with \ and x or u.
    private static final Pattern OTHER_LETTER = Pattern.compile("[\\uFF10-\\uFF19\\uFF21-\\uFF3A\\uFF41-\\uFF5A]"
            + "|&#0*(?:4[89]|5[0-7]|6[5-9]|[78][0-9]|90|9[7-9]|1[01][0-9]|12[0-2]);"
            + "|&#[Xx]0*" + HEX + ";|(?:\\\\u00|\\\\x|%)" + HEX);

    /** What was checked at once, the values that are new since then, and the secrets among those. */
    private static final class Look {
        final List<String> texts = new ArrayList<>();
        final List<String> fresh = new ArrayList<>();
        final List<String> news = new ArrayList<>();

        boolean hasValue() {
            return texts.stream().anyMatch(text -> fresh.stream().anyMatch(text::contains));
        }

        /** Whether a piece stands there. It can be written in another way than the value, or have a name in it. */
        boolean hasPiece(Map<String, String> values, Set<String> secrets) {
            if (texts.isEmpty() || news.isEmpty()) return false;
            List<String> pieces = news.stream().map(Parts::pieceOf).collect(Collectors.toList());
            if (pieces.stream().anyMatch(piece -> piece.length() < SHORTEST_PIECE)) return true;
            if (news.stream().anyMatch(value -> OTHER_LETTER.matcher(value).find())) return true;
            if ((long) secrets.size() * String.join("", news).length() > MOST_TO_SEARCH) return true;
            // The other names go back into the text: a piece can begin before one, and end in it. So does a secret
            // that is a part of a new one, there perhaps in another spelling.
            Map<String, String> others = new HashMap<>(values);
            others.entrySet().removeIf(other -> secrets.contains(other.getKey()) && !isPart(other.getValue()));
            Pattern names = Restorer.namesLike(others.keySet());
            int left = MOST_TO_SEARCH / pieces.size();
            for (String text : texts) {
                String whole = Restorer.withValues(text, names, others, left);
                if (whole == null || OTHER_LETTER.matcher(whole).find()) return true;
                if (pieces.stream().anyMatch(whole::contains)) return true;
                left -= whole.length();
            }
            return false;
        }

        private boolean isPart(String value) {
            String letters = lettersOf(value);
            return news.stream().filter(one -> !one.equals(value)).anyMatch(one -> {
                String its = lettersOf(one);
                return one.contains(value) || !its.equals(letters) && its.contains(letters);
            });
        }
    }

    /**
     * Whether a value stands in a message that went before anybody knew it; of a secret, a piece is enough. The app's
     * own words stay as they are.
     */
    private static boolean givesAway(
            List<Integer> ends, List<Checked> thens, List<String> contents, List<Message> messages) {
        Checked now = thens.get(thens.size() - 1);
        Map<String, String> values = now.known.values;
        Set<String> secrets = new HashSet<>(now.secrets);
        List<Look> looks = new ArrayList<>();
        long letters = 0;
        for (int step = 0, i = 0; step < ends.size(); step++) {
            Map<String, String> then = thens.get(step).known.values;
            Set<String> secretsThen = new HashSet<>(thens.get(step).secrets);
            Look look = new Look();
            values.forEach((name, value) -> {
                if (!then.containsKey(name)) look.fresh.add(value);
                // Also a known value that turned out to be one: `password: ` and an address.
                if (secrets.contains(name) && !secretsThen.contains(name)) look.news.add(value);
            });
            for (; i < ends.get(step); i++) {
                String role = messages.get(i).role();
                if (role.equals("system") || role.equals("developer")) continue;
                look.texts.add(contents.get(i));
                letters += (long) contents.get(i).length() * look.fresh.size();
            }
            looks.add(look);
        }
        // To look for thousands of values in a long chat takes seconds. Then all of it goes.
        if (letters > MOST_TO_SEARCH || looks.stream().anyMatch(Look::hasValue)) return true;
        return looks.stream().anyMatch(look -> look.hasPiece(values, secrets));
    }

    /**
     * The longest run of plain letters and digits in a value, the first one of equally long ones. It stays whole where
     * the value is written in another way, as with {@code \/}, {@code &amp;} or {@code %2B}, unless a
     * letter itself is (see OTHER_LETTER).
     */
    private static String pieceOf(String value) {
        String longest = "";
        for (String run : BETWEEN.split(value)) if (run.length() > longest.length()) longest = run;
        return longest;
    }

    /** All of them, without what stands between: the same in most spellings. */
    private static String lettersOf(String value) {
        return BETWEEN.matcher(value).replaceAll("");
    }
}
