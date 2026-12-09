package ru.sink_q.ppltrades.price;

import java.util.Objects;

/** Identity-based permission for work scheduled by a particular play connection/world. */
final class CollectionGate {
    record Ticket(Object connection, String world) {}
    private volatile Ticket current;

    synchronized void update(Object connection, String world) {
        Ticket previous = current;
        if (connection == null || world == null) {
            current = null;
        } else if (previous == null || previous.connection() != connection || !Objects.equals(previous.world(), world)) {
            current = new Ticket(connection, world);
        }
    }

    synchronized void invalidate() {
        current = null;
    }

    Ticket ticket() {
        return current;
    }

    boolean allows(Ticket ticket, boolean enabled) {
        return enabled && ticket != null && current == ticket;
    }
}
