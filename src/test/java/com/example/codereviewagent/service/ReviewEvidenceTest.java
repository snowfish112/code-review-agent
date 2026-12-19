package com.example.codereviewagent.service;

import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class ReviewEvidenceTest {
    ReviewEvidenceTest() throws java.io.IOException {}
    private final CommentVerifier verifier = new CommentVerifier(new RuleCatalog(), new JavaStructureParser());

    private CommentVerifier.Verdict check(String body) {
        String diff = "diff --git a/F.java b/F.java\n--- a/F.java\n+++ b/F.java\n@@ -0,0 +1,3 @@\n"
                + "+int share(int sum,int n){\n+" + body + "\n+}\n";
        return verifier.verify("R3", "[R3] 文件:F.java | 方法:share | 除零 | 判零", diff).verdict();
    }

    @Test void zeroMustBeExcludedOnPathToDivision() {
        for (String test : new String[]{"n <= 0", "0L >= n", "n >= 0", "0 <= n"})
            assertEquals(CommentVerifier.Verdict.REJECT, check("if (" + test + ") return 0; return sum/n;"));
        assertEquals(CommentVerifier.Verdict.REJECT, check("if (n > 0) return sum/n; return 0;"));
        for (String test : new String[]{"if(n < 0) return 0;", "if(n <= 0) return 0; n = sum;",
                "if(n >= 0)", "if(sum > 0){ if(n <= 0) return 0; }"})
            assertEquals(CommentVerifier.Verdict.PASS, check(test + " return sum/n;"));
    }

    @Test void guardedPartialAndMissingOperator() {
        String diff = "diff --git a/F.java b/F.java\n--- a/F.java\n+++ b/F.java\n@@ -0,0 +1,3 @@\n"
                + "+void dump(Map data) {\n+if (data == null) { return; }\n+for(Object o : data.entrySet()) {\n";
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:F.java | 方法:dump | 没有检查 data 是否为 null | 加判空", diff).verdict());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R3",
                "[R3] 文件:F.java | 方法:dump | 除数为0 | 检查除数", diff).verdict());
    }

    @Test void groundedOnlyWithinBoundMethod() {
        String text = "[R6] 文件:F.java | 方法:read | 关闭连接 | 直接关闭";
        var item = new CodeReviewService.Item("R6", text, false);
        String body = "ResultSet read(Connection c){Statement s=c.createStatement();return s.executeQuery(sql);}";
        var advice = new EvidenceAdvice(Map.of("read", new MethodBodies.Slice("a/F.java", body)));
        assertTrue(advice.refine(item).contains("消费后"));
        assertEquals(text, advice.refine(new CodeReviewService.Item("R6", text, true)));
        assertEquals(text, new EvidenceAdvice(Map.of("read",new MethodBodies.Slice("G.java",body))).refine(item));
        assertEquals(text, new EvidenceAdvice(Map.of()).refine(item));
    }

    @Test void partialHunkCannotProveResourceOrConstructorClaim() {
        String diff = "diff --git a/F.java b/F.java\n--- a/F.java\n+++ b/F.java\n@@ -2,2 +2,2 @@\n"
                + " if (arg.length()>0) return normalize(arg);\n+tokens.next();\n return null;\n";
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R6",
                "[R6] 文件:F.java | 方法:normalize | tokens.next() 资源泄漏 | 关闭", diff).verdict());
        assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                "[R2] 文件:F.java | 方法:F | 空指针 | 判空", diff).verdict());
    }

    @Test void removedGuardSupportsFieldEvenWithoutFieldType() {
        String diff = "diff --git a/F.java b/F.java\n--- a/F.java\n+++ b/F.java\n@@ -1,4 +1,3 @@\n"
                + " String take(){\n- if (q.isEmpty()) return null;\n return q.get(0);\n }\n";
        var item = new CodeReviewService.Item("R2","[R2] 文件:F.java | 方法:take | I/O | 缓存",false);
        assertTrue(new EvidenceAdvice(MethodBodies.ofWithFile(diff)).refine(item).contains("isEmpty"));
    }

    @Test void initializedIndexAndNewGuardAreNotNewNullSources() {
        String diff = "diff --git a/F.java b/F.java\n--- a/F.java\n+++ b/F.java\n@@ -1,4 +1,6 @@\n"
                + " int fetch(){\n final int pos = index();\n+ if (pos < rows.length) {\n return rows[pos];\n+ }\n return -1;\n }\n";
        for (String claim : new String[]{"pos 未初始化", "rows 可能为 null"})
            assertEquals(CommentVerifier.Verdict.REJECT, verifier.verify("R2",
                    "[R2] 文件:F.java | 方法:fetch | " + claim + " | 加检查", diff).verdict());
    }

    @Test void localQueryAndParameterAreBoundSeparately() {
        String body = "void load(String id){String q = \"SELECT * FROM t WHERE id=\" + id; stmt.executeQuery(q);}";
        var item = new CodeReviewService.Item("R7","[R7] 文件:F.java | 方法:load | URL | 配置",false);
        var advice = new EvidenceAdvice(Map.of("load", new MethodBodies.Slice("F.java",body)));
        assertTrue(advice.refine(item).contains("PreparedStatement"));
        var reassigned = new EvidenceAdvice(Map.of("load",new MethodBodies.Slice("F.java",
                body.replace("stmt.", "q = another(); stmt."))));
        assertEquals(item.text(), reassigned.refine(item));
    }

    @Test void unchangedArithmeticNeedsRelevantChange() {
        String method = "int part(int x, int n){return x / n * 10;}";
        var unrelated = new MethodBodies.Slice("A.java",method,java.util.List.of(),"audit(x);","log(x);");
        assertFalse(CommentVerifier.changedArithmetic(unrelated,"R1"));
        assertFalse(CommentVerifier.changedArithmetic(unrelated,"R3"));
        assertFalse(CommentVerifier.changedArithmetic(unrelated,"R8"));
        assertTrue(CommentVerifier.changedArithmetic(new MethodBodies.Slice("A.java",method,
                java.util.List.of(),"","if(n <= 0) return 0;"),"R3"));
        assertTrue(CommentVerifier.changedArithmetic(new MethodBodies.Slice("A.java",method,
                java.util.List.of(),"n = count();",""),"R3"));
        assertFalse(CommentVerifier.changedArithmetic(new MethodBodies.Slice("A.java",method,
                java.util.List.of(),"if (x / n == 2)","if (x / n == 3)"),"R3"));
    }

    @Test void businessEvidenceDoesNotGuessOnBadResponse() {
        assertNull(BusinessEvidence.from(Map.of("diff","x")));
        assertThrows(IllegalArgumentException.class, () -> BusinessEvidence.from(Map.of("before","x")));
        var sample = new BusinessEvidence("positive","1","1","0");
        assertEquals("REVIEW", sample.decide("{\"preferred\":\"B\"}"));
        assertEquals("CLEAR", sample.decide("{\"preferred\":\"A\"}"));
        assertEquals("UNCERTAIN", sample.decide("{\"preferred\":\"unknown\"}"));
        for (String raw : new String[]{"{}", "null", "{\"preferred\":\"A\",\"preferred\":\"B\"}", "{\"preferred\":\"B\"} x"})
            assertEquals("INVALID", sample.decide(raw));
        assertEquals("UNCHANGED", new BusinessEvidence("c","x","0","0").evaluate(null,null));
    }
}
