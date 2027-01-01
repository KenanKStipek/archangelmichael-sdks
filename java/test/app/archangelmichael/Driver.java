package app.archangelmichael;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * Does with the SDK what cases/run.mjs says, line by line (cases/README.md). It stands in the SDK's own
 * package, since it has to move the memory's clock, which the SDK shows nobody.
 */
final class Driver {
    private static final Map<String, ArchangelMichael> CLIENTS = new ConcurrentHashMap<>();
    private static final Map<String, Safe> RESULTS = new ConcurrentHashMap<>();
    private static final String DONE = "{}";

    private Driver() {}

    public static void main(String[] args) throws Exception {
        // Java's client takes a second to start, or six where six of us start at once. That isn't what the cases measure.
        Class.forName("app.archangelmichael.Network");
        ExecutorService threads = Executors.newCachedThreadPool(); // as a web server does it
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        for (String line; (line = input.readLine()) != null; ) {
            Json.Members order = (Json.Members) Json.read(line);
            threads.execute(() -> obey(order));
        }
        System.exit(0);
    }

    private static void obey(Json.Members order) {
        String reply;
        try {
            String got = got(order);
            reply = got == null ? "\"unknown\":true" : "\"got\":" + got;
        } catch (Exception e) {
            reply = "\"error\":" + told(e);
        }
        byte[] line = ("{\"nr\":" + order.get("nr") + "," + reply + "}\n").getBytes(UTF_8);
        synchronized (System.out) {
            System.out.write(line, 0, line.length);
            System.out.flush();
        }
    }

    private static String got(Json.Members o) {
        String on = text(o, "on");
        String text = text(o, "text");
        Safe safe = on == null ? null : RESULTS.get(on);
        switch (text(o, "do")) {
            case "begin":
                CLIENTS.clear();
                RESULTS.clear();
                Memory.clock = Clock.systemUTC();
                Network.since = System.nanoTime() - Duration.ofSeconds(5).toNanos();
                return DONE;
            case "client":
                CLIENTS.put(text(o, "as"), client(text(o, "key"), text(o, "url")));
                return DONE;
            case "check":
                String known = o.get("known") == null ? null : ((Json.Members) o.get("known")).written();
                ArchangelMichael am = CLIENTS.get(on);
                if (text != null) safe = am == null ? safe.check(text) : am.check(text, known);
                else safe = am == null ? safe.check(messages(o)) : am.check(messages(o), known);
                RESULTS.put(text(o, "as"), safe);
                return look(safe);
            case "look":
                return look(safe);
            case "restore":
                return Json.quoted(safe.restore(text, also(o)));
            case "restore_stream":
                AtomicInteger read = new AtomicInteger();
                Stream<String> pieces = o.list("pieces", String.class).stream().peek(p -> read.incrementAndGet());
                return safe.restoreStream(pieces, also(o))
                        .map(piece -> "[" + read + "," + Json.quoted(piece) + "]")
                        .collect(Collectors.joining(",", "[", "]"));
            case "restore_cuts":
                return cuts(safe, text, also(o));
            case "restore_tool":
                return Json.quoted(
                        is(o, "leave_names")
                                ? safe.restoreToolLeavingNames(text, also(o))
                                : safe.restoreTool(text, also(o)));
            case "clock":
                Memory.clock = Clock.offset(Memory.clock, Duration.ofSeconds((Long) o.get("seconds")));
                return DONE;
            case "fill":
                for (int i = 0; i < (Long) o.get("chats"); i++)
                    CLIENTS.get(on).check(i + " " + "x".repeat(((Long) o.get("letters")).intValue()));
                return DONE;
            case "spoil":
                spoil(safe);
                return DONE;
            default:
                return null;
        }
    }

    private static ArchangelMichael client(String key, String url) {
        if (url != null) return new ArchangelMichael(key, url);
        return key != null ? new ArchangelMichael(key) : new ArchangelMichael();
    }

    private static Also[] also(Json.Members order) {
        return Stream.of(Also.values())
                .filter(also -> is(order, also.name().toLowerCase(Locale.ROOT)))
                .toArray(Also[]::new);
    }

    private static List<Message> messages(Json.Members order) {
        return order.list("messages", Json.Members.class).stream()
                .map(m -> new Message(text(m, "role"), text(m, "content"))
                        .withName(text(m, "name"))
                        .withToolCallId(text(m, "tool_call_id"))
                        .withId(text(m, "id")))
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private static String look(Safe safe) {
        return "{\"ok\":" + safe.ok()
                + ",\"text\":" + orError(() -> Json.quoted(safe.text()))
                + ",\"messages\":" + orError(() -> array(safe.messages(), Driver::written))
                + ",\"found\":" + array(safe.found(), Driver::written)
                + ",\"attack\":" + safe.attack()
                + ",\"known\":" + safe.known()
                + ",\"printed\":" + Json.quoted(safe + "\n" + fields(safe)) + "}";
    }

    private static String written(Message m) {
        return "{\"role\":" + Json.quoted(m.role()) + ",\"content\":" + Json.quoted(m.content())
                + (m.name() == null ? "" : ",\"name\":" + Json.quoted(m.name()))
                + (m.toolCallId() == null ? "" : ",\"tool_call_id\":" + Json.quoted(m.toolCallId()))
                + (m.id() == null ? "" : ",\"id\":" + Json.quoted(m.id())) + "}";
    }

    private static String written(Found f) {
        return "{\"message\":" + f.message() + ",\"start\":" + f.start() + ",\"end\":" + f.end()
                + ",\"names\":" + array(f.names(), Json::quoted)
                + ",\"text\":" + (f.text() == null ? null : Json.quoted(f.text())) + "}";
    }

    private static <T> String array(List<T> all, java.util.function.Function<T, String> write) {
        return all.stream().map(write).collect(Collectors.joining(",", "[", "]"));
    }

    private static String orError(Supplier<String> read) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            return "{\"error\":" + told(e) + "}";
        }
    }

    /** What Gson and others write that read private fields, but not the transient ones. */
    static String fields(Object x) {
        return Arrays.stream(x.getClass().getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()) && !Modifier.isTransient(field.getModifiers()))
                .map(field -> field.getName() + ": " + valueOf(field, x))
                .collect(Collectors.joining("\n"));
    }

    private static Object valueOf(Field field, Object x) {
        try {
            field.setAccessible(true);
            return field.get(x);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    static String told(Throwable e) {
        StringWriter printed = new StringWriter();
        e.printStackTrace(new PrintWriter(printed)); // with its causes, and those that were kept quiet
        printed.append(e.toString()).append(e.getLocalizedMessage()).append(String.valueOf(e.getCause()));
        if (!(e instanceof ArchangelException)) return "{\"other\":true,\"printed\":" + Json.quoted(printed.toString()) + "}";
        ArchangelException own = (ArchangelException) e;
        return "{\"code\":" + Json.quoted(own.code())
                + ",\"status\":" + own.status()
                + ",\"id\":" + Json.quoted(own.id())
                + ",\"field\":" + Json.quoted(own.field())
                + ",\"message\":" + Json.quoted(own.getMessage())
                + ",\"printed\":" + Json.quoted(printed + "\n" + fields(own)) + "}";
    }

    /** As one piece for each letter, and cut at every place into two and into three. */
    private static String cuts(Safe safe, String text, Also... also) {
        List<String> letters = text.codePoints().mapToObj(Character::toString).collect(Collectors.toList());
        List<List<String>> ways = new ArrayList<>(List.of(letters));
        int all = letters.size();
        IntStream.range(1, all).forEach(i -> {
            ways.add(List.of(part(letters, 0, i), part(letters, i, all)));
            for (int j = i + 1; j < all; j++)
                ways.add(List.of(part(letters, 0, i), part(letters, i, j), part(letters, j, all)));
        });
        Set<String> results = new LinkedHashSet<>();
        for (List<String> way : ways) results.add(safe.restoreStream(way.stream(), also).collect(Collectors.joining()));
        return "{\"results\":" + array(List.copyOf(results), Json::quoted) + ",\"cuts\":" + ways.size() + "}";
    }

    private static String part(List<String> letters, int from, int to) {
        return String.join("", letters.subList(from, to));
    }

    /** Everything that a program could try: the lists are for reading, so nothing of it may work. */
    private static void spoil(Safe safe) {
        refuses(() -> safe.messages().set(0, new Message("assistant", "spoilt")));
        refuses(() -> safe.messages().add(new Message("assistant", "spoilt")));
        refuses(() -> safe.found().add(null));
        refuses(() -> safe.found().set(0, null));
    }

    private static void refuses(Runnable change) {
        try {
            change.run();
        } catch (UnsupportedOperationException e) {
            return;
        }
        throw new IllegalStateException("a list of the result's can be changed");
    }

    private static String text(Json.Members order, String name) {
        return (String) order.get(name);
    }

    private static boolean is(Json.Members order, String name) {
        return Boolean.TRUE.equals(order.get(name));
    }
}
