package app.archangelmichael;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * The chats that were checked, so that nothing is checked twice. For the whole process, since some programs make a
 * client for each request they get. In memory alone.
 */
final class Memory {
    private static final int MOST_STATES = 2000; // each turn needs two, the one before it and its own: 1,000 chats
    private static final long MOST_BYTES = 32 * 1024 * 1024;

    /** What the time is; the tests move it. */
    static volatile Clock clock = Clock.systemUTC();

    // In the order of use: the first one is the one that wasn't used for longest.
    private static final Map<String, Kept> KEPT = new LinkedHashMap<>(16, 0.75f, true);
    private static long bytes;

    private static final class Kept {
        final Checked chat;
        final long bytes;
        final String from;

        Kept(Checked chat, long bytes, String from) {
            this.chat = chat;
            this.bytes = bytes;
            this.from = from;
        }
    }

    private Memory() {}

    /** A key for each beginning of the chat: the first message, the first two, and so on. */
    static List<String> keysOf(String address, String key, List<Message> messages) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            add(hash, address);
            add(hash, key);
            List<String> keys = new ArrayList<>();
            for (Message message : messages) {
                add(hash, message.role());
                add(hash, message.content());
                byte[] sum = hash.digest();
                keys.add(Base64.getEncoder().encodeToString(sum));
                hash.update(sum); // the next one goes on from here: not every SHA-256 can be copied
            }
            return keys;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // every Java has it
        }
    }

    private static void add(MessageDigest hash, String text) {
        byte[] utf8 = text.getBytes(UTF_8);
        hash.update(ByteBuffer.allocate(4).putInt(utf8.length).array());
        hash.update(utf8);
    }

    static Checked recall(String key) {
        synchronized (KEPT) {
            Kept kept = KEPT.get(key);
            return kept == null ? null : kept.chat;
        }
    }

    /**
     * Keeps a state of a chat, and of its older ones only the one that it came from: a long chat would push out all
     * others.
     */
    static void remember(String key, Checked chat, String from) {
        long size = chat.known.json.getBytes(UTF_8).length + 100L * chat.found.size();
        for (String text : chat.contents) size += text.getBytes(UTF_8).length;
        synchronized (KEPT) {
            Kept source = from == null ? null : KEPT.get(from);
            String before = source == null ? null : source.from;
            if (before != null && !key.equals(from)) {
                Kept older = KEPT.remove(before);
                bytes -= older == null ? 0 : older.bytes;
            }
            Kept old = KEPT.put(key, new Kept(chat, size, key.equals(from) ? before : from));
            bytes += size - (old == null ? 0 : old.bytes);
            Iterator<Kept> oldest = KEPT.values().iterator();
            while (KEPT.size() > MOST_STATES || bytes > MOST_BYTES) {
                bytes -= oldest.next().bytes;
                oldest.remove();
            }
        }
    }
}
