package dev.servercontrol;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

/**
 * Taps the server console log into the ring buffer and the event stream.
 */
public final class LogCapture {

    private Logger root;
    private AbstractAppender appender;
    private final State state;
    private final SseHub hub;
    private final int threshold;

    private LogCapture(State state, SseHub hub, int threshold) {
        this.state = state;
        this.hub = hub;
        this.threshold = threshold;
    }

    public static LogCapture install(State state, SseHub hub, Settings settings) {
        try {
            LogCapture capture = new LogCapture(state, hub, Level.toLevel(settings.logLevel, Level.INFO).intLevel());
            AbstractAppender appender = new AbstractAppender("ServerControlConsole", null, null, false, Property.EMPTY_ARRAY) {
                @Override
                public void append(LogEvent event) {
                    capture.accept(event);
                }
            };
            appender.start();
            Logger root = (Logger) LogManager.getRootLogger();
            root.addAppender(appender);
            capture.root = root;
            capture.appender = appender;
            return capture;
        } catch (Throwable t) {
            java.util.logging.Logger.getLogger("Server Control").warning("Console log capture is unavailable: " + t);
            return null;
        }
    }

    private void accept(LogEvent event) {
        try {
            if (event.getLevel().intLevel() > threshold) {
                return;
            }
            String message = event.getMessage() == null ? "" : event.getMessage().getFormattedMessage();
            if (event.getThrown() != null) {
                message = message + " | " + event.getThrown();
            }
            message = stripAnsi(message);
            State.LogLine line = new State.LogLine(
                    event.getTimeMillis(),
                    event.getLevel().name(),
                    event.getLoggerName(),
                    Util.truncate(message, 4000)
            );
            RingBuffer.Item<State.LogLine> item = state.logs.add(line);
            hub.broadcast("log", line.toJson(item.id()));
        } catch (Throwable ignored) {
            // never break logging because of us
        }
    }

    public void uninstall() {
        try {
            if (root != null && appender != null) {
                root.removeAppender(appender);
                appender.stop();
            }
        } catch (Throwable ignored) {
        }
    }

    /** ANSI colours and Minecraft's section signs, which the console adds but a phone screen doesn't want. */
    static String stripAnsi(String value) {
        if (value == null) {
            return "";
        }
        return value
                .replaceAll("\u001B\\[[0-9;?]*[A-Za-z]", "")
                .replaceAll("§[0-9a-fk-orA-FK-OR]", "");
    }
}
