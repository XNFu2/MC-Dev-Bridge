package com.xnfu.mc_dev_bridge.logging;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Configuration;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;

/**
 * In-memory Log4j2 ring buffer appender providing:
 * <ul>
 *     <li>Main configurable ring buffer for all log levels (default 8000 entries);</li>
 *     <li>Dedicated configurable (default 4000-entry) WARN/ERROR/FATAL ring buffer so high-volume DEBUG/INFO logs in large modpacks never evict warnings or errors.</li>
 * </ul>
 * Uses only public Log4j2 core APIs for Java 21 / Java 25 compatibility.
 */
public final class LogRingBufferAppender extends AbstractAppender {
    public static final String APPENDER_NAME = "McDevBridgeRingBuffer";
    private static final int MAX_STACK_LINES = 80;
    private static final int MAX_MESSAGE_LENGTH = 4096;
    private static final int MAX_NAME_LENGTH = 512;
    private static final int MAX_STACK_LENGTH = 16384;
    private static final String TRUNCATED = "... [truncated]";
    private static final String STACK_TRUNCATED = "... [stack truncated]";
    private static final int MAX_CAPACITY = 50000;
    private static final int DEFAULT_WARN_CAPACITY = 4000;

    private final Object lock = new Object();
    private final Ring main;
    private final Ring warnings;
    private final Evictions evictedWarnings = new Evictions();
    private final Evictions evictedErrors = new Evictions();
    // Only the writer holding lock may advance this, after publishing to both rings.
    private volatile long latestSeq;

    public LogRingBufferAppender(int capacity) {
        this(capacity, DEFAULT_WARN_CAPACITY);
    }

    public LogRingBufferAppender(int capacity, int warnBufferCapacity) {
        super(APPENDER_NAME, null, PatternLayout.createDefaultLayout(), false, Property.EMPTY_ARRAY);
        // Mixin can log while holding its transformer lock. Resolve and initialize LogRedactor
        // before publishing this appender so the first callback never needs its class-loader lock.
        capture("", MAX_NAME_LENGTH);
        main = new Ring(capacity, null);
        warnings = new Ring(warnBufferCapacity, entry -> {
            Evictions dropped = entry.levelInt() <= Level.ERROR.intLevel() ? evictedErrors : evictedWarnings;
            dropped.record(entry.seq());
        });
    }

    public static LogRingBufferAppender install(int capacity) {
        return install(capacity, DEFAULT_WARN_CAPACITY);
    }

    public static LogRingBufferAppender install(int capacity, int warnBufferCapacity) {
        if (LogManager.getContext(false) instanceof LoggerContext ctx) {
            Configuration config = ctx.getConfiguration();
            LoggerConfig root = config.getRootLogger();
            if (root.getAppenders().get(APPENDER_NAME) instanceof LogRingBufferAppender existing) {
                existing.resize(capacity, warnBufferCapacity);
                return existing;
            }
            LogRingBufferAppender appender = new LogRingBufferAppender(capacity, warnBufferCapacity);
            appender.start();
            config.addAppender(appender);
            root.addAppender(appender, Level.ALL, null);
            ctx.updateLoggers();
            return appender;
        }
        LogRingBufferAppender fallback = new LogRingBufferAppender(capacity, warnBufferCapacity);
        fallback.start();
        return fallback;
    }

    public static void uninstall() {
        if (LogManager.getContext(false) instanceof LoggerContext ctx) {
            Configuration config = ctx.getConfiguration();
            LoggerConfig root = config.getRootLogger();
            if (root.getAppenders().get(APPENDER_NAME) instanceof LogRingBufferAppender existing) {
                root.removeAppender(APPENDER_NAME);
                existing.stop();
                ctx.updateLoggers();
            }
        }
    }

    public void resize(int newCapacity) {
        synchronized (lock) {
            main.resize(newCapacity);
        }
    }

    public void resize(int newCapacity, int warnBufferCapacity) {
        synchronized (lock) {
            main.resize(newCapacity);
            warnings.resize(warnBufferCapacity);
        }
    }

    public long currentSeq() {
        return latestSeq;
    }

    public int bufferedCount() {
        synchronized (lock) {
            return main.size;
        }
    }

    public int warnErrorBufferedCount() {
        synchronized (lock) {
            return warnings.size;
        }
    }

    public int capacity() {
        synchronized (lock) {
            return main.entries.length;
        }
    }

    public int warnBufferCapacity() {
        synchronized (lock) {
            return warnings.entries.length;
        }
    }

    @Override
    public void append(LogEvent event) {
        store(event.getTimeMillis(), event.getThreadName(), event.getLevel(), event.getLoggerName(),
                event.getMessage() != null ? event.getMessage().getFormattedMessage() : "", event.getThrown());
    }

    public void recordForTest(String levelName, String loggerName, String message, Throwable thrown) {
        store(System.currentTimeMillis(), Thread.currentThread().getName(), parseLevel(levelName),
                loggerName, message, thrown);
    }

    private void store(long epochMs, String thread, Level level, String logger, String message, Throwable thrown) {
        // Extract mutable event data outside the lock. The event may be recycled by Log4j.
        thread = capture(thread, MAX_NAME_LENGTH);
        logger = capture(logger, MAX_NAME_LENGTH);
        String levelName = capture(level.name(), MAX_NAME_LENGTH);
        message = capture(message, MAX_MESSAGE_LENGTH);
        String throwableClass = thrown != null ? capture(thrown.getClass().getName(), MAX_NAME_LENGTH) : null;
        String throwableMessage = thrown != null ? capture(thrown.getMessage(), MAX_MESSAGE_LENGTH) : null;
        List<String> stack = thrown != null ? formatThrowable(thrown, throwableClass, throwableMessage) : List.of();
        synchronized (lock) {
            CapturedLogEntry entry = new CapturedLogEntry(latestSeq + 1, epochMs, null, thread, levelName,
                    level.intLevel(), logger != null ? logger : "", message != null ? message : "",
                    throwableClass, throwableMessage, stack);
            main.add(entry);
            if (entry.levelInt() <= Level.WARN.intLevel()) {
                warnings.add(entry);
            }
            latestSeq = entry.seq();
        }
    }

    /** Include all entries committed by the time the lock is acquired. */
    public WindowDiagnostics captureWindowWarningsAndErrors(long afterSeq, int maxEntries) {
        if (afterSeq >= latestSeq) return WindowDiagnostics.empty();
        return captureWindowWarningsAndErrors(afterSeq, Long.MAX_VALUE, maxEntries);
    }

    /** Counts in (afterSeq, endSeq] include verifiable evictions. Captured logs only contain retained entries. */
    public WindowDiagnostics captureWindowWarningsAndErrors(long afterSeq, long endSeq, int maxEntries) {
        if (afterSeq >= endSeq) {
            return WindowDiagnostics.empty();
        }
        CapturedLogEntry[] window;
        boolean lost;
        int droppedWarn;
        int droppedError;
        synchronized (lock) {
            lost = evictedWarnings.overlaps(afterSeq, endSeq) || evictedErrors.overlaps(afterSeq, endSeq);
            if (!lost && (warnings.size == 0 || warnings.at(warnings.size - 1).seq() <= afterSeq)) {
                return WindowDiagnostics.empty();
            }
            droppedWarn = evictedWarnings.lowerBound(afterSeq, endSeq);
            droppedError = evictedErrors.lowerBound(afterSeq, endSeq);
            window = warnings.copy(warnings.firstAfter(afterSeq), warnings.firstAfter(endSeq));
        }
        int errors = 0;
        List<CapturedLogEntry> captured = new ArrayList<>(Math.min(window.length, Math.max(0, maxEntries)));
        for (CapturedLogEntry entry : window) {
            if (entry.levelInt() <= Level.ERROR.intLevel()) {
                errors++;
            }
            if (captured.size() < maxEntries) {
                captured.add(entry);
            }
        }
        return new WindowDiagnostics(window.length - errors + droppedWarn, errors + droppedError,
                lost || captured.size() < window.length, captured, lost);
    }

    public QueryResult query(String minLevelName, String keyword, boolean useRegex, String loggerPrefix,
                             long afterSeq, long sinceEpochMs, int limit) {
        return query(minLevelName, keyword, useRegex, loggerPrefix, afterSeq, sinceEpochMs, limit, false);
    }

    public QueryResult query(String minLevelName, String keyword, boolean useRegex, String loggerPrefix,
                             long afterSeq, long sinceEpochMs, int limit, boolean oldestFirst) {
        Level minLevel = parseLevel(minLevelName);
        int maxIntLevel = minLevel.intLevel();
        boolean useWarnErrorPool = maxIntLevel <= Level.WARN.intLevel();
        int safeLimit = Math.max(1, Math.min(limit, 500));

        Pattern regexPattern = null;
        String lowerKeyword = null;
        if (keyword != null && !keyword.isEmpty()) {
            if (useRegex) {
                try {
                    regexPattern = Pattern.compile(keyword, Pattern.CASE_INSENSITIVE);
                } catch (PatternSyntaxException ex) {
                    throw new IllegalArgumentException("Invalid regex pattern: " + ex.getMessage(), ex);
                }
            } else {
                lowerKeyword = keyword.toLowerCase(Locale.ROOT);
            }
        }

        CapturedLogEntry[] candidates;
        long latest;
        int totalBuffered;
        long oldestSeq;
        boolean historyLost;
        synchronized (lock) {
            Ring ring = useWarnErrorPool ? warnings : main;
            latest = latestSeq;
            totalBuffered = ring.size;
            oldestSeq = ring.size == 0 ? 0 : ring.at(0).seq();
            historyLost = ring.lastEvictedSeq > afterSeq;
            int from = ring.firstAfter(afterSeq);
            int to = ring.size;
            // The default query and unfiltered WARN query match every entry of their respective rings.
            // Keep one extra result for hasMore. Text and regex work must never block log producers.
            if ((minLevel == Level.ALL || minLevel == Level.WARN) && regexPattern == null && lowerKeyword == null
                    && (loggerPrefix == null || loggerPrefix.isEmpty()) && sinceEpochMs <= 0) {
                if (oldestFirst) {
                    to = Math.min(to, from + safeLimit + 1);
                } else {
                    from = Math.max(from, to - safeLimit - 1);
                }
            }
            candidates = ring.copy(from, to);
        }

        List<CapturedLogEntry> matches = new ArrayList<>();
        boolean hasMore = false;
        for (int i = 0; i < candidates.length; i++) {
            CapturedLogEntry entry = candidates[oldestFirst ? i : candidates.length - 1 - i];
            if (sinceEpochMs > 0 && entry.timestampEpochMs() < sinceEpochMs) {
                continue;
            }
            if (entry.levelInt() > maxIntLevel) {
                continue;
            }
            if (loggerPrefix != null && !loggerPrefix.isEmpty() && !entry.loggerName().startsWith(loggerPrefix)) {
                continue;
            }
            if (regexPattern != null) {
                if (!matchesRegex(entry, regexPattern)) {
                    continue;
                }
            } else if (lowerKeyword != null) {
                if (!matchesKeyword(entry, lowerKeyword)) {
                    continue;
                }
            }
            if (matches.size() == safeLimit) {
                hasMore = true;
                break;
            }
            matches.add(entry);
        }
        if (!oldestFirst) {
            Collections.reverse(matches);
        }
        return new QueryResult(latest, totalBuffered, matches, oldestSeq, historyLost, hasMore);
    }

    /**
     * Two sequence markers per severity, with no retained message or stack. A window extending through
     * the latest entry can always detect a missing severity. For bounded historical windows only count
     * proven hits: a gap between the markers may consist entirely of other log levels.
     */
    private static final class Evictions {
        private long first;
        private long last;
        private long count;

        void record(long seq) {
            if (count++ == 0) first = seq;
            last = seq;
        }

        boolean overlaps(long after, long end) {
            return count != 0 && last > after && first <= end;
        }

        int lowerBound(long after, long end) {
            if (!overlaps(after, end)) return 0;
            if (first > after && last <= end) return (int) Math.min(count, Integer.MAX_VALUE - MAX_CAPACITY);
            return first > after || last <= end ? 1 : 0;
        }
    }

    /** Chronological indexing for both dense and sparse sequence numbers. All access is guarded by lock. */
    private static final class Ring {
        private final Consumer<CapturedLogEntry> onEviction;
        private CapturedLogEntry[] entries;
        private int start;
        private int size;
        private long lastEvictedSeq;

        Ring(int capacity, Consumer<CapturedLogEntry> onEviction) {
            this.onEviction = onEviction;
            entries = new CapturedLogEntry[bounded(capacity)];
        }

        private static int bounded(int capacity) {
            return Math.max(100, Math.min(capacity, MAX_CAPACITY));
        }

        CapturedLogEntry at(int index) {
            return entries[(start + index) % entries.length];
        }

        void add(CapturedLogEntry entry) {
            if (size == entries.length) {
                lastEvictedSeq = entries[start].seq();
                if (onEviction != null) onEviction.accept(entries[start]);
                entries[start] = entry;
                start = (start + 1) % entries.length;
            } else {
                entries[(start + size) % entries.length] = entry;
                size++;
            }
        }

        int firstAfter(long seq) {
            int lo = 0;
            int hi = size;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (at(mid).seq() <= seq) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }

        CapturedLogEntry[] copy(int from, int to) {
            CapturedLogEntry[] result = new CapturedLogEntry[to - from];
            int offset = (start + from) % entries.length;
            int first = Math.min(result.length, entries.length - offset);
            System.arraycopy(entries, offset, result, 0, first);
            if (first < result.length) {
                System.arraycopy(entries, 0, result, first, result.length - first);
            }
            return result;
        }

        void resize(int capacity) {
            int target = bounded(capacity);
            if (target == entries.length) {
                return;
            }
            CapturedLogEntry[] next = new CapturedLogEntry[target];
            int skip = Math.max(0, size - target);
            if (skip > 0) {
                lastEvictedSeq = at(skip - 1).seq();
                if (onEviction != null) {
                    for (int i = 0; i < skip; i++) onEviction.accept(at(i));
                }
            }
            for (int i = skip; i < size; i++) {
                next[i - skip] = at(i);
            }
            entries = next;
            size -= skip;
            start = 0;
        }
    }

    private static boolean matchesKeyword(CapturedLogEntry entry, String lowerKeyword) {
        if (entry.message().toLowerCase(Locale.ROOT).contains(lowerKeyword)) {
            return true;
        }
        if (entry.loggerName().toLowerCase(Locale.ROOT).contains(lowerKeyword)) {
            return true;
        }
        if (entry.throwableClass() != null && entry.throwableClass().toLowerCase(Locale.ROOT).contains(lowerKeyword)) {
            return true;
        }
        return entry.throwableMessage() != null && entry.throwableMessage().toLowerCase(Locale.ROOT).contains(lowerKeyword);
    }

    private static boolean matchesRegex(CapturedLogEntry entry, Pattern pattern) {
        if (pattern.matcher(entry.message()).find() || pattern.matcher(entry.loggerName()).find()) {
            return true;
        }
        if (entry.throwableClass() != null && pattern.matcher(entry.throwableClass()).find()) {
            return true;
        }
        return entry.throwableMessage() != null && pattern.matcher(entry.throwableMessage()).find();
    }

    private static Level parseLevel(String levelName) {
        if (levelName == null || levelName.isBlank()) {
            return Level.ALL;
        }
        return Level.toLevel(levelName.trim().toUpperCase(Locale.ROOT), Level.INFO);
    }

    private static String capture(String text, int limit) {
        if (text == null) return null;
        // Bound work even for very large inputs. An unfinished quoted value is masked through EOF.
        boolean clipped = text.length() > limit;
        String safe = LogRedactor.redact(clipped ? text.substring(0, limit) : text);
        if (!clipped && safe.length() <= limit) return safe;
        int end = Math.min(safe.length(), limit - TRUNCATED.length());
        if (end > 0 && Character.isHighSurrogate(safe.charAt(end - 1))) end--;
        return safe.substring(0, end) + TRUNCATED;
    }

    private static List<String> formatThrowable(Throwable thrown, String type, String message) {
        List<String> lines = new ArrayList<>();
        Throwable current = thrown;
        int remaining = MAX_STACK_LENGTH - STACK_TRUNCATED.length();
        outer:
        for (int depth = 0; current != null && depth < 5; depth++) {
            if (depth > 0) {
                type = capture(current.getClass().getName(), MAX_NAME_LENGTH);
                message = capture(current.getMessage(), MAX_MESSAGE_LENGTH);
            }
            String header = (depth == 0 ? "" : "Caused by: ") + type + (message != null ? ": " + message : "");
            if (lines.size() >= MAX_STACK_LINES - 1 || header.length() > remaining) break;
            lines.add(header);
            remaining -= header.length();
            for (StackTraceElement el : current.getStackTrace()) {
                if (lines.size() >= MAX_STACK_LINES - 1) break outer;
                String frame = "    at " + capture(el.toString(), MAX_MESSAGE_LENGTH);
                if (frame.length() > remaining) break outer;
                lines.add(frame);
                remaining -= frame.length();
            }
            current = current.getCause();
        }
        if (current != null) lines.add(STACK_TRUNCATED);
        return List.copyOf(lines);
    }

    public record WindowDiagnostics(
            int warnCount,
            int errorCount,
            boolean truncated,
            List<CapturedLogEntry> capturedLogs,
            boolean countsLowerBound
    ) {
        private static final WindowDiagnostics EMPTY = new WindowDiagnostics(0, 0, false, List.of());

        public WindowDiagnostics(int warnCount, int errorCount, boolean truncated, List<CapturedLogEntry> capturedLogs) {
            this(warnCount, errorCount, truncated, capturedLogs, false);
        }

        public static WindowDiagnostics empty() {
            return EMPTY;
        }
    }

    public record QueryResult(
            long latestSeq,
            int totalBuffered,
            List<CapturedLogEntry> entries,
            long oldestSeq,
            boolean historyLost,
            boolean hasMore
    ) {
        public QueryResult(long latestSeq, int totalBuffered, List<CapturedLogEntry> entries) {
            this(latestSeq, totalBuffered, entries, entries.isEmpty() ? 0L : entries.get(0).seq(), false, false);
        }
    }
}
