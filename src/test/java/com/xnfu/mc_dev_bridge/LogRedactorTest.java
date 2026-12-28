package com.xnfu.mc_dev_bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.xnfu.mc_dev_bridge.logging.CapturedLogEntry;
import com.xnfu.mc_dev_bridge.logging.LogRedactor;
import com.xnfu.mc_dev_bridge.logging.LogRingBufferAppender;
import java.util.Arrays;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.Test;

final class LogRedactorTest {
    @Test
    void filtersHeadersJsonUrlsAndLauncherArguments() {
        String input = "Authorization: Bearer fake.one==\nAuthorization: Basic fakeTwo==\n"
                + "bEaReR fakeThree ?access_token=fakeFour&count=2 --accessToken, fakeFive "
                + "{\"clientSecret\":\"fake six\\\" more\", \"api-key\": \"fakeSeven\"} "
                + "--password 'fake eight' refreshToken=fakeNine";
        String expected = "Authorization: Bearer [REDACTED]\nAuthorization: Basic [REDACTED]\n"
                + "bEaReR [REDACTED] ?access_token=[REDACTED]&count=2 --accessToken, [REDACTED] "
                + "{\"clientSecret\":\"[REDACTED]\", \"api-key\": \"[REDACTED]\"} "
                + "--password '[REDACTED]' refreshToken=[REDACTED]";
        assertEquals(expected, LogRedactor.redact(input));
        assertEquals(expected, LogRedactor.redact(expected));
    }

    @Test
    void preservesOrdinaryTextAndDoesNotTruncateStandaloneErrors() {
        assertNull(LogRedactor.redact(null));
        String ordinary = "Registered minecraft:stone, token count=7, tokenizer=ok, pass=2";
        assertSame(ordinary, LogRedactor.redact(ordinary));
        String longText = "a".repeat(9000);
        assertEquals(longText + " token=[REDACTED]", LogRedactor.redact(longText + " token=fake"));
    }

    @Test
    void storesOnlyFilteredFieldsInBothRingsAndDiagnostics() {
        LogRingBufferAppender appender = new LogRingBufferAppender(100);
        Throwable cause = new IllegalArgumentException("apiKey=fakeCause");
        Throwable error = new IllegalStateException("password=fakeError", cause);
        error.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("sample", "method", "secret=fakeFrame", 1)
        });
        appender.append(Log4jLogEvent.newBuilder().setLevel(Level.ERROR)
                .setLoggerName("token=fakeLogger").setThreadName("token=fakeThread")
                .setMessage(new SimpleMessage("request token=fakeMessage")).setThrown(error).build());
        CapturedLogEntry entry = appender.query("ALL", null, false, null, 0, 0, 1).entries().getFirst();
        assertFalse(entry.toJson().toString().contains("fake"));
        assertTrue(entry.stackTrace().stream().anyMatch(line -> line.contains("apiKey=[REDACTED]")));
        assertTrue(appender.query("ALL", "fake", false, null, 0, 0, 1).entries().isEmpty());
        assertSame(entry, appender.query("WARN", null, false, null, 0, 0, 1).entries().getFirst());
        var diagnostics = appender.captureWindowWarningsAndErrors(0, 1);
        assertEquals(1, diagnostics.errorCount());
        assertSame(entry, diagnostics.capturedLogs().getFirst());
    }

    @Test
    void boundsOversizedFieldsAndMasksUnterminatedQuotedValues() {
        LogRingBufferAppender appender = new LogRingBufferAppender(100);
        String large = "x".repeat(8192);
        Throwable error = new RuntimeException(large);
        StackTraceElement[] frames = new StackTraceElement[100];
        Arrays.fill(frames, new StackTraceElement("sample", "method", large, 1));
        error.setStackTrace(frames);
        appender.recordForTest("WARN", large, "password=\"fake " + large + "\"", error);
        var entry = appender.query("WARN", null, false, null, 0, 0, 1).entries().getFirst();
        assertEquals("password=\"[REDACTED]... [truncated]", entry.message());
        assertEquals(512, entry.loggerName().length());
        assertEquals(4096, entry.throwableMessage().length());
        assertTrue(entry.stackTrace().stream().mapToInt(String::length).sum() <= 16384);
        assertEquals("... [stack truncated]", entry.stackTrace().getLast());
    }
}
