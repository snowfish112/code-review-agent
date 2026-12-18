package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * /repo 白名单与 /reports 文件名边界的离线回归。
 * 这些都是纯路径逻辑，不启 Spring、不调模型，秒级完成。
 */
@DisplayName("安全边界：路径守卫")
class SecurityBoundaryTest {

    @TempDir
    Path temp;

    @Test
    @DisplayName("within：白名单为空时放行（本地单人默认行为不变）")
    void 空白名单放行() {
        assertTrue(PathGuard.within(temp, List.of()));
        assertTrue(PathGuard.within(temp, null));
    }

    @Test
    @DisplayName("within：白名单内放行，白名单外拒绝")
    void 白名单内外() throws Exception {
        Path inside = Files.createDirectory(temp.resolve("repo"));
        List<Path> roots = List.of(temp.toRealPath());
        assertTrue(PathGuard.within(inside, roots), "白名单内的仓库应放行");

        Path outside = Files.createTempDirectory("cra-outside");
        assertFalse(PathGuard.within(outside, roots), "白名单外的目录必须拒绝");
    }

    @Test
    @DisplayName("within：用 ../ 穿越也绕不过白名单")
    void 点点点绕不过() throws Exception {
        Path repo = Files.createDirectory(temp.resolve("inner"));
        Path escape = repo.resolve("../../");
        assertFalse(PathGuard.within(escape, List.of(repo.toRealPath())),
                "解析 ../../ 后不在白名单内，必须拒绝");
    }

    @Test
    @DisplayName("within：不存在的路径按越界处理，不给\"解析失败就放行\"的口子")
    void 不存在视为越界() throws Exception {
        Path roots = Files.createDirectory(temp.resolve("root"));
        assertFalse(PathGuard.within(roots.resolve("no-such-repo"), List.of(roots.toRealPath())));
    }

    @Test
    @DisplayName("parseRoots：丢弃不存在项，保留合法目录")
    void 解析根目录() throws Exception {
        List<Path> roots = PathGuard.parseRoots(root() + ", /no/such/dir/cra-xyz, ");
        assertEquals(1, roots.size(), "只应保留真实存在的那个根目录");
        assertEquals(temp.toRealPath(), roots.get(0));
    }

    @Test
    @DisplayName("parseRoots：空白输入返回空列表")
    void 空白根目录() {
        assertTrue(PathGuard.parseRoots(null).isEmpty());
        assertTrue(PathGuard.parseRoots("   ").isEmpty());
    }

    @Test
    @DisplayName("resolveReport：合法文件名落在报告目录内")
    void 合法报告名() {
        Path p = PathGuard.resolveReport(temp, "review-report-2026-12-14T00-00-00Z.json");
        assertNotNull(p);
        assertTrue(p.startsWith(temp.toAbsolutePath().normalize()));
        assertNotNull(PathGuard.resolveReport(temp, "eval-report-2026-12-14T00-00-00Z.json"));
    }

    @Test
    @DisplayName("resolveReport：路径穿越 / 非法前缀 / 分隔符一律拒绝")
    void 非法报告名() {
        assertNull(PathGuard.resolveReport(temp, "../review-report-x.json"), ".. 必须拒绝");
        assertNull(PathGuard.resolveReport(temp, "review-report-../../etc/passwd.json"), "内嵌 .. 必须拒绝");
        assertNull(PathGuard.resolveReport(temp, "review-report-a/b.json"), "路径分隔符必须拒绝");
        assertNull(PathGuard.resolveReport(temp, "secret.json"), "非本工具前缀必须拒绝");
        assertNull(PathGuard.resolveReport(temp, "review-history.json"), "其它 JSON 必须拒绝");
        assertNull(PathGuard.resolveReport(temp, null));
    }

    private String root() {
        return temp.toString();
    }
}
