package com.example.codereviewagent.service;

import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Compare guards within a single hunk. Never infer a method from another hunk. */
final class GuardChanges {
    private static final String ID = "[a-zA-Z_$][\\w$]*";
    private static final Pattern GUARD = Pattern.compile("if\\((" + ID + ")(!=null|==null|<" + ID + "\\.length)\\)\\{");
    private static final Pattern COPY = Pattern.compile("return ((?:this\\.)?" + ID
            + ") == null \\? null : (new (?:HashMap|LinkedHashMap|TreeMap|ArrayList|HashSet|LinkedHashSet)(?:<[^()]*>)?\\(\\1\\));");
    private static final Map<String, String> BOX = Map.of("Boolean","boolean","Integer","int","Long","long",
            "Double","double","Float","float","Short","short","Byte","byte","Character","char");

    record Finding(String file, String method, String subject, String issue, String fix, boolean certain) {
        String text() {
            return "[R2] 文件:" + file + (method.isEmpty() ? "" : " | 方法:" + method)
                    + " | " + issue + " | " + fix;
        }
    }

    static List<Finding> scan(String diff) {
        List<Finding> out = new ArrayList<>();
        for (String part : diff.split("(?m)^diff --git ")) {
            String header = part.lines().findFirst().orElse("");
            int start = header.lastIndexOf(" b/");
            if (start < 0 || !header.endsWith(".java")) continue;
            String file = header.substring(start + 3);
            if (!file.matches("[\\w./$-]+")) continue;
            for (String chunk : part.split("(?m)(?=^@@ )")) {
                if (!chunk.startsWith("@@ ")) continue;
                List<String> lines = chunk.lines().skip(1).filter(l -> !l.isEmpty()).toList();
                List<String> minus = code(lines, '-');
                if (minus.isEmpty()) continue;
                List<String> plus = code(lines, '+');
                String patch = "diff --git a/" + file + " b/" + file + "\n" + chunk;
                var methods = MethodBodies.of(patch);
                String method = methods.size() == 1 ? methods.keySet().iterator().next() : "";
                if (!method.isEmpty() && !plus.isEmpty() && !methods.get(method).contains(plus.get(0))) method = "";
                if (plus.size() == 1 && minus.size() == 2) cursor(file, method, minus, plus.get(0), out);
                if (plus.isEmpty()) {
                    removedGuard(file, method, methods.getOrDefault(method, ""), lines, minus, out);
                    boxed(file, minus, part, out);
                } else if (plus.size() == 1 && !method.isEmpty()) {
                    var copy = COPY.matcher(minus.get(0));
                    if (minus.size() == 1 && copy.matches() && plus.get(0).equals("return " + copy.group(2) + ";")) {
                        String var = copy.group(1);
                        out.add(new Finding(file, method, var, var + " 为 null 时直接传给复制构造器会抛出 NullPointerException",
                                "恢复原来的空值分支，为 null 时直接返回 null", true));
                    }
                    if (minus.size() > 1) inline(file, method, minus, plus.get(0), out);
                }
            }
        }
        return out;
    }

    private static List<String> code(List<String> lines, char sign) {
        return lines.stream().filter(l -> l.charAt(0) == sign).map(l -> l.substring(1).trim())
                .filter(l -> !l.isBlank()).toList();
    }

    // An unconditional consuming read replaces a guarded cursor movement.
    // EOF behavior depends on the API, so report this only as a conditional risk.
    private static void cursor(String file, String method, List<String> minus, String added, List<Finding> out) {
        String guard = CommentVerifier.stripComments(minus.get(0)).trim();
        if (!guard.matches("if\\s*\\([^;{}]+\\)")) return;
        var move = Pattern.compile("(" + ID + ")\\.(?:advance|skip|next|moveNext)\\(\\);").matcher(minus.get(1));
        if (!move.matches()) return;
        String receiver = move.group(1);
        if (!added.matches(Pattern.quote(receiver) + "\\.(?:consume|next|readChar|removeFirst)\\(\\);")
                || added.equals(minus.get(1))) return;
        out.add(new Finding(file, method, receiver, "原先有条件的游标移动改为无条件执行 " + added
                + " 若输入已经耗尽且读取要求有剩余元素，会在末尾越界",
                "恢复原条件和推进操作，或先确认还有可读元素再读取，并测试输入末尾", false));
    }

    private static void removedGuard(String file, String method, String body, List<String> lines,
                                     List<String> minus, List<Finding> out) {
        if (minus.size() < 2 || !minus.get(minus.size()-1).equals("}")) return;
        var check = GUARD.matcher(minus.get(0).replaceAll("\\s+", ""));
        if (!check.matches()) return;
        String var = check.group(1), condition = check.group(2);
        boolean early = condition.equals("==null");
        if (early ? minus.size() != 3 || !minus.get(1).matches("return(?: " + ID + ")?;") : minus.size() != 2) return;
        int i = 0;
        while (i < lines.size() && !lines.get(i).startsWith("-")) i++;
        if (early) {
            if (i+2 >= lines.size() || !lines.get(i+1).startsWith("-") || !lines.get(i+2).startsWith("-")) return;
            i += 2;
        }
        if (++i >= lines.size() || !lines.get(i).startsWith(" ")) return;
        if (!early && (i+1 >= lines.size() || !lines.get(i+1).matches("-\\s*}\\s*"))) return;
        String use = CommentVerifier.stripStrings(CommentVerifier.stripComments(lines.get(i))).replaceAll("\\s+", "");
        if (!body.contains(lines.get(i).trim())) method = "";
        String before = CommentVerifier.stripComments(lines.subList(0, i).stream()
                .filter(l -> l.startsWith(" ")).collect(java.util.stream.Collectors.joining("\n")));
        String compact = before.replaceAll("\\s+", "");
        if (condition.startsWith("<")) {
            if (compact.contains(var + condition) || compact.contains(var + ">=" + condition.substring(1))) return;
        } else if (compact.contains(var + "!=null") || compact.contains(var + "==null")
                || compact.contains("requireNonNull(" + var + ")")) return;
        if (use.contains("->") || use.contains("?") || use.contains("&&") || use.contains("||")
                || use.startsWith("if(")) return;
        boolean scoped = !method.isEmpty();
        if (condition.startsWith("<")) {
            String array = condition.substring(1, condition.indexOf('.'));
            String access = array + "[" + var + "]";
            if (Pattern.compile("(?<![\\w$.])" + Pattern.quote(access)).matcher(use).find())
                out.add(new Finding(file, method, access, "移除上界检查后，" + var + " >= " + array
                        + ".length 时访问 " + access + " 会越界", "恢复 " + var + condition + " 条件，只在范围内访问", scoped));
        } else {
            var deref = Pattern.compile("(?<![\\w$.])" + Pattern.quote(var) + "\\.(" + ID + ")\\(").matcher(use);
            if (!deref.find() || use.contains("==null") || use.contains("!=null")) return;
            out.add(new Finding(file, method, var, "删除空值保护后，" + var + " 为 null 时调用 "
                    + var + "." + deref.group(1) + "() 会抛出 NullPointerException",
                    early ? "恢复空值分支中的 " + minus.get(1) : "恢复 if (" + var + " != null) 保护原语句", scoped));
        }
    }

    // Match the deleted helper's guarded branch to the exact expression inlined at its caller.
    private static void inline(String file, String method, List<String> minus, String added, List<Finding> out) {
        try {
            var helper = StaticJavaParser.parseMethodDeclaration(String.join("\n", minus.subList(1, minus.size())));
            if (!helper.isPrivate() || !helper.getParameters().isEmpty() || helper.getBody().isEmpty()
                    || helper.getBody().get().getStatements().size() != 1) return;
            var expr = helper.getBody().get().getStatement(0).asReturnStmt().getExpression().orElseThrow();
            if (!(expr instanceof ConditionalExpr ternary) || !(ternary.getCondition() instanceof BinaryExpr test)
                    || test.getOperator() != BinaryExpr.Operator.NOT_EQUALS || !test.getRight().isNullLiteralExpr()
                    || !(ternary.getThenExpr() instanceof MethodCallExpr call)
                    || !call.getScope().filter(test.getLeft()::equals).isPresent()) return;
            var old = StaticJavaParser.parseStatement(minus.get(0));
            var calls = old.findAll(MethodCallExpr.class, c -> c.getScope().isEmpty() && c.getArguments().isEmpty()
                    && c.getNameAsString().equals(helper.getNameAsString()));
            if (calls.size() != 1 || !calls.get(0).replace(call.clone()) || !old.equals(StaticJavaParser.parseStatement(added))) return;
            out.add(new Finding(file, method, test.getLeft().toString(), "内联 " + helper.getNameAsString()
                    + " 丢失了备用分支，" + test.getLeft() + " 为 null 时调用 " + call.getNameAsString()
                    + " 会抛出 NullPointerException", "恢复辅助方法或保留其空值回退分支", true));
        } catch (RuntimeException incomplete) {
            // Incomplete statements cannot establish the call edge.
        }
    }

    private static void boxed(String file, List<String> minus, String part, List<Finding> out) {
        if (!minus.get(0).contains("public ")) return;
        try {
            var md = StaticJavaParser.parseMethodDeclaration(String.join("\n", minus));
            if (!md.isPublic() || md.isAnnotationPresent("Override") || md.getParameters().size() != 1) return;
            var arg = md.getParameter(0);
            String type = arg.getTypeAsString(), name = md.getNameAsString();
            if (!BOX.containsKey(type) || !md.getBody().isPresent() || md.getBody().get().getStatements().isEmpty()) return;
            var guard = md.getBody().get().getStatement(0).asIfStmt();
            if (!guard.getCondition().toString().equals(arg.getNameAsString() + " == null")
                    || guard.getThenStmt().findFirst(com.github.javaparser.ast.stmt.ReturnStmt.class).isEmpty()) return;
            if (Pattern.compile("(?m)^\\+.*\\b" + name + "\\s*\\(\\s*" + type + "\\b").matcher(part).find()) return;
            out.add(new Finding(file, name, type, "删除处理 null 的 " + name + "(" + type
                    + ") 后，若调用改为匹配 " + name + "(" + BOX.get(type)
                    + ")，传入值为 null 的包装类型变量会在进入方法前自动拆箱并抛出 NullPointerException",
                    "核对剩余重载和直接调用者，保留包装类型入口及原空值分支", false));
        } catch (RuntimeException incomplete) {
            // Only complete removed declarations qualify.
        }
    }
}
