package dev.servercontrol;

import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;

/**
 * Records chat on every server family: Paper's component-based
 * {@code AsyncChatEvent} where it exists, the plain {@code AsyncPlayerChatEvent}
 * on Spigot and CraftBukkit. The Paper event is registered through reflection
 * and receives a runtime-built executor, so no Paper class is linked when the
 * plugin runs on Spigot.
 */
public final class ChatListener {

    private ChatListener() {
    }

    /** @return true when the server's native chat event is used */
    public static boolean register(Plugin plugin, EventListeners events) {
        if (Compat.paper() && registerPaper(plugin, events)) {
            return true;
        }
        plugin.getServer().getPluginManager().registerEvents(new LegacyChatListener(events), plugin);
        return !Compat.paper();
    }

    @SuppressWarnings("unchecked")
    private static boolean registerPaper(Plugin plugin, EventListeners events) {
        try {
            Class<?> eventClass = Class.forName("io.papermc.paper.event.player.AsyncChatEvent");
            Method player = eventClass.getMethod("getPlayer");
            Method message = eventClass.getMethod("message");
            Method cancelled = eventClass.getMethod("isCancelled");
            Listener listener = new Listener() {
            };
            plugin.getServer().getPluginManager().registerEvent(
                    (Class<? extends Event>) eventClass, listener, EventPriority.MONITOR,
                    (l, event) -> {
                        try {
                            org.bukkit.entity.Player who = (org.bukkit.entity.Player) player.invoke(event);
                            String text = Compat.plain(message.invoke(event));
                            boolean wasCancelled = Boolean.TRUE.equals(cancelled.invoke(event));
                            events.recordChat(who.getName(), who.getUniqueId().toString(),
                                    text, "chat", wasCancelled);
                        } catch (Throwable ignored) {
                            // a chat event we cannot read: skip it, never break chat
                        }
                    }, plugin);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Chat as Spigot and CraftBukkit deliver it. */
    static final class LegacyChatListener implements Listener {

        private final EventListeners events;

        LegacyChatListener(EventListeners events) {
            this.events = events;
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onChat(AsyncPlayerChatEvent event) {
            events.recordChat(event.getPlayer().getName(),
                    event.getPlayer().getUniqueId().toString(),
                    event.getMessage(), "chat", event.isCancelled());
        }
    }
}
