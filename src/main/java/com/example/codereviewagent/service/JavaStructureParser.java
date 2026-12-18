package com.example.codereviewagent.service;

import com.github.javaparser.JavaToken;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.MethodDeclaration;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * 用 JavaParser 把 Java 源码解析成语法树（AST），提供两类确定性查询。
 * <p>
 * 解决的问题：CommentVerifier 的 grep 层只查"字符串在不在"，会被注释和字符串字面量骗——
 * {@code // TODO: divide 需要处理除零} 会让 {@code contains("divide")} 通过，
 * 而文件里根本没有 divide 方法。AST 按 token 类别过滤：只有
 * {@link JavaToken.Category#IDENTIFIER}（代码身份的标识符）参与匹配，
 * 注释（COMMENT）与字符串字面量（LITERAL）自动被排除。
 * <p>
 * 重要边界：AST 校验必须读<b>磁盘上的完整源文件</b>。diff 片段（含 {@code @@ -1,4 +1,4 @@}
 * 这类 hunk 头）不是合法 Java，直接喂给解析器会抛 ParseProblemException——
 * 所以本类只接受文件路径，由调用方负责从仓库定位文件。
 * 源码只在本地内存中解析，不进 prompt，不占一个 token 的上下文预算。
 */
@Service
public class JavaStructureParser {

    /** 仓库里递归查找文件时的深度与数量上限，防止误指向巨型目录时卡死。 */
    private static final int MAX_WALK_DEPTH = 12;

    /**
     * 在仓库根目录下按文件名递归查找源文件。
     *
     * @return 找到则返回路径；仓库不存在 / 遍历失败 / 没找到返回 empty
     */
    public Optional<Path> locate(String fileName, Path repoRoot) {
        if (repoRoot == null || !Files.isDirectory(repoRoot)) return Optional.empty();
        try (Stream<Path> walk = Files.walk(repoRoot, MAX_WALK_DEPTH)) {
            var matches = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName() != null
                            && p.getFileName().toString().equals(fileName))
                    .limit(2).toList();
            return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * 核心查询：标识符是否以"代码身份"出现在文件里（区别于注释/字符串里的提及）。
     * <p>
     * 用 token 类别判断而不是全文 contains：解析后逐个 token 看，
     * {@code IDENTIFIER} 且文本完全相等才算命中。同名前缀（divide vs dividend）
     * 也不会误判，因为 token 是完整词。
     *
     * @return true=以代码形式出现；false=只在注释或字符串里出现；empty=文件缺失或解析失败（无法判断）
     */
    public Optional<Boolean> occursInCode(Path file, String identifier) {
        if (identifier == null || identifier.isBlank()) return Optional.empty();
        try {
            CompilationUnit cu = StaticJavaParser.parse(file);
            return cu.getTokenRange().map(range -> {
                for (JavaToken t : range) {
                    if (t.getCategory() == JavaToken.Category.IDENTIFIER
                            && t.getText().equals(identifier)) {
                        return true;
                    }
                }
                return false;
            });
        } catch (Exception e) {
            // 解析失败（不完整文件、非 Java 内容等）→ 无法判断，调用方应回退到 grep 结论
            return Optional.empty();
        }
    }

    /**
     * 按"代码形态"反查方法：文件里恰好只有一个方法体符合这个形态时返回它的名字。
     * <p>
     * 用途是补 {@link #findMethodRange} 的缺口：模型没给方法名时（写成类名或干脆省略），
     * 靠规则对应的语法痕迹定位——R3 只可能出现在有除法的那个方法，R9 只可能出现在
     * 编译正则的那个方法。多个方法都符合就返回 empty：定位是增强，猜测是污染。
     *
     * @return 唯一匹配的方法名；无匹配 / 多个匹配 / 解析失败返回 empty
     */
    public Optional<String> findUniqueMethodByShape(Path file, java.util.regex.Pattern shape) {
        if (file == null || shape == null) return Optional.empty();
        try {
            CompilationUnit cu = StaticJavaParser.parse(file);
            java.util.List<String> hits = cu.findAll(MethodDeclaration.class).stream()
                    .filter(md -> shape.matcher(md.toString()).find())
                    .map(MethodDeclaration::getNameAsString)
                    .toList();
            return hits.size() == 1 ? Optional.of(hits.get(0)) : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * 方法名 → 它在该文件中的行号范围（Line Resolution 的正向用法）。
     * <p>
     * OCR 的分工原则：模型只判断"哪个方法有问题"，行号由程序算——
     * 模型报行号经常偏移（OCR 官方数据：复述代码 ≈30% 偏差），而 AST 的
     * {@code md.getRange()} 是语法确定的，不会错。
     *
     * @return "起-止" 行号字符串（起止相同只给一个数）；文件缺失 / 解析失败 / 方法不存在返回 empty
     */
    public Optional<String> findMethodRange(Path file, String methodName) {
        if (methodName == null || methodName.isBlank()) return Optional.empty();
        try {
            CompilationUnit cu = StaticJavaParser.parse(file);
            var matches = cu.findAll(MethodDeclaration.class).stream()
                    .filter(md -> md.getNameAsString().equals(methodName)
                            || md.getSignature().asString().equals(methodName))
                    .limit(2).toList();
            return matches.size() == 1 ? matches.stream()
                    .map(md -> md.getRange().map(r -> r.begin.line == r.end.line
                                    ? String.valueOf(r.begin.line)
                                    : r.begin.line + "-" + r.end.line)
                            .orElse(null))
                    .filter(java.util.Objects::nonNull)
                    .findFirst() : Optional.empty();
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * 行号 → 归属方法（Line Resolution 的反向用法，验证模型报的行号落在哪）。
     * 当前流水线未接线，预留给后续意见定位升级。
     *
     * @return 该行所属的方法名；文件缺失 / 解析失败 / 行号不属于任何方法返回 empty
     */
    public Optional<String> findEnclosingMethod(Path file, int line) {
        try {
            CompilationUnit cu = StaticJavaParser.parse(file);
            return cu.findAll(MethodDeclaration.class).stream()
                    .filter(md -> md.getRange()
                            .filter(r -> line >= r.begin.line && line <= r.end.line)
                            .isPresent())
                    .min(java.util.Comparator.comparingInt(md -> md.getRange()
                            .map(range -> range.end.line - range.begin.line).orElse(Integer.MAX_VALUE)))
                    .map(MethodDeclaration::getNameAsString);
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
