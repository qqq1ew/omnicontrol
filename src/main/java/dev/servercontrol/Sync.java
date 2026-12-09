package dev.servercontrol;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs Bukkit API calls on the server main thread and hands the result back to
 * an HTTP worker thread.
 */
public final class Sync {

    private static JavaPlugin plugin;
    private static int timeoutSeconds = 15;

    private Sync() {
    }

    public static void init(JavaPlugin owningPlugin, int seconds) {
        plugin = owningPlugin;
        timeoutSeconds = seconds;
    }

    public static <T> T call(Callable<T> task) {
        if (Bukkit.isPrimaryThread()) {
            try {
                return task.call();
            } catch (ApiException e) {
                throw e;
            } catch (Exception e) {
                throw ApiException.internal(message(e), e);
            }
        }
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    future.complete(task.call());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                }
            });
        } catch (IllegalStateException e) {
            throw new ApiException(503, Lang.tr("api_shutting_down"));
        }
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new ApiException(504, Lang.tr("api_main_timeout", "seconds", timeoutSeconds));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(500, Lang.tr("api_interrupted"));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof ApiException api) {
                throw api;
            }
            throw ApiException.internal(message(cause), cause);
        }
    }

    public static void run(Runnable task) {
        call(() -> {
            task.run();
            return null;
        });
    }

    public static void runLater(Runnable task, long delayTicks) {
        Bukkit.getScheduler().runTaskLater(plugin, task, delayTicks);
    }

    private static String message(Throwable t) {
        if (t == null) {
            return "unknown error";
        }
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.toString() : message;
    }
}
