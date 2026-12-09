package dev.servercontrol;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Thread safe bounded buffer that keeps the most recent entries and gives each
 * of them a monotonically growing id, so clients can ask "everything after id X".
 */
public final class RingBuffer<T> {

    public record Item<T>(long id, T value) {
    }

    private final int capacity;
    private final ArrayDeque<Item<T>> items = new ArrayDeque<>();
    private long nextId = 1;

    public RingBuffer(int capacity) {
        this.capacity = Math.max(1, capacity);
    }

    public synchronized Item<T> add(T value) {
        Item<T> item = new Item<>(nextId++, value);
        items.addLast(item);
        while (items.size() > capacity) {
            items.removeFirst();
        }
        return item;
    }

    public synchronized List<Item<T>> latest(int limit) {
        int size = Math.min(Math.max(limit, 1), items.size());
        List<Item<T>> all = new ArrayList<>(items);
        return new ArrayList<>(all.subList(all.size() - size, all.size()));
    }

    public synchronized List<Item<T>> since(long id, int limit) {
        List<Item<T>> result = new ArrayList<>();
        int max = Math.max(limit, 1);
        for (Item<T> item : items) {
            if (item.id() > id) {
                result.add(item);
                if (result.size() >= max) {
                    break;
                }
            }
        }
        return result;
    }

    public synchronized int size() {
        return items.size();
    }

    public synchronized long lastId() {
        return nextId - 1;
    }

    public synchronized void clear() {
        items.clear();
    }
}
