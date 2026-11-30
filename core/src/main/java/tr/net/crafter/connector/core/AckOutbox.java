package tr.net.crafter.connector.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Acks and nacks waiting for the backend (protocol sections 4.5 and 9.5). An entry leaves the outbox only after the
 * backend confirmed it ({@code response.ok} on the socket, 2xx on HTTP); entries taken for a send that failed go back.
 * Shared by both transports, so an ack is never lost in a switch. Thread-safe.
 */
public final class AckOutbox {
    /** Entries taken for one send; give it back to {@link #confirm} or {@link #release}. */
    public static final class Batch {
        private final List<Ack> acks;
        private final List<Nack> nacks;

        private Batch(List<Ack> acks, List<Nack> nacks) {
            this.acks = acks;
            this.nacks = nacks;
        }

        public List<Ack> acks() {
            return acks;
        }

        public List<Nack> nacks() {
            return nacks;
        }

        public boolean isEmpty() {
            return acks.isEmpty() && nacks.isEmpty();
        }
    }

    private final Object lock = new Object();
    private final List<Ack> acks = new ArrayList<>();
    private final List<Nack> nacks = new ArrayList<>();
    /** Entries currently in a send (identity, so a re-ack of the same id is a separate entry). */
    private final List<Object> sending = new ArrayList<>();
    private volatile Runnable onAdded = () -> {
    };

    /** Called after every {@link #ack} / {@link #nack} (the WebSocket schedules a batched flush). */
    void onAdded(Runnable listener) {
        onAdded = listener == null ? () -> {
        } : listener;
    }

    public void ack(String commandId) {
        synchronized (lock) {
            acks.add(Ack.executed(commandId));
        }
        onAdded.run();
    }

    public void nack(String commandId, String reason) {
        synchronized (lock) {
            nacks.add(new Nack(commandId, reason));
        }
        onAdded.run();
    }

    /** Takes up to {@code maxAcks} acks and {@code maxNacks} nacks that are not already being sent. */
    public Batch take(int maxAcks, int maxNacks) {
        synchronized (lock) {
            List<Ack> takenAcks = new ArrayList<>();
            for (Ack ack : acks) {
                if (takenAcks.size() >= maxAcks) break;
                if (isSending(ack)) continue;
                takenAcks.add(ack);
            }
            List<Nack> takenNacks = new ArrayList<>();
            for (Nack nack : nacks) {
                if (takenNacks.size() >= maxNacks) break;
                if (isSending(nack)) continue;
                takenNacks.add(nack);
            }
            sending.addAll(takenAcks);
            sending.addAll(takenNacks);
            return new Batch(takenAcks, takenNacks);
        }
    }

    /** The backend accepted the batch: its entries leave the outbox. */
    public void confirm(Batch batch) {
        if (batch == null) return;
        synchronized (lock) {
            for (Ack ack : batch.acks) {
                removeIdentity(sending, ack);
                removeIdentity(acks, ack);
            }
            for (Nack nack : batch.nacks) {
                removeIdentity(sending, nack);
                removeIdentity(nacks, nack);
            }
        }
    }

    /** The send failed or got no confirmation: the entries are sent again later. */
    public void release(Batch batch) {
        if (batch == null) return;
        synchronized (lock) {
            for (Ack ack : batch.acks) removeIdentity(sending, ack);
            for (Nack nack : batch.nacks) removeIdentity(sending, nack);
        }
    }

    /** Entries not yet confirmed (being sent or not). */
    public int size() {
        synchronized (lock) {
            return acks.size() + nacks.size();
        }
    }

    /** Whether there is anything that is not already being sent. */
    public boolean hasUnsent() {
        synchronized (lock) {
            return acks.size() + nacks.size() > sending.size();
        }
    }

    private boolean isSending(Object entry) {
        for (Object item : sending) {
            if (item == entry) return true;
        }
        return false;
    }

    private static void removeIdentity(List<?> list, Object entry) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == entry) {
                list.remove(i);
                return;
            }
        }
    }
}
