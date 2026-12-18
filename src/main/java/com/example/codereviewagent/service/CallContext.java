package com.example.codereviewagent.service;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.stmt.ReturnStmt;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** One-hop, same-type evidence only. Do not send neighboring source or literals. */
final class CallContext {
    static String describe(Path root, Map<String, MethodBodies.Slice> slices) {
        if (root == null) return "";
        var facts = new LinkedHashSet<String>();
        for (String file : slices.values().stream().map(MethodBodies.Slice::file).distinct().limit(8).toList()) {
            try {
                Path source = root.resolve(file).toRealPath();
                if (!source.startsWith(root.toRealPath()) || !Files.isRegularFile(source) || Files.size(source) > 256000) continue;
                var cu = StaticJavaParser.parse(source);
                for (var type : cu.getTypes()) {
                    for (var caller : type.getMethods()) {
                        for (var call : caller.findAll(MethodCallExpr.class)) {
                            if (call.getScope().isPresent() && !call.getScope().get().isThisExpr()) continue;
                            if (call.findAncestor(MethodDeclaration.class).orElse(null) != caller
                                    || call.findAncestor(TypeDeclaration.class).orElse(null) != type) continue;
                            List<MethodDeclaration> targets = type.getMethodsByName(call.getNameAsString()).stream()
                                    .filter(m -> m.getParameters().size() == call.getArguments().size()).toList();
                            if (targets.size() != 1 || targets.get(0) == caller) continue;
                            var target = targets.get(0);
                            if (!changed(file, caller, slices) && !changed(file, target, slices)) continue;
                            if (call.getScope().filter(e -> e.asThisExpr().getTypeName().isPresent()).isPresent()) continue;
                            boolean returnsNull = target.findAll(ReturnStmt.class).stream().anyMatch(r ->
                                    r.findAncestor(MethodDeclaration.class).orElse(null) == target
                                    && r.findAncestor(com.github.javaparser.ast.expr.LambdaExpr.class).isEmpty()
                                    && r.getExpression().filter(e -> e.isNullLiteralExpr()).isPresent());
                            boolean chained = call.getParentNode().orElse(null) instanceof MethodCallExpr next
                                    && next.getScope().orElse(null) == call;
                            String fact = type.getNameAsString() + "." + caller.getNameAsString() + " → "
                                    + target.getSignature() + (returnsNull ? " 有返回 null 的分支" : "")
                                    + (chained ? "，调用方直接解引用结果" : "");
                            if (fact.length() <= 140) facts.add(fact);
                            if (facts.size() >= 4) return render(facts);
                        }
                    }
                }
            } catch (Exception ignored) {
                // Missing or unparsable working tree: retain diff-only behavior.
            }
        }
        return render(facts);
    }

    private static boolean changed(String file, MethodDeclaration method, Map<String, MethodBodies.Slice> slices) {
        var slice = slices.get(method.getNameAsString());
        return slice != null && file.equals(slice.file());
    }

    private static String render(LinkedHashSet<String> facts) {
        return facts.isEmpty() ? "" : "同类调用线索（按名称与参数个数匹配，仅辅助判断变更，不单独评论）：\n"
                + String.join("\n", facts) + "\n";
    }
}
