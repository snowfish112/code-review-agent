package com.example.codereviewagent.service;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 原子 JSON 写：先写同目录临时文件，再 {@code ATOMIC_MOVE} 覆盖目标。
 * <p>
 * 为什么需要：{@code om.writeValue(target)} 是"打开截断 → 逐字节写"，
 * 进程在写到一半被 kill（本地工具很常见：Ctrl+C、IDE 停止、断电），
 * 目标文件就留下半截 JSON，下次读取直接抛解析异常。
 * <p>
 * 先写临时文件再原子重命名的收益：任何时刻目标文件要么是旧版本、要么是新版本，
 * 不存在"写了一半"的中间态。文件系统不支持原子移动时回退到普通 REPLACE_EXISTING
 * （比不做好，只是少了极端断电下的保证）。
 */
public final class AtomicJsonWriter {

    private AtomicJsonWriter() {
    }

    public static void write(ObjectMapper om, Path target, Object value) throws IOException {
        Path abs = target.toAbsolutePath().normalize();
        Path dir = abs.getParent();
        if (dir != null) Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, ".tmp-", ".json");
        try {
            om.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), value);
            try {
                Files.move(tmp, abs, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            // 移动成功后 tmp 已不存在；失败时清掉，别在目录里堆 .tmp-* 垃圾。
            Files.deleteIfExists(tmp);
        }
    }
}
