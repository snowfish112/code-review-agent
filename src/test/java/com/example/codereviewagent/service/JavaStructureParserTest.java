package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JavaStructureParser 的行为锁定。
 * <p>
 * occursInCode 是 CommentVerifier AST 层的依据，注释 vs 代码的分界必须钉住；
 * findEnclosingMethod（行号→方法）当前未接线，属于预留能力，先锁行为防漂移。
 */
class JavaStructureParserTest {

    private final JavaStructureParser parser = new JavaStructureParser();

    @TempDir
    Path tmp;

    @Test
    @DisplayName("occursInCode：代码里声明的方法命中")
    void 代码身份命中() throws Exception {
        Path f = tmp.resolve("A.java");
        Files.writeString(f, """
                public class A {
                    int divide(int a, int b) { return a / b; }
                }
                """);
        assertEquals(Optional.of(true), parser.occursInCode(f, "divide"));
    }

    @Test
    @DisplayName("occursInCode：注释与字符串里的提及不算")
    void 注释字符串不算() throws Exception {
        Path f = tmp.resolve("A.java");
        Files.writeString(f, """
                public class A {
                    // TODO: divide 需要处理除零
                    int add(int a, int b) { String s = "divide"; return a + b; }
                }
                """);
        assertEquals(Optional.of(false), parser.occursInCode(f, "divide"));
    }

    @Test
    @DisplayName("occursInCode：同名前缀不误判（dividend ≠ divide）")
    void 同名前缀不误判() throws Exception {
        Path f = tmp.resolve("A.java");
        Files.writeString(f, """
                public class A {
                    int dividend(int a, int b) { return a / b; }
                }
                """);
        assertEquals(Optional.of(false), parser.occursInCode(f, "divide"));
    }

    @Test
    @DisplayName("occursInCode：解析失败返回 empty（调用方回退 grep）")
    void 解析失败返回空() throws Exception {
        Path f = tmp.resolve("A.java");
        Files.writeString(f, "not java @@ -1,4 +1,4 @@");
        assertTrue(parser.occursInCode(f, "divide").isEmpty());
    }

    @Test
    @DisplayName("findEnclosingMethod：按行号反查归属方法")
    void 行号反查方法() throws Exception {
        Path f = tmp.resolve("A.java");
        Files.writeString(f, """
                public class A {
                    int add(int a, int b) { return a + b; }

                    int divide(int a, int b) {
                        return a / b;
                    }
                }
                """);
        // divide 方法体在第 5 行
        assertEquals(Optional.of("divide"), parser.findEnclosingMethod(f, 5));
        // add 方法体在第 2 行
        assertEquals(Optional.of("add"), parser.findEnclosingMethod(f, 2));
    }

    @Test
    @DisplayName("findMethodRange：方法名 → 真实行号范围（Line Resolution 正向）")
    void 方法名算行号() throws Exception {
        Path f = tmp.resolve("A.java");
        Files.writeString(f, """
                public class A {
                    int add(int a, int b) { return a + b; }

                    int divide(int a, int b) {
                        return a / b;
                    }
                }
                """);
        assertEquals(Optional.of("2"), parser.findMethodRange(f, "add"));
        assertEquals(Optional.of("4-6"), parser.findMethodRange(f, "divide"));
    }

    @Test
    @DisplayName("findMethodRange：方法不存在返回 empty，不给错行号")
    void 方法不存在无行号() throws Exception {
        Path f = tmp.resolve("A.java");
        Files.writeString(f, "public class A { int add(int a, int b) { return a + b; } }");
        assertTrue(parser.findMethodRange(f, "divide").isEmpty());
        assertTrue(parser.findMethodRange(f, null).isEmpty());
    }
    @Test
    void refusesAmbiguousOverloadsAndNestedMethods(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = dir.resolve("Sample.java");
        java.nio.file.Files.writeString(file, """
                class Sample {
                    void run(int n) {}
                    void run(String s) {}
                    void refresh() {}
                    class Nested { void refresh() {} }
                }
                """);
        assertTrue(parser.findMethodRange(file, "run").isEmpty());
        assertEquals(Optional.of("3"), parser.findMethodRange(file, "run(String)"));
        assertTrue(parser.findMethodRange(file, "refresh").isEmpty());
    }
    @Test
    void locatesAnonymousMethodAndLambdaOwner(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = dir.resolve("Callbacks.java");
        java.nio.file.Files.writeString(file, """
                class Callbacks {
                    void configure() {
                        Runnable lambda = () -> System.out.println("lambda");
                        Runnable anonymous = new Runnable() {
                            public void run() {
                                System.out.println("anonymous");
                            }
                        };
                    }
                }
                """);
        assertEquals(Optional.of("configure"), parser.findEnclosingMethod(file, 3));
        assertEquals(Optional.of("run"), parser.findEnclosingMethod(file, 6));
    }
}
