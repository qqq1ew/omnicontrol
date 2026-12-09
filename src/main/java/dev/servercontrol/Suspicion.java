package dev.servercontrol;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cheat suspicion that never punishes.
 *
 * <p>Only facts the server can check itself are noted: the distance to the
 * victim at the moment of a hit, the angle to it, hits through solid blocks and
 * how fast blocks are broken. Movement is left out on purpose: console players
 * come through protocol proxies (voxelbridge + ViaProxy) and their movement
 * looks impossible to any anticheat while the player is innocent. Nothing here
 * cancels, kicks or bans; a player is only marked "possible cheat" for the
 * widget to show, and a human decides what to do.</p>
 */
public final class Suspicion {

    /** How long a note stays before it is forgotten. */
    private static final long KEEP_MS = 15 * 60_000L;
    /** The same check this close to the previous one folds into that note. */
    private static final long MERGE_MS = 3_000L;
    /** A single repeated check cannot push the score past this on its own. */
    private static final int PER_CHECK_CAP = 3;
    private static final int MAX_NOTES = 60;

    public static final class Flag {
        final long time;
        final String check;
        String detail;
        int weight;
        int count;

        Flag(long time, String check, String detail, int weight) {
            this.time = time;
            this.check = check;
            this.detail = detail;
            this.weight = weight;
            this.count = 1;
        }
    }

    private final Map<String, Deque<Flag>> players = new ConcurrentHashMap<>();
    private int markScore;

    public Suspicion(Settings settings) {
        this.markScore = settings.anticheatMarkScore;
    }

    /** A config reload can change the threshold without restarting. */
    public void markScore(int markScore) {
        this.markScore = Math.max(1, markScore);
    }

    /** Adds a note; the weight decides how much it counts towards the mark. */
    public void record(String player, String check, String detail, int weight) {
        if (player == null || player.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        Deque<Flag> flags = players.computeIfAbsent(player, key -> new ArrayDeque<>());
        synchronized (flags) {
            Flag last = flags.peekLast();
            if (last != null && last.check.equals(check) && now - last.time < MERGE_MS) {
                last.count++;
                last.weight += weight;
                last.detail = detail;
                return;
            }
            flags.addLast(new Flag(now, check, detail, weight));
            while (flags.size() > MAX_NOTES) {
                flags.removeFirst();
            }
        }
    }

    /** What the HTTP layer shows for one player; no notes means an empty list. */
    public JsonObject json(String player) {
        long now = System.currentTimeMillis();
        Deque<Flag> flags = players.get(player);
        JsonArray list = new JsonArray();
        int score = 0;
        if (flags != null) {
            Map<String, List<Flag>> byCheck = new LinkedHashMap<>();
            synchronized (flags) {
                for (Flag flag : flags) {
                    if (now - flag.time <= KEEP_MS) {
                        byCheck.computeIfAbsent(flag.check, key -> new ArrayList<>()).add(flag);
                    }
                }
            }
            for (Map.Entry<String, List<Flag>> entry : byCheck.entrySet()) {
                List<Flag> group = entry.getValue();
                Flag last = group.get(group.size() - 1);
                int weight = 0;
                int count = 0;
                for (Flag flag : group) {
                    weight += flag.weight;
                    count += flag.count;
                }
                score += Math.min(PER_CHECK_CAP, weight);
                list.add(Json.obj(
                        "check", entry.getKey(),
                        "count", count,
                        "detail", last.detail,
                        "ago", (now - last.time) / 1000,
                        "weight", weight));
            }
        }
        return Json.obj("possible", score >= markScore, "score", score, "flags", list);
    }

    /** Forgets notes nobody refreshed for a while, and players that left. */
    public void cleanup() {
        long now = System.currentTimeMillis();
        players.entrySet().removeIf(entry -> {
            Deque<Flag> flags = entry.getValue();
            synchronized (flags) {
                while (!flags.isEmpty() && now - flags.peekFirst().time > KEEP_MS) {
                    flags.removeFirst();
                }
                return flags.isEmpty();
            }
        });
    }
}
