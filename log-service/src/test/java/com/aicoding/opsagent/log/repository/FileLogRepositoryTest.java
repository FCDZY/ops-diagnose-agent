package com.aicoding.opsagent.log.repository;

import com.aicoding.opsagent.log.dto.LogEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class FileLogRepositoryTest {

    private static final String SAMPLE = String.join("\n",
            "2026-12-15 20:00:01.123 ERROR [http-nio-8080-exec-3] c.a.s.c.ShortLinkController - Redis 命令超时 traceId=abc12345def67890",
            "java.lang.RuntimeException: boom",
            "    at com.example.Foo.bar(Foo.java:10)",
            "2026-12-15 20:00:02.000 WARN [http-nio-8080-exec-4] c.a.s.service.RedirectService - HikariPool connection timeout traceId=xyz98765",
            "2026-12-15 20:00:03.000 INFO [http-nio-8080-exec-5] c.a.s.c.ShortLinkController - request ok");

    private static final LocalDateTime FROM = LocalDateTime.parse("2026-12-15T19:59:00");
    private static final LocalDateTime TO = LocalDateTime.parse("2026-12-15T20:01:00");

    @Test
    void parsesMainLineAndJoinsStackContinuation(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("shortlink.log");
        Files.writeString(file, SAMPLE, StandardCharsets.UTF_8);
        FileLogRepository repository = new FileLogRepository(file.toString(), "shortlink-service");

        List<LogEntry> errors = repository.search("shortlink-service", "ERROR", null, FROM, TO, 10);

        assertThat(errors).hasSize(1);
        LogEntry entry = errors.get(0);
        assertThat(entry.level()).isEqualTo("ERROR");
        assertThat(entry.traceId()).isEqualTo("abc12345def67890");
        assertThat(entry.message()).contains("Redis 命令超时").contains("boom").contains("Foo.java:10");
    }

    @Test
    void filtersByKeywordCaseInsensitively(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("shortlink.log");
        Files.writeString(file, SAMPLE, StandardCharsets.UTF_8);
        FileLogRepository repository = new FileLogRepository(file.toString(), "shortlink-service");

        List<LogEntry> matched = repository.search("shortlink-service", null, "hikari", FROM, TO, 10);

        assertThat(matched).hasSize(1);
        assertThat(matched.get(0).traceId()).isEqualTo("xyz98765");
        assertThat(matched.get(0).level()).isEqualTo("WARN");
    }

    @Test
    void otherServiceOrMissingFileReturnsEmpty(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("shortlink.log");
        Files.writeString(file, SAMPLE, StandardCharsets.UTF_8);
        FileLogRepository repository = new FileLogRepository(file.toString(), "shortlink-service");

        assertThat(repository.search("other-service", null, null, FROM, TO, 10)).isEmpty();
        assertThat(repository.knownServices()).containsExactly("shortlink-service");
        assertThat(repository.sourceName()).startsWith("file(");

        FileLogRepository missing = new FileLogRepository(dir.resolve("nope.log").toString(), "shortlink-service");
        assertThat(missing.search("shortlink-service", null, null, FROM, TO, 10)).isEmpty();
    }
}
