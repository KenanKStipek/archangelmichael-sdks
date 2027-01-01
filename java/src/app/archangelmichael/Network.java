package app.archangelmichael;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeoutException;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;

/** The way to the service. All clients of the process share the connections. */
final class Network {
    private static final int LARGEST = 32 * 1024 * 1024;
    private static final int LARGEST_BODY = 1024 * 1024; // that the service takes today; the limit may grow

    private static final String NOT_OURS = "This isn't an answer to this check. If it says so each time, something on the way "
            + "takes the header Check-Nonce away";
    private static final SecureRandom RANDOM = new SecureRandom();

    private static HttpClient http = newHttp();
    private static boolean hasAnswered; // so it can have connections that lie idle
    /** When it was new, by {@link System#nanoTime}; the tests move it. */
    static volatile long since = System.nanoTime() - SECONDS.toNanos(5);

    static final class Answer {
        final int status;
        final byte[] body;
        private final HttpResponse<byte[]> response;

        private Answer(HttpResponse<byte[]> response) {
            this.response = response;
            status = response.statusCode();
            body = response.body();
        }

        String header(String name) {
            return response.headers().firstValue(name).orElse("");
        }

        /** How long to wait before the next try, in nanoseconds: a second if it says nothing that we read. */
        private long retryAfter() {
            String said = header("Retry-After");
            if (!said.matches("[0-9]+")) return SECONDS.toNanos(1);
            return said.length() > 5 ? Long.MAX_VALUE : SECONDS.toNanos(Long.parseLong(said));
        }
    }

    private Network() {}

    /** One request, tried once more where that can help. */
    static Answer ask(String address, String key, String body, long end) {
        byte[] bytes = body.getBytes(UTF_8);
        for (boolean isLast = false; ; isLast = true) {
            Answer answer = askOnce(address, key, bytes, end);
            long left = end - System.nanoTime();
            if (answer != null) {
                boolean again = answer.status == 429 || answer.status == 503;
                if (isLast || !again || answer.retryAfter() >= left) return answer;
                try {
                    NANOSECONDS.sleep(answer.retryAfter());
                } catch (InterruptedException e) {
                    throw interrupted();
                }
            } else if (left <= 0) {
                throw ArchangelException.of("timeout", "No answer within 10 seconds");
            } else if (bytes.length > LARGEST_BODY) {
                throw ArchangelException.tooLarge();
            } else if (isLast) {
                throw ArchangelException.of("no_connection", "The service can't be reached");
            }
        }
    }

    /** null: the connection broke, or the time was up. */
    private static Answer askOnce(String address, String key, byte[] bytes, long end) {
        HttpClient used = current();
        long left = Math.max(1, end - System.nanoTime());
        byte[] random = new byte[16];
        RANDOM.nextBytes(random);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        HttpRequest request = HttpRequest.newBuilder(URI.create(address + "/v1/check"))
                .header("Authorization", "Bearer " + key)
                .header("Check-Nonce", nonce) // the answer has to bring it back
                .header("Content-Type", "application/json")
                .header("User-Agent", "archangelmichael-java/0.1.0")
                .timeout(Duration.ofNanos(left)) // until the headers are there; the rest is below
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        Body body = new Body();
        CompletableFuture<HttpResponse<byte[]>> answer = used.sendAsync(request, info -> {
            body.isUnread = info.statusCode() == 200 && !nonce.equals(nonceOf(info.headers()));
            return body;
        });
        try {
            HttpResponse<byte[]> response = answer.get(left, NANOSECONDS);
            answeredBy(used);
            if (!body.isUnread) return new Answer(response);
            throw new ArchangelException("bad_answer", NOT_OURS, 200, "", "");
        } catch (InterruptedException e) {
            throw interrupted();
        } catch (ExecutionException | TimeoutException e) {
            leave(used);
            return null; // and not a word of Java's own error, which could say more than ours may
        } finally {
            if (!body.all.isDone()) body.stop();
            answer.cancel(true);
        }
    }

    /** null: there is none, or not exactly one. Java has taken the white space around it off. */
    private static String nonceOf(HttpHeaders headers) {
        List<String> all = headers.allValues("Check-Nonce");
        return all.size() == 1 ? all.get(0) : null;
    }

    /** Somebody wants this thread to end. It isn't an answer, so it's an error like any other. */
    static ArchangelException interrupted() {
        Thread.currentThread().interrupt();
        return ArchangelException.of("interrupted", "The thread was interrupted before the check was finished");
    }

    private static synchronized HttpClient current() {
        return http;
    }

    private static synchronized void answeredBy(HttpClient used) {
        if (http == used) hasAnswered = true;
    }

    /**
     * The connections that lie idle may be dead too, so what comes next gets a client that has none. Where the service
     * can't be reached at all, one is enough for everybody, and there is at most one new one in five seconds: before
     * Java 21 nobody can close them, and each has a thread.
     */
    private static synchronized void leave(HttpClient broken) {
        if (http != broken || !hasAnswered || System.nanoTime() - since < SECONDS.toNanos(5)) return;
        http = newHttp();
        since = System.nanoTime();
        hasAnswered = false;
    }

    private static HttpClient newHttp() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER) // one would take the key and the text to somebody else
                .build();
    }

    /** The bytes of an answer. Java's own reader has no limit and can't be stopped. */
    private static final class Body implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> all = new CompletableFuture<>();
        private final ByteArrayOutputStream soFar = new ByteArrayOutputStream();
        private volatile Flow.Subscription from;
        /** Another question's answer. Its connection is closed: what else comes on it isn't ours either. */
        private volatile boolean isUnread;

        void stop() {
            if (from != null) from.cancel();
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return all;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            from = subscription;
            if (isUnread) {
                all.complete(new byte[0]);
                stop();
            } else {
                subscription.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> pieces) {
            if (all.isDone()) return;
            for (ByteBuffer piece : pieces) {
                byte[] bytes = new byte[piece.remaining()];
                piece.get(bytes);
                soFar.write(bytes, 0, bytes.length);
            }
            if (soFar.size() > LARGEST) {
                all.complete(new byte[0]);
                stop();
            }
        }

        @Override
        public void onError(Throwable e) {
            all.completeExceptionally(e);
        }

        @Override
        public void onComplete() {
            all.complete(soFar.toByteArray());
        }
    }
}
