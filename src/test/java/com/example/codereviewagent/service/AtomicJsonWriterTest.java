package com.example.codereviewagent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("JSON 原子写")
class AtomicJsonWriterTest {

    private final ObjectMapper om = new ObjectMapper();

    @TempDir
    Path dir;

    @Test
    @DisplayName("写入后可被原样读回")
    void 写入可读回() throws Exception {
        Path f = dir.resolve("a.json");
        AtomicJsonWriter.write(om, f, Map.of("k", "v"));
        Map<?, ?> back = om.readValue(f.toFile(), Map.class);
        assertEquals("v", back.get("k"));
    }

    @Test
    @DisplayName("覆盖已有文件，且不残留 .tmp- 临时文件")
    void 覆盖且无残留() throws Exception {
        Path f = dir.resolve("b.json");
        AtomicJsonWriter.write(om, f, Map.of("n", 1));
        AtomicJsonWriter.write(om, f, Map.of("n", 2));
        Map<?, ?> back = om.readValue(f.toFile(), Map.class);
        assertEquals(2, back.get("n"));
        try (Stream<Path> s = Files.list(dir)) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().startsWith(".tmp-")),
                    "临时文件应在移动后清理干净");
        }
    }

    @Test
    @DisplayName("目标目录不存在时自动创建")
    void 自动建目录() throws Exception {
        Path f = dir.resolve("sub/deep/c.json");
        AtomicJsonWriter.write(om, f, Map.of("x", true));
        assertTrue(Files.isRegularFile(f));
    }
}
