import app.archangelmichael.Message;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Your AI goes here. This one is anything that speaks OpenAI's format, at AI_URL. Its
 * JSON is read with a pattern, since Java has no reader: take the one that you have.
 */
final class Ai {
    private static final String STRING = "\"((?:[^\"\\\\]|\\\\.)*)\"";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** What the AI wrote. {@code json} goes back to it as it came. */
    static final class Reply {
        final String json;
        final String content;
        final List<Call> calls = new ArrayList<>();

        Reply(String json) {
            this.json = json;
            content = all("\"content\":" + STRING, json).findFirst().orElse("");
            var ids = all("\"id\":" + STRING, json).iterator();
            var names = all("\"name\":" + STRING, json).iterator();
            var inputs = all("\"arguments\":" + STRING, json).iterator();
            while (names.hasNext())
                calls.add(new Call(ids.next(), names.next(), inputs.next()));
        }
    }

    /** A tool that the AI wants to run. */
    static final class Call {
        final String id;
        final String name;
        final String input;

        Call(String id, String name, String input) {
            this.id = id;
            this.name = name;
            this.input = input;
        }
    }

    static String ask(List<Message> messages) {
        return askForReply(messages).content;
    }

    static Reply askForReply(List<?> messages) {
        var body = send(messages, "", BodyHandlers.ofString());
        var message = body.substring(body.indexOf("\"message\":") + 10);
        return new Reply(message.substring(0, message.indexOf(",\"finish_reason\"")));
    }

    /** The answer in pieces, as the AI writes them. */
    static Stream<String> askInPieces(List<Message> messages) {
        return send(messages, ",\"stream\":true", BodyHandlers.ofLines())
                .filter(line -> line.startsWith("data: {"))
                .flatMap(line -> all("\"content\":" + STRING, line));
    }

    /** The texts in the JSON of a tool's input. */
    static List<String> values(String json) {
        return all(":\\s*" + STRING, json).collect(Collectors.toList());
    }

    private static <T> T send(List<?> messages, String more, BodyHandler<T> as) {
        var all = messages.stream().map(Ai::json).collect(Collectors.joining(","));
        var body = "{\"model\":\"made-up\",\"messages\":[" + all + "]" + more + "}";
        var url = URI.create(System.getenv("AI_URL") + "/v1/chat/completions");
        var request = HttpRequest.newBuilder(url)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<T> response = HTTP.send(request, as);
            if (response.statusCode() == 200) return response.body();
            throw new IllegalStateException("The AI said " + response.statusCode());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String json(Object message) {
        if (message instanceof Reply) return ((Reply) message).json;
        var m = (Message) message;
        var id = m.toolCallId();
        return "{\"role\":" + quoted(m.role()) + ",\"content\":" + quoted(m.content())
                + (id == null ? "" : ",\"tool_call_id\":" + quoted(id)) + "}";
    }

    private static String quoted(String text) {
        var safe = text.replace("\\", "\\\\").replace("\"", "\\\"");
        return '"' + safe.replace("\n", "\\n") + '"';
    }

    private static Stream<String> all(String pattern, String json) {
        var found = Pattern.compile(pattern).matcher(json).results();
        return found.map(one -> unquoted(one.group(1)));
    }

    private static String unquoted(String text) {
        return Pattern.compile("\\\\(.)").matcher(text).replaceAll(escape -> {
            var letter = escape.group(1);
            return Matcher.quoteReplacement(letter.equals("n") ? "\n" : letter);
        });
    }
}
