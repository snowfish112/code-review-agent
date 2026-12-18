package com.example.codereviewagent.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BoundaryRegressionTest {

    @Test
    void checksTheArrayAndIndexFromTheDeletedCondition() {
        var checks = List.of("if (index < values.length) {");
        assertTrue(BoundaryRegression.lostArrayGuard(
                new MethodBodies.Slice("Record.java", "return values[index];", checks)));
        assertFalse(BoundaryRegression.lostArrayGuard(
                new MethodBodies.Slice("Record.java", "return other[index];", checks)));
        assertFalse(BoundaryRegression.lostArrayGuard(new MethodBodies.Slice(
                "Record.java", "if (values.length <= index) return null; return values[index];", checks)));
    }

    @Test
    void defersConstructorContractsAndDoesNotBorrowOtherObjects() throws Exception {
        String diff = """
                diff --git a/Header.java b/Header.java
                @@ -1,3 +1,3 @@
                 Map copy() {
                -    return this.header == null ? null : new LinkedHashMap<>(this.header);
                +    return new LinkedHashMap<>(this.header);
                 }
                """;
        var verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        assertEquals(CommentVerifier.Verdict.UNVERIFIED, verifier.verify("R2",
                "[R2] 文件:Header.java | 方法:copy | header 未判空 | 恢复原有空值检查", diff).verdict());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:Header.java | 方法:copy | other 未判空 | 检查 other", diff).verdict());
    }
    @Test
    void existingGenericMethodGuardCannotBeBorrowedFromUnrelatedParameter() throws Exception {
        String diff = """
                diff --git a/Record.java b/Record.java
                @@ -1,4 +1,5 @@
                 <T extends Map<String, String>> T fill(T output) {
                +    if (mapping == null) return output;
                     for (String key : mapping.keySet()) output.put(key, "");
                     return output;
                 }
                """;
        var verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:Record.java | 方法:fill | 未处理mapping为null的情况 | 添加判空", diff).verdict());
    }
    @Test
    void analyzesOnlyTheVisiblePrefixOfAnIncompleteMethod() throws Exception {
        String diff = """
                diff --git a/Record.java b/Record.java
                @@ -1,2 +1,3 @@
                 <T extends Map<String, String>> T fill(T output) {
                +    if (mapping == null) return output;
                     for (String key : mapping.keySet()) {
                """;
        var verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:Record.java | 方法:fill | 未处理mapping为null的情况 | 添加判空", diff).verdict());
        assertEquals(CommentVerifier.Verdict.UNVERIFIED, verifier.verify("R2",
                "[R2] 文件:Record.java | 方法:fill | 可能出现越界 | 检查索引", diff).verdict());
    }
    @Test
    void missingMethodDeclarationDoesNotBypassVisibleR7Shape() throws Exception {
        String diff = """
                diff --git a/Translator.java b/Translator.java
                @@ -4,3 +4,3 @@
                     for (int offset = 0; offset < consumed; offset++) {
                -        pos += Character.charCount(Character.codePointAt(input, offset));
                +        pos += Character.charCount(Character.codePointAt(input, pos));
                     }
                """;
        var verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R7",
                "[R7] 文件:Translator.java | 方法:translate | pos 的字符边界可能越界 | 检查边界", diff).verdict());
    }
}
