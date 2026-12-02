package com.lantz.mcpclient;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * Captures what one class logs, for tests where the log line is the behaviour under test (an
 * operator-facing warning, or the {@code _meta} record). Close it to detach.
 */
final class LogCapture implements AutoCloseable {

  private final Logger logger;
  private final Level previousLevel;
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

  private LogCapture(final Class<?> type) {
    logger = (Logger) LoggerFactory.getLogger(type);
    previousLevel = logger.getLevel();
    logger.setLevel(Level.DEBUG);
    appender.start();
    logger.addAppender(appender);
  }

  /**
   * Starts capturing everything {@code type}'s logger logs, debug included.
   *
   * @param type the class whose logger to capture
   * @return the capture; close it when done
   */
  static LogCapture of(final Class<?> type) {
    return new LogCapture(type);
  }

  /**
   * Returns the formatted messages logged so far.
   *
   * @return messages, oldest first
   */
  List<String> messages() {
    return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  /**
   * Returns the formatted messages logged so far at {@code level}.
   *
   * @param level the level to keep
   * @return messages, oldest first
   */
  List<String> messages(final Level level) {
    return appender.list.stream()
        .filter(e -> e.getLevel() == level)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  @Override
  public void close() {
    logger.detachAppender(appender);
    logger.setLevel(previousLevel);
  }
}
