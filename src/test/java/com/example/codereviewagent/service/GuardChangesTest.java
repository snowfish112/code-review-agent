package com.example.codereviewagent.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GuardChangesTest {
    private static final String HEADER = "diff --git a/A.java b/A.java\n@@ -1,5 +1,3 @@\n";

    @Test void matchesGuardToTheExactAccess() {
        String patch = HEADER + " void f() {\n- if (i < rows.length) {\n  add(rows[i]);\n- }\n }";
        var finding = GuardChanges.scan(patch).get(0);
        assertTrue(finding.certain());
        assertEquals("f", finding.method());
        assertTrue(GuardChanges.scan(patch.replace("rows[i]", "rows[j]")).isEmpty());
        assertTrue(GuardChanges.scan(patch.replace("add(rows[i]);", "// add(rows[i]);")).isEmpty());
        assertTrue(GuardChanges.scan(patch.replace("- ", "+ ")).isEmpty());
    }

    @Test void scopeFallbackRejectsInventedOrGuardedClaims() throws Exception {
        var verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        String patch = HEADER + "+ if (node != null) {\n  node = node.refresh();\n+ }\n return node;";
        String prefix = "[R2] 文件:A.java | 方法:A | ";
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2", prefix
                + "未检查 node 是否为 null | 判空", patch).verdict());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2", prefix
                + "检查是否会继续读取 | 不要继续读取", patch).verdict());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:A.java | 方法:java:42 | 末尾越界 | 返回", patch).verdict());
    }

    @Test void fileHeadersAndOtherFilesAreNotMethodEvidence() throws Exception {
        var verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        String patch = HEADER + " void run() {\n+ obj.read();\n }\n"
                + "diff --git a/B.java b/B.java\n@@ -0,0 +1 @@\n+ other.read();";
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:A.java | 方法:java | obj 为 null | 判空", patch).verdict());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:A.java | 方法:run | other.read() 空指针 | 判空", patch).verdict());
        String prefix = HEADER + " void run() {\n+ if (data == null) {\n+ return;\n+ }\n data.read();";
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:A.java | 方法:run | 当 `data` 为 `null` 时异常 | 判空", prefix).verdict());
    }

    @Test void maintenanceClaimNeedsLocalComparison() throws Exception {
        var verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());
        String patch = HEADER + " void run() {\n+ obj.read();\n"
                + "diff --git a/B.java b/B.java\n@@ -0,0 +1 @@\n+ if (count == 7) return;";
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R8",
                "[R8] 文件:A.java | 方法:run | 签名错误 | 修改签名", patch).verdict());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R8",
                "[R8] 文件:A.java | 方法:java | 逻辑不清晰 | 重构", patch).verdict());
    }

    @Test void outerProtectionSurvives() {
        String patch = HEADER + " void f() {\n  if (obj == null) return;\n- if (obj != null) {\n  obj.run();\n- }\n }";
        assertTrue(GuardChanges.scan(patch).isEmpty());
    }

    @Test void missingSignatureIsNeverVerified() {
        var finding = GuardChanges.scan(HEADER + "- if (obj != null) {\n  obj.run();\n- }").get(0);
        assertFalse(finding.certain());
        assertTrue(finding.method().isEmpty());
    }

    @Test void checksTheDeletedHelperAgainstTheCaller() {
        String patch = HEADER + " void run() {\n- use(safe());\n+ use(parent().name());\n }\n"
                + "- private String safe() {\n- return parent() != null ? parent().name() : fallback();\n- }";
        assertEquals("run", GuardChanges.scan(patch).get(0).method());
        assertTrue(GuardChanges.scan(patch.replace("use(parent()", "use(other()")).isEmpty());
        assertTrue(GuardChanges.scan(patch.replace("use(safe()", "use(other()")).isEmpty());
    }

    @Test void overloadWarningRequiresAnActualNullReturnPath() {
        String patch = HEADER + "- public void emit(Integer n) {\n- if (n == null) return;\n- send(n);\n- }";
        var finding = GuardChanges.scan(patch).get(0);
        assertFalse(finding.certain());
        assertTrue(finding.issue().contains("emit(int)"));
        assertTrue(GuardChanges.scan(patch.replace("n == null", "n != null")).isEmpty());
    }

    @Test void cursorAdviceRequiresSameReceiver() {
        String patch = HEADER + "- if (pending) // only when needed\n- stream.advance();\n+ stream.readChar();";
        assertFalse(GuardChanges.scan(patch).get(0).certain());
        assertTrue(GuardChanges.scan(patch.replace("stream.readChar", "other.readChar")).isEmpty());
    }

    @Test void callerContextIsBoundedAndSkipsAmbiguousOverloads(@TempDir Path root) throws Exception {
        Path file = root.resolve("A.java");
        String source = "class A { String fetch(int i) { return null; } int size() { return fetch(1).length(); } }";
        Files.writeString(file, source);
        var slices = Map.of("size", new MethodBodies.Slice("A.java", "int size() { return fetch(1).length(); }"));
        String facts = CallContext.describe(root, slices);
        assertTrue(facts.contains("fetch(int)") && facts.contains("null") && facts.contains("解引用"), facts);
        Files.writeString(file, source.replace("class A {", "class A { String fetch(long i) {return null;}"));
        assertEquals("", CallContext.describe(root, slices));
        assertEquals("", CallContext.describe(null, slices));
    }
}
