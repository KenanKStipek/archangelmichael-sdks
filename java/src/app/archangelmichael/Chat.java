package app.archangelmichael;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/** What all the results of one chat share: the names, and whose turn it is. */
final class Chat {
    private final Service service;
    /** Not {@code synchronized}: before Java 24 that would hold the thread that carries a virtual one. */
    private final ReentrantLock turn = new ReentrantLock();
    private volatile Checked now;

    Chat(Service service, Checked now) {
        this.service = service;
        this.now = now;
    }

    Checked now() {
        return now;
    }

    /** One after the other: two at once could give two people one name. */
    Checked check(List<Message> messages) {
        try {
            turn.lockInterruptibly();
        } catch (InterruptedException e) {
            throw Network.interrupted();
        }
        try {
            now = Parts.check(service, messages, now.known, Service.end(), null);
            return now;
        } finally {
            turn.unlock();
        }
    }
}
