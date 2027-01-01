package app.archangelmichael;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;

/** Our service, for one key. */
final class Service {
    final String address;
    final String key;

    Service(String url, String key) {
        this.address = addressOf(url);
        this.key = key;
    }

    /** When a call that begins now has to be over, both tries and the wait between them too. */
    static long end() {
        return System.nanoTime() + SECONDS.toNanos(10);
    }

    /** https, or this computer: a key and a text go over nothing else. */
    private static String addressOf(String url) {
        try {
            URI u = new URI(url.trim());
            String host = u.getHost();
            boolean isHere = "localhost".equals(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
            boolean isSafe = "https".equals(u.getScheme()) || "http".equals(u.getScheme()) && isHere;
            String root = u.getScheme() + "://" + host + (u.getPort() < 0 ? "" : ":" + u.getPort());
            // The same again, so there was no user, no path and no question in it.
            if (host != null && isSafe && (u.toString().equals(root) || u.toString().equals(root + "/"))) return root;
        } catch (URISyntaxException e) {
            // Said below, without what stands in it.
        }
        throw ArchangelException.of("bad_address", "The address has to be https://, a name, and no more");
    }

    static String written(Message m) {
        return "{\"role\":" + Json.quoted(m.role()) + ",\"content\":" + Json.quoted(m.content()) + "}";
    }

    static String body(List<Message> messages, Known known) {
        return messages.stream().map(Service::written).collect(Collectors.joining(",", "{\"messages\":[", "]"))
                + (known == null ? "}" : ",\"known\":" + known.json + "}");
    }

    /** One request, tried once more where that can help. {@code skipped}: how many messages came before these. */
    Checked check(List<Message> messages, Known known, long end, int skipped) {
        long whole = Memory.clock.millis();
        Network.Answer answer = Network.ask(address, key, body(messages, known), end);
        Object read = null;
        try {
            read = Json.read(UTF_8.newDecoder().decode(ByteBuffer.wrap(answer.body)).toString());
            if (answer.status == 200) return finished(read, messages, known, skipped, whole);
        } catch (CharacterCodingException | Json.Wrong e) {
            // It isn't JSON, or not what the contract says.
        }
        if (answer.status != 200)
            throw ArchangelException.of(answer.status, read, answer.header("X-Request-Id"), skipped);
        throw ArchangelException.badAnswer(ArchangelException.idOf(read));
    }

    /** Reads what the contract says, and throws if anything of it is missing or of another kind. */
    private static Checked finished(Object read, List<Message> sent, Known before, int skipped, long whole) {
        if (!(read instanceof Json.Members)) throw new Json.Wrong();
        Json.Members answer = (Json.Members) read;
        boolean ok = answer.get("ok", Boolean.class);
        List<String> contents = null;
        if (ok) {
            contents = new ArrayList<>();
            for (Json.Members message : answer.list("messages", Json.Members.class)) {
                int i = contents.size();
                if (i == sent.size() || !message.get("role", String.class).equals(sent.get(i).role()))
                    throw new Json.Wrong();
                contents.add(message.get("content", String.class));
            }
            if (contents.size() != sent.size()) throw new Json.Wrong();
        } else {
            answer.expectNull("messages");
        }
        List<Found> found = new ArrayList<>();
        List<List<Found>> each = new ArrayList<>();
        for (int i = 0; i < sent.size(); i++) each.add(new ArrayList<>());
        for (Json.Members one : answer.list("found", Json.Members.class)) {
            int message = one.place("message");
            if (message >= sent.size()) throw new Json.Wrong();
            String text = one.get("text") == null ? one.expectNull("text") : one.get("text", String.class);
            List<String> names = List.copyOf(one.list("names", String.class));
            found.add(new Found(message + skipped, one.place("start"), one.place("end"), names, text));
            each.get(message).add(found.get(found.size() - 1));
        }
        Known known = Known.of(answer.get("known", Json.Members.class));
        // A name keeps its value as long as the chat lasts.
        if (ok && before != null && !known.values.entrySet().containsAll(before.values.entrySet()))
            throw new Json.Wrong();
        for (int i = 0; ok && i < sent.size(); i++)
            if (!isTrue(sent.get(i).content(), contents.get(i), each.get(i), known)) throw new Json.Wrong();
        return new Checked(
                answer.get("id", String.class),
                contents,
                List.copyOf(found),
                answer.get("attack", Boolean.class),
                answer.list("secrets", String.class),
                answer.list("not_in_answers", String.class),
                answer.list("not_in_tools", String.class),
                answer.list("not_in_links", String.class),
                known,
                whole);
    }

    /**
     * Whether what was found, put in at its places, makes the text out of the one that was sent. Else it's the answer to
     * something else, or a value that should be gone still stands in it.
     */
    private static boolean isTrue(String sent, String content, List<Found> found, Known known) {
        byte[] old = sent.getBytes(UTF_8);
        ByteArrayOutputStream now = new ByteArrayOutputStream();
        List<Integer> endsOfNames = new ArrayList<>();
        int at = 0;
        for (Found one : found) {
            if (one.text() == null) continue; // it was left as it is
            if (one.start() < at || one.end() < one.start() || one.end() > old.length) return false;
            now.write(old, at, one.start() - at);
            now.writeBytes(one.text().getBytes(UTF_8));
            if (Known.isName(one.text())) {
                String value = known.values.get(one.text());
                if (value == null) return false; // a name that stands for nothing
                // What it stands for was there, or in its place escapes that the service has read (bob%40example.com), or
                // names of ours.
                String there = new String(old, one.start(), one.end() - one.start(), UTF_8);
                boolean hasEscapes = there.chars().anyMatch(c -> c == '\\' || c == '%' || c == '&');
                if (!hasEscapes && !there.contains(value) && !Restorer.putBackInText(
                        there, (name, inAddress, inQuery) -> known.values.get(name)).contains(value)) return false;
                endsOfNames.add(now.size());
            }
            at = one.end();
        }
        now.write(old, at, old.length - at);
        byte[] text = now.toByteArray();
        // SECRET_1 and a 5 behind it would be another name.
        for (int end : endsOfNames) if (end < text.length && text[end] >= '0' && text[end] <= '9') return false;
        return Arrays.equals(text, content.getBytes(UTF_8));
    }
}
