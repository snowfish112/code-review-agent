package com.example.codereviewagent.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 本地服务的路径边界。纯静态、无状态、不调模型，便于离线单测。
 * <p>
 * 为什么需要：服务默认监听 127.0.0.1，但一旦有人改成 0.0.0.0 或在共享机器上跑，
 * 无鉴权的 {@code /repo}（读任意仓库）和 {@code /reports/{name}}（读任意文件）
 * 就是两个任意文件读取入口。这里只做两件事：
 * <ol>
 *   <li>{@code /repo} 的路径必须落在配置的白名单根目录内；</li>
 *   <li>{@code /reports} 的文件名必须是本工具生成的两类前缀，且解析后仍在报告目录内。</li>
 * </ol>
 * 判定一律走 {@code toRealPath()}：先解掉 {@code ../} 和符号链接再比前缀，
 * 否则 {@code roots/home/../../etc} 这类路径能绕过 startsWith。
 */
public final class PathGuard {

    private PathGuard() {
    }

    /**
     * 解析逗号分隔的白名单根目录。只保留真实存在且是目录的项——
     * 一个笔误的根目录被丢弃，不影响其余合法根；全部失效时返回空列表（= 不额外限制）。
     */
    public static List<Path> parseRoots(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        List<Path> out = new ArrayList<>();
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (t.isEmpty()) continue;
            try {
                Path p = Path.of(t).toRealPath();
                if (Files.isDirectory(p)) out.add(p);
            } catch (Exception ignore) {
                // 不存在 / 无权限：丢弃，不让一个坏根目录拖垮整个白名单
            }
        }
        return out;
    }

    /**
     * candidate 是否落在任一白名单根目录内。
     * <p>
     * 白名单为空 = 不限制，保持旧行为（本地单人、未配置时的默认）；
     * candidate 不存在或无法解析真实路径 = 视为越界（不给"解析失败就放行"的口子）。
     */
    public static boolean within(Path candidate, List<Path> roots) {
        if (roots == null || roots.isEmpty()) return true;
        try {
            Path real = candidate.toRealPath();
            for (Path r : roots) {
                if (real.startsWith(r)) return true;
            }
            return false;
        } catch (IOException notExists) {
            return false;
        }
    }

    /**
     * 报告文件名 → 报告目录内的真实路径；非法名字返回 null。
     * <p>
     * 正则已挡掉分隔符与 {@code ..}；normalize + startsWith 是第二道保险，
     * 防止未来正则放宽后路径穿越回归。
     */
    public static Path resolveReport(Path reportDir, String name) {
        if (name == null || !name.matches("(review|eval)-report-[0-9A-Za-z:.\\-]+\\.json")) {
            return null;
        }
        Path base = reportDir.toAbsolutePath().normalize();
        Path target = base.resolve(name).normalize();
        return target.startsWith(base) ? target : null;
    }
}
