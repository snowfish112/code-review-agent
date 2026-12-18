package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 行号定位器（OCR 的 Line Resolution 本地化）的行为锁定。
 * 核心契约：定位成功才重写并打"AST 定位"标记；任何环节失败都原样返回——定位是增强，不是门槛。
 */
class AstLineResolverTest {

    private final AstLineResolver resolver = new AstLineResolver(new JavaStructureParser());

    @TempDir
    Path repoRoot;

    @Test
    @DisplayName("文件+方法都能定位：重写为 AST 算出的真实行号")
    void 定位成功重写行号() throws Exception {
        Files.writeString(repoRoot.resolve("Calculator.java"), """
                public class Calculator {
                    int add(int a, int b) { return a + b; }

                    int divide(int a, int b) {
                        return a / b;
                    }
                }
                """);
        String out = resolver.annotate(
                "[R3] 文件:Calculator.java | 方法:divide | 除零 | 除数未检查 | 加判空",
                repoRoot);
        // divide 在源文件第 4-6 行——这个行号是 AST 算的，不是模型报的
        assertEquals("[R3] 文件:Calculator.java:4-6（AST 定位） | 方法:divide | 除零 | 除数未检查 | 加判空", out);
    }

    @Test
    @DisplayName("模型多写了行号：被程序算的行号覆盖")
    void 模型行号被覆盖() throws Exception {
        Files.writeString(repoRoot.resolve("Calculator.java"), """
                public class Calculator {
                    int divide(int a, int b) { return a / b; }
                }
                """);
        String out = resolver.annotate(
                "[R3] 文件:Calculator.java:99 | 方法:divide | 除零 | 除数未检查 | 加判空",
                repoRoot);
        assertEquals("[R3] 文件:Calculator.java:2（AST 定位） | 方法:divide | 除零 | 除数未检查 | 加判空", out);
    }

    @Test
    @DisplayName("没有 方法: 字段：原样返回，不硬定位")
    void 无方法字段原样返回() {
        String comment = "[R3] 文件:Calculator.java:3 | 除零 | 除数未检查 | 加判空";
        assertEquals(comment, resolver.annotate(comment, repoRoot));
    }

    @Test
    @DisplayName("方法不在文件里（写了类名/编造）：原样返回，不重写")
    void 方法不存在原样返回() throws Exception {
        Files.writeString(repoRoot.resolve("Calculator.java"), """
                public class Calculator {
                    int add(int a, int b) { return a + b; }
                }
                """);
        String comment = "[R2] 文件:Calculator.java | 方法:Calculator | 可维护性 | 类缺少说明 | 补注释";
        assertEquals(comment, resolver.annotate(comment, repoRoot));
    }

    @Test
    @DisplayName("diff 模式（repoRoot=null）：跳过定位，原样返回")
    void diff模式原样返回() {
        String comment = "[R3] 文件:Calculator.java | 方法:divide | 除零 | 除数未检查 | 加判空";
        assertEquals(comment, resolver.annotate(comment, null));
    }

    // ---------- 方法字段退化的三种兜底（c06 实测：模型把方法字段写成类名） ----------

    @Test
    @DisplayName("方法字段写成类名，正文提到「xxx方法」：仍能定位到真实行号")
    void 类名加正文提示可定位() throws Exception {
        Files.writeString(repoRoot.resolve("OrderService.java"), """
                class OrderService {
                    void printTop() {
                        System.out.println("x");
                    }

                    Object findByUser(String user) {
                        return null;
                    }
                }
                """);
        // 模型把第二个字段写成类名，但正文说了"在findByUser方法中"
        String out = resolver.annotate(
                "[R6] 文件:OrderService.java | OrderService | 资源未关闭 | 在findByUser方法中创建的Statement未关闭 | 用try-with-resources",
                repoRoot, "R6");
        assertTrue(out.contains("OrderService.java:6-8（AST 定位）"), out);
    }

    @Test
    @DisplayName("格式漂移（省掉「方法:」标签，第二段裸方法名）：照样定位")
    void 裸第二段可定位() throws Exception {
        Files.writeString(repoRoot.resolve("Calculator.java"), """
                class Calculator {
                    int add(int a, int b) { return a + b; }

                    int divide(int a, int b) {
                        return a / b;
                    }
                }
                """);
        String out = resolver.annotate(
                "[R3] 文件:Calculator.java | divide | 除零 | 除数未检查 | 加判空",
                repoRoot, "R3");
        assertTrue(out.contains("Calculator.java:4-6（AST 定位）"), out);
    }

    @Test
    @DisplayName("完全没给方法名：按规则形态唯一匹配定位，并标注为「按规则形态」")
    void 规则形态唯一匹配可定位() throws Exception {
        Files.writeString(repoRoot.resolve("Calculator.java"), """
                class Calculator {
                    int add(int a, int b) { return a + b; }

                    int divide(int a, int b) {
                        return a / b;
                    }
                }
                """);
        // 只有 divide 里出现除法 → R3 的形态唯一命中；标注必须与"模型指认"区分开
        String out = resolver.annotate(
                "[R3] 文件:Calculator.java | Calculator | 除零 | 除数未检查 | 加判空",
                repoRoot, "R3");
        assertTrue(out.contains("Calculator.java:4-6（AST 按规则形态定位）"), out);
    }

    @Test
    @DisplayName("多个方法都符合规则形态：不猜，原样返回")
    void 形态多匹配不定位() throws Exception {
        Files.writeString(repoRoot.resolve("Calculator.java"), """
                class Calculator {
                    int div1(int a, int b) { return a / b; }
                    int div2(int a, int b) { return a % b; }
                }
                """);
        String comment = "[R3] 文件:Calculator.java | Calculator | 除零 | 除数未检查 | 加判空";
        assertEquals(comment, resolver.annotate(comment, repoRoot, "R3"));
    }
}
