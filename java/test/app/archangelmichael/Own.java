package app.archangelmichael;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;

/** What only this language can get wrong. Everything else is in cases. */
final class Own {
    private static final String VALUE = "jane@example.com";
    private static final String KNOWN = "{\"values\":{\"EMAIL_1\":\"jane@example.com\"},\"state\":\"\",\"later\":1.50}";

    private interface Test {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Listener proxy = new Listener(request -> "HTTP/1.1 502 Bad Gateway\r\ncontent-length: 0\r\n\r\n");
        System.setProperty("http.proxyHost", "127.0.0.1");
        System.setProperty("http.proxyPort", "9"); // nobody is there: whatever went to this computer over it would fail
        System.setProperty("https.proxyHost", "127.0.0.1");
        System.setProperty("https.proxyPort", String.valueOf(proxy.port()));

        Map<String, Test> tests = new LinkedHashMap<>();
        tests.put("nothing that prints an object shows a text, a value or the key", Own::printed);
        tests.put("what the compiler lets through", Own::nulls);
        tests.put("known that isn't one", Own::wrongKnown);
        tests.put("known goes on as it came", Own::knownAsItCame);
        tests.put("half a character", Own::half);
        tests.put("our reader of JSON takes JSON", Own::json);
        tests.put("our reader of JSON takes nothing else", Own::noJson);
        tests.put("a deep and a long JSON on a small stack", Own::smallStack);
        tests.put("many threads on one client", () -> manyThreads(Executors.newFixedThreadPool(20)));
        tests.put("many virtual threads, where Java has them", Own::virtualThreads);
        tests.put("many calls at once in one chat", Own::oneChat);
        tests.put("a list that changes while the check is under way", Own::changedList);
        tests.put("a thread that is interrupted", Own::interrupted);
        tests.put("a stream is read piece by piece, and closed", Own::lazyStream);
        tests.put("after ten seconds the connection is closed, not left to itself", Own::nothingGoesOn);
        tests.put("a service that breaks again and again leaves no crowd of clients", Own::fewClients);
        tests.put("a proxy of Java's: never for this computer, and it sees nothing", () -> proxy(proxy));
        int failed = 0;
        for (Map.Entry<String, Test> test : tests.entrySet()) {
            try {
                test.getValue().run();
                System.out.println("ok      " + test.getKey());
            } catch (Exception | AssertionError e) {
                failed++;
                System.out.println("FAILED  " + test.getKey());
                System.out.println(e + "\n" + e.getCause() + "\n" + e.getStackTrace()[1]);
            }
        }
        System.out.println(tests.size() - failed + " of " + tests.size() + " on Java " + Runtime.version());
        System.exit(failed);
    }

    private static void printed() throws Exception {
        String key = key();
        ArchangelMichael am = client(new Listener(Own::echo), key);
        Safe safe = am.check("Hello CANARY", KNOWN);
        Safe refused = client(new Listener(r -> answer("false", "null", KNOWN)), key).check("Hello CANARY", KNOWN);
        ArchangelException error = error(refused::text);
        for (Object x : List.of(am, safe, refused, error, safe.messages().get(0))) {
            String all = x + (x instanceof Message ? "" : "\n" + Driver.fields(x)) + Driver.told(error);
            for (String secret : List.of("CANARY", VALUE, key)) same(false, all.contains(secret), secret + " in " + all);
        }
        for (Object x : List.of(am, safe)) {
            try {
                new ObjectOutputStream(new ByteArrayOutputStream()).writeObject(x);
                throw new AssertionError("Java writes it to a file");
            } catch (NotSerializableException e) {
                same(false, e.toString().contains(VALUE), "");
            }
        }
    }

    private static void nulls() throws Exception {
        Listener service = new Listener(Own::echo);
        ArchangelMichael am = client(service, key());
        Message a = new Message("user", "a");
        same("messages", error(() -> am.check((List<Message>) null)).field(), "");
        same("messages[0].content", error(() -> am.check((String) null)).field(), "");
        same("messages[1]", error(() -> am.check(new ArrayList<>(Collections.nCopies(2, a)) {
            private static final long serialVersionUID = 1;

            {
                set(1, null);
            }
        })).field(), "");
        same("messages[0].role", error(() -> am.check(List.of(new Message(null, "a")))).field(), "");
        same("messages[1].content", error(() -> am.check(List.of(a, new Message("user", null)))).field(), "");
        same(0, service.came.size(), "");
    }

    private static void wrongKnown() throws Exception {
        Listener service = new Listener(Own::echo);
        ArchangelMichael am = client(service, key());
        for (String known : List.of(
                "", "null", "[]", "{", "5", VALUE, "{\"EMAIL_1\":\"jane@example.com\"}",
                "{\"values\":{\"EMAIL_1\":\"jane@example.com\"}}", "{\"values\":{\"EMAIL_1\":5},\"state\":\"\"}",
                "{\"values\":[],\"state\":\"\"}", "{\"values\":{},\"state\":null}", "{\"Values\":{},\"State\":\"\"}")) {
            ArchangelException error = error(() -> am.check("Hello", known));
            same("invalid_request known", error.code() + " " + error.field(), known);
            same(false, error.toString().contains(VALUE), "");
        }
        same(0, service.came.size(), "");
    }

    private static void knownAsItCame() throws Exception {
        Listener service = new Listener(Own::echo);
        Safe safe = client(service, key()).check("Hello", KNOWN);
        same(KNOWN, safe.known(), "");
        safe.check("More");
        for (String request : service.came) same(true, request.endsWith(",\"known\":" + KNOWN + "}"), request);
        same(2, service.came.size(), "");
    }

    private static void half() throws Exception {
        Safe safe = client(new Listener(Own::echo), key()).check(List.of(new Message("us\ud83d", "Hello \ud83d")), KNOWN);
        same("us\ufffd Hello \ufffd", safe.messages().get(0).role() + " " + safe.text(), "");
        same("{\"a\":\"" + VALUE + " \ufffd\"}", safe.restoreTool("{\"a\":\"EMAIL_1 \ud83d\"}"), "");
    }

    private static void json() {
        same("[1, -2, 0, 1.5, -0.0, 100.0, 1.2345678901234567E19, null, true, false, [], {}]", Json.read(
                " [1,-2,0,1.5,-0.0,1E+2,12345678901234567890 , null,true,\tfalse,[ ],{ }]\r\n").toString(), "");
        same("a\"\\/\b\f\n\r\t\u00e9\ud83d\ude00\ud83d", Json.read(
                "\"a\\\"\\\\\\/\\b\\f\\n\\r\\t\\u00E9\ud83d\ude00\\ud83d\""), "");
        same("{a=2}", Json.read("{\"a\":1,\"a\":2}").toString(), "");
        StringBuilder all = new StringBuilder();
        for (int c = 0; c < 0x10000; c++) all.append((char) c);
        same(all.toString(), Json.read(Json.quoted(all.toString())), "");
    }

    private static void noJson() {
        for (String text : List.of(
                "", " ", "nul", "nulll", "True", "tru e", "01", "-", "-01", "+1", ".5", "1.", "1.e5", "1e", "1e+", "0x1",
                "NaN", "Infinity", "\u0661", "1 2", "[1,]", "[,1]", "[1 2]", "[1", "]", "{", "{\"a\"}", "{\"a\":}",
                "{\"a\":1,}", "{a:1}", "{'a':1}", "{1:1}", "{\"a\" 1}", "{\"a\":1 \"b\":2}", "\"", "\"a", "\"\\\"",
                "\"\\x41\"", "\"\\u12\"", "\"\\u12g4\"", "\"\\u\u0661\u0661\u0661\u0661\"", "\"a\nb\"", "\"\t\"", "'a'",
                "/**/1", "1//", "\ufeff1", "\0", "1\0", "1\uffff", "\u00a01", "[1]\u2028", "{}{}", "[[]", "[}", "{]")) {
            try {
                Object read = Json.read(text);
                throw new AssertionError(text + " was read as " + read);
            } catch (Json.Wrong e) {
                same(null, e.getMessage(), "");
            }
        }
    }

    private static void smallStack() throws Exception {
        Safe safe = client(new Listener(Own::echo), key()).check("Hello", KNOWN);
        AtomicReference<Throwable> failed = new AtomicReference<>();
        Thread small = new Thread(null, () -> {
            String deep = "[{\"a\":".repeat(50_000) + "\"EMAIL_1\"" + "}]".repeat(50_000);
            same(deep.replace("EMAIL_1", VALUE), safe.restoreTool(deep), "");
            same("not_json", error(() -> safe.restoreTool(deep + "]")).code(), "");
            String longOne = "\\n\\\"a, EMAIL_1x\\\\ ".repeat(100_000);
            same("[\"" + longOne + "\"]", safe.restoreTool("[\"" + longOne + "\"]"), "");
            same(1_000_000, safe.restore("_".repeat(1_000_000)).length(), "");
        }, "small", 256 * 1024);
        small.setUncaughtExceptionHandler((thread, e) -> failed.set(e));
        small.start();
        small.join();
        if (failed.get() != null) throw new AssertionError(failed.get());
    }

    private static void manyThreads(ExecutorService threads) throws Exception {
        ArchangelMichael am = client(new Listener(Own::echo), key());
        List<Future<?>> all = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            int n = i;
            all.add(threads.submit(() -> {
                Safe safe = am.check("" + n, "{\"values\":{\"EMAIL_1\":\"" + n + "@example.com\"},\"state\":\"\"}");
                same(n + " " + n + "@example.com", safe.text() + " " + safe.restore("EMAIL_1"), "");
                // The memory of all of them, at the same time.
                same("" + n % 7, am.check("" + n % 7).text(), "");
            }));
        }
        for (Future<?> one : all) one.get(60, TimeUnit.SECONDS);
        threads.shutdown();
    }

    private static void virtualThreads() throws Exception {
        Method virtual;
        try {
            virtual = Executors.class.getMethod("newVirtualThreadPerTaskExecutor"); // since Java 21
        } catch (NoSuchMethodException e) {
            return;
        }
        manyThreads((ExecutorService) virtual.invoke(null));
    }

    private static void oneChat() throws Exception {
        AtomicInteger open = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Safe safe = client(new Listener(request -> {
            most.accumulateAndGet(open.incrementAndGet(), Math::max);
            pause(5);
            open.decrementAndGet();
            return echo(request);
        }), key()).check("Hello", KNOWN);
        ExecutorService threads = Executors.newFixedThreadPool(40);
        List<Future<String>> all = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            int n = i;
            all.add(threads.submit(() -> {
                same(VALUE, safe.restore("EMAIL_1"), ""); // needn't wait for its turn
                return safe.check("" + n).text();
            }));
        }
        for (int n = 0; n < 40; n++) same("" + n, all.get(n).get(60, TimeUnit.SECONDS), "");
        same(1, most.get(), "two requests at once in one chat");
        threads.shutdown();
    }

    private static void changedList() throws Exception {
        CountDownLatch isThere = new CountDownLatch(1);
        CountDownLatch isChanged = new CountDownLatch(1);
        ArchangelMichael am = client(new Listener(request -> {
            isThere.countDown();
            await(isChanged);
            return echo(request);
        }), key());
        List<Message> chat = new ArrayList<>(List.of(new Message("user", "Hello")));
        ExecutorService thread = Executors.newSingleThreadExecutor();
        Future<Safe> check = thread.submit(() -> am.check(chat));
        await(isThere);
        chat.set(0, new Message("user", "not checked"));
        chat.add(new Message("user", "nor this"));
        isChanged.countDown();
        same(List.of(new Message("user", "Hello")), check.get().messages(), "");
        thread.shutdown();
    }

    private static void interrupted() throws Exception {
        CountDownLatch end = new CountDownLatch(1);
        Safe safe = client(new Listener(request -> {
            if (request.contains("CANARY")) await(end);
            return echo(request);
        }), key()).check("Hello");
        List<String> said = Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (String text : List.of("CANARY", "waits for its turn")) {
            Thread thread = new Thread(() -> {
                ArchangelException error = error(() -> safe.check(text));
                said.add(error.code() + " " + Thread.currentThread().isInterrupted() + " " + error.getCause());
            });
            thread.start();
            threads.add(thread);
            pause(300);
        }
        for (Thread thread : threads) thread.interrupt();
        for (Thread thread : threads) thread.join(5000);
        same(List.of("interrupted true null", "interrupted true null"), said, "");
        same("More", safe.check("More").text(), "the turn wasn't given on");
        end.countDown();
    }

    private static void lazyStream() throws Exception {
        Safe safe = client(new Listener(Own::echo), key()).check("Hello", KNOWN);
        AtomicInteger read = new AtomicInteger();
        AtomicBoolean isClosed = new AtomicBoolean();
        Stream<String> pieces = Stream.generate(() -> read.getAndIncrement() == 0 ? "Hi EMA" : "IL_1! ")
                .onClose(() -> isClosed.set(true));
        try (Stream<String> restored = safe.restoreStream(pieces)) {
            same("Hi |jane@example.com! ", restored.limit(2).collect(Collectors.joining("|")), "");
        }
        same(2, read.get(), "pieces read");
        same(true, isClosed.get(), "closed");
    }

    private static void nothingGoesOn() throws Exception {
        for (String start : List.of("HTTP/1.1 200 OK\r\nx-slow: ", "HTTP/1.1 200 OK\r\ncontent-length: 99999\r\n\r\n")) {
            CountDownLatch isClosed = new CountDownLatch(1);
            ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            Thread slow = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    byte[] request = new byte[9999];
                    String text = new String(request, 0, socket.getInputStream().read(request), UTF_8);
                    socket.getOutputStream().write(withNonce(start, text).getBytes(UTF_8));
                    for (int i = 0; i < 400; i++) {
                        socket.getOutputStream().write('a');
                        pause(50);
                    }
                } catch (IOException e) {
                    isClosed.countDown();
                }
            });
            slow.setDaemon(true);
            slow.start();
            ArchangelMichael am = new ArchangelMichael(key(), "http://127.0.0.1:" + server.getLocalPort());
            same("timeout", error(() -> am.check("Hello")).code(), "");
            same(true, isClosed.await(3, TimeUnit.SECONDS), "closed after " + start);
            server.close();
        }
    }

    /** Before Java 21 nobody can close a client, and each has a thread. */
    private static void fewClients() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        ArchangelMichael am = client(new Listener(r -> asked.incrementAndGet() % 3 == 1 ? echo(r) : "noise\r\n\r\n"), key());
        long before = clients();
        for (int i = 0; i < 30; i++) {
            am.check("right " + i);
            int n = i;
            same("no_connection", error(() -> am.check("broken " + n)).code(), "");
        }
        same(true, clients() <= before + 2, clients() + " clients, and " + before + " before");
    }

    private static long clients() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().contains("SelectorManager")).count();
    }

    /** That nothing went over http.proxyHost, all the tests before this one show. */
    private static void proxy(Listener proxy) {
        ArchangelMichael am = new ArchangelMichael("am_test_CANARY", "https://api.example.com");
        same("no_connection", error(() -> am.check("Hello")).code(), "");
        same(2, proxy.came.size(), "requests at the proxy");
        for (String request : proxy.came) {
            same("CONNECT api.example.com:443 HTTP/1.1", request.split("\r\n")[0], "");
            same(false, request.contains("CANARY"), request);
        }
    }

    private static String key() {
        return "am_test_" + UUID.randomUUID();
    }

    private static ArchangelMichael client(Listener service, String key) {
        return new ArchangelMichael(key, "http://127.0.0.1:" + service.port());
    }

    private static ArchangelException error(Callable<?> check) {
        try {
            check.call();
        } catch (ArchangelException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("no error");
    }

    private static void same(Object wanted, Object got, String about) {
        if (!Objects.equals(wanted, got)) throw new AssertionError(got + ", not " + wanted + " " + about);
    }

    private static void pause(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) throw new AssertionError("it didn't come");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    /** The answer with the request's nonce in it, as the service gives it back. */
    private static String withNonce(String answer, String request) {
        String[] nonce = request.split("\r\n(?i:check-nonce): ", 2);
        String back = nonce.length < 2 ? "" : "\r\ncheck-nonce: " + nonce[1].split("\r\n")[0];
        return answer.replaceFirst("\r\n\r\n", back + "\r\n\r\n");
    }

    private static String answer(String ok, String messages, String known) {
        String json = "{\"id\":\"chk_1\",\"ok\":" + ok + ",\"messages\":" + messages + ",\"found\":[],\"attack\":false,"
                + "\"secrets\":[],\"not_in_answers\":[],\"not_in_tools\":[],\"not_in_links\":[],\"known\":" + known + "}";
        return "HTTP/1.1 200 OK\r\ncontent-length: " + json.getBytes(UTF_8).length + "\r\n\r\n" + json;
    }

    private static String echo(String request) {
        String body = request.substring(request.indexOf("\r\n\r\n") + 4);
        Json.Members asked = (Json.Members) Json.read(body);
        Object known = asked.get("known");
        String messages = asked.list("messages", Json.Members.class).stream()
                .map(Json.Members::written).collect(Collectors.joining(",", "[", "]"));
        return answer("true", messages, known == null ? Known.NOTHING.json : ((Json.Members) known).written());
    }

    /** Hears HTTP on a port of this computer, notes what comes, and answers as it is told. */
    private static final class Listener {
        private interface Answer {
            String to(String request);
        }

        final List<String> came = Collections.synchronizedList(new ArrayList<>());
        private final ServerSocket server;
        private final Answer answer;

        Listener(Answer answer) throws IOException {
            this.answer = answer;
            // Room for all of 400 threads at once: with 50, a busy computer turns some of them away.
            server = new ServerSocket(0, 1000, InetAddress.getLoopbackAddress());
            start(() -> {
                while (true) {
                    Socket socket = server.accept();
                    start(() -> hear(socket));
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private static void start(Test work) {
            Thread thread = new Thread(() -> {
                try {
                    work.run();
                } catch (Exception e) {
                    // The client hung up.
                }
            });
            thread.setDaemon(true);
            thread.start();
        }

        private void hear(Socket socket) throws IOException {
            InputStream input = socket.getInputStream();
            ByteArrayOutputStream held = new ByteArrayOutputStream();
            byte[] piece = new byte[65536];
            for (int n; (n = input.read(piece)) > 0; ) {
                held.write(piece, 0, n);
                String text = held.toString(UTF_8);
                int head = text.indexOf("\r\n\r\n");
                if (head < 0) continue;
                String[] rest = text.substring(0, head).split("\r\n(?i:content-length): ", 2);
                int length = rest.length < 2 ? 0 : Integer.parseInt(rest[1].split("\r\n")[0]);
                if (held.size() < text.substring(0, head).getBytes(UTF_8).length + 4 + length) continue;
                came.add(text);
                held.reset();
                socket.getOutputStream().write(withNonce(answer.to(text), text).getBytes(UTF_8));
            }
        }
    }
}
