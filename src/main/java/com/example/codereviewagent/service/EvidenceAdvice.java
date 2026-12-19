package com.example.codereviewagent.service;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;

import java.util.Map;
import java.util.regex.Pattern;

import static com.github.javaparser.ast.expr.BinaryExpr.Operator.*;

/** 只校正已通过验证且能唯一绑定的意见。规则、方法、位置与发现来源保持不变。 */
final class EvidenceAdvice {
    private static final Pattern HEADER = Pattern.compile(
            "^([^|]*文件[:：]\\s*([^|\\s]+)\\s*\\|\\s*方法[:：]\\s*([\\w$]+)\\s*\\|)");
    private final Map<String, MethodBodies.Slice> methods;
    private final JavaParser parser = new JavaParser();

    EvidenceAdvice(Map<String, MethodBodies.Slice> methods) {
        this.methods = methods;
    }

    String refine(CodeReviewService.Item item) {
        var header = HEADER.matcher(item.text());
        if (item.deterministic() || !header.find()) return item.text();
        var slice = methods.get(header.group(3));
        if (slice == null || !("/" + slice.file()).endsWith("/" + header.group(2))) return item.text();
        var parsed = parser.parseMethodDeclaration(slice.body());
        if (!parsed.isSuccessful()) return item.text();
        var method = parsed.getResult().orElseThrow();
        if (!method.getNameAsString().equals(header.group(3))
                || method.findAll(MethodDeclaration.class).size() != 1) return item.text();
        String msg = describe(method, item.ruleId(), slice.additions());
        if (msg == null && item.ruleId().equals("R2")) {
            // 字段类型可能在补丁外。仅依据删除的同对象空集合守卫，不猜测异常子类。
            for (var call : method.findAll(MethodCallExpr.class)) {
                if (!call.getNameAsString().equals("get") || call.getArguments().size() != 1
                        || !call.getArgument(0).toString().equals("0")
                        || !(call.getScope().orElse(null) instanceof NameExpr name)) continue;
                if (slice.removedChecks().stream().anyMatch(check -> check.contains(name + ".isEmpty()")))
                    msg = name + " 移除了空集合保护，直接取首项在集合为空时可能失败 | 恢复原有 isEmpty() 分支并沿用原空集合返回约定";
            }
        }
        return msg == null ? item.text() : header.group(1) + " " + msg + " | 正文:代码证据校正";
    }

    private static String describe(MethodDeclaration m, String rule, String additions) {
        var calls = m.findAll(MethodCallExpr.class);
        switch (rule) {
            case "R1" -> { return arithmetic(m); }
            case "R2" -> {
                for (var c : calls) {
                    if (!c.getNameAsString().equals("get") || c.getArguments().size() != 1
                            || !c.getArgument(0).toString().equals("0") || c.getScope().isEmpty()) continue;
                    String name = c.getScope().get().toString();
                    if (m.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name)
                            && p.getTypeAsString().matches(".*List<.*>"))
                            && calls.stream().noneMatch(x -> x.getNameAsString().matches("isEmpty|size")))
                        return name + " 为空列表时 get(0) 会越界 | 访问前检查 " + name + ".isEmpty()，按约定处理空列表，若允许 null 则先判空";
                }
            }
            case "R3" -> {
                var ops = m.findAll(BinaryExpr.class, b -> b.getOperator() == DIVIDE || b.getOperator() == REMAINDER);
                if (ops.size() == 1 && ops.get(0).getRight() instanceof NameExpr n && integral(m, n)
                        && ops.get(0).getLeft() instanceof NameExpr left && integral(m, left))
                    return "整数运算中 " + n + " 为零会触发 ArithmeticException | 在运算前校验 " + n + "，零值按业务契约处理或明确拒绝";
            }
            case "R4" -> {
                for (var c : calls) {
                    if (c.getNameAsString().matches("runAsync|execute|start") && !c.findAll(LambdaExpr.class).isEmpty()
                            && m.findAll(IfStmt.class).stream().anyMatch(i -> i.getBegin().get().isBefore(c.getBegin().get())))
                        return "检查与异步任务中的状态更新分离，并发时检查结果可能过期 | 把读取、校验和更新放进同一原子操作，成功后再确认，不能只锁任务提交";
                }
                if (m.findAll(IfStmt.class).stream().anyMatch(i -> i.getThenStmt().findFirst(SynchronizedStmt.class).isPresent()))
                    return "进入同步块之前的检查可能在等待锁时失效 | 对共享状态使用同一把锁，在锁内重新读取、校验并更新";
            }
            case "R5" -> {
                if (m.findAll(CatchClause.class).stream().anyMatch(c -> c.getBody().isEmpty()))
                    return "空 catch 会吞掉异常，调用方无法感知失败 | 按方法契约处理失败，必要时保留原因为异常链向上传播，非 void 路径须返回或抛出";
            }
            case "R6" -> {
                if (m.findAll(TryStmt.class).isEmpty() && calls.stream().noneMatch(c -> c.getNameAsString().equals("close"))
                        && m.findAll(ObjectCreationExpr.class).stream().anyMatch(c -> c.getTypeAsString().equals("Scanner")
                        && c.getArguments().size() == 1 && c.getArgument(0) instanceof ObjectCreationExpr source
                        && source.getTypeAsString().equals("File")))
                    return "本地 Scanner 打开的文件未可靠关闭 | 用 try-with-resources 包住 Scanner 的创建和读取，让返回及异常路径都能关闭文件";

                if (m.findAll(TryStmt.class).isEmpty() && calls.stream().noneMatch(c -> c.getNameAsString().equals("close"))
                        && m.findAll(ObjectCreationExpr.class).stream().anyMatch(c -> c.getTypeAsString().equals("Scanner")
                        && c.getArguments().size() == 1 && c.getArgument(0) instanceof NameExpr source
                        && m.getParameters().stream().anyMatch(p -> p.getTypeAsString().equals("String")
                        && p.getNameAsString().equals(source.getNameAsString()))))
                    return "字符串 Scanner 未显式关闭，属于生命周期管理问题，无外部文件句柄 | 在 try-with-resources 中创建并读取，保证正常及异常退出时关闭";
                if (m.getTypeAsString().equals("ResultSet") && m.getParameters().stream()
                        .anyMatch(p -> p.getTypeAsString().equals("Connection"))
                        && calls.stream().anyMatch(c -> c.getNameAsString().equals("createStatement"))
                        && m.findAll(ReturnStmt.class).stream().anyMatch(r -> r.getExpression()
                        .filter(e -> e instanceof MethodCallExpr c && c.getNameAsString().equals("executeQuery")).isPresent()))
                    return "返回的 ResultSet 依赖本地 Statement，其关闭责任不清 | 保留调用方连接，在 try-with-resources 内读取并返回数据，或让调用方接管结果集与语句并在消费后依次关闭";
                if (calls.stream().anyMatch(c -> c.getNameAsString().equals("getConnection"))
                        && calls.stream().anyMatch(c -> c.getNameAsString().equals("executeQuery"))
                        && m.findAll(TryStmt.class).isEmpty() && calls.stream().noneMatch(c -> c.getNameAsString().equals("close")))
                    return "本地获取的 JDBC 资源缺少关闭路径 | 在 try-with-resources 内依次获取连接、语句和结果集，读取完数据后逆序释放";
            }
            case "R7" -> {
                if (calls.stream().anyMatch(c -> c.getNameAsString().equals("executeQuery")
                        && c.getArguments().size() == 1 && concatenatedQuery(m, c.getArgument(0))))
                    return "查询语句通过拼接构造，外部值可能改变 SQL 语义 | 对参数值使用 ? 占位，创建 PreparedStatement 后按类型绑定，再无参调用 executeQuery()，动态标识符使用白名单";

                for (var v : m.findAll(VariableDeclarator.class)) {
                    if (v.getNameAsString().matches("(?i).*(secret|token|apikey|password).*")
                            && v.getInitializer().filter(e -> e instanceof StringLiteralExpr value
                            && !value.asString().isBlank()).isPresent())
                        return "疑似凭据以明文写入代码，可能随源码泄露 | 从受保护的配置或密钥服务读取，若为真实凭据请轮换";
                }
            }
            case "R8" -> {
                for (var b : m.findAll(BinaryExpr.class)) {
                    if (b.getRight() instanceof IntegerLiteralExpr number && number.getValue().matches("[2-9]|[1-9][0-9]+")
                            && (b.getLeft() instanceof NameExpr || b.getLeft() instanceof BinaryExpr)
                            && (additions == null || additions.replaceAll("\\s+", "").contains(b.toString().replaceAll("\\s+", "")))
                            && b.getOperator().asString().matches("==|!=|>=?|<=?"))
                        return b.getLeft() + " 与字面量 " + number.getValue() + " 比较，业务含义不明确 | 复用或提取有业务含义的常量，保持原比较方向和边界";
                }
            }
            case "R9" -> {
                for (var c : calls) {
                    if (c.findAncestor(ForEachStmt.class).isEmpty() && c.findAncestor(ForStmt.class).isEmpty()) continue;
                    if (c.getNameAsString().equals("compile") && c.getScope().map(Object::toString).orElse("").equals("Pattern"))
                        return "循环内执行 Pattern.compile，模式不变时会重复编译 | 确认模式及标志不变后在本次调用中首次使用时编译一次，逐项创建 Matcher";
                    if (c.getNameAsString().equals("readAllLines") && c.getScope().map(Object::toString).orElse("").equals("Files"))
                        return "循环中 readAllLines 每次将整个文件载入内存 | 若只需统计行数，逐文件用 try-with-resources 管理 Files.lines 流并计数，保留字符集并检查累计溢出";
                }
            }
        }
        return null;
    }

    private static boolean concatenatedQuery(MethodDeclaration method, Expression query) {
        if (query instanceof NameExpr name) {
            var vars = method.findAll(VariableDeclarator.class, v -> v.getNameAsString().equals(name.getNameAsString()));
            if (vars.size() != 1 || method.findAll(AssignExpr.class).stream().anyMatch(a -> a.getTarget().equals(name)))
                return false;
            query = vars.get(0).getInitializer().orElse(null);
        }
        return query instanceof BinaryExpr b && b.getOperator() == PLUS
                && b.findAll(StringLiteralExpr.class).stream().anyMatch(l -> l.asString().trim().matches("(?is)select\\s+.*"));
    }

    private static boolean integral(MethodDeclaration m, NameExpr n) {
        return m.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(n.getNameAsString())
                && p.getTypeAsString().matches("int|long|short|byte"))
                || m.findAll(VariableDeclarator.class).stream().anyMatch(v -> v.getNameAsString().equals(n.getNameAsString())
                && v.getTypeAsString().matches("int|long|short|byte"));
    }

    private static String arithmetic(MethodDeclaration m) {
        for (var branch : m.findAll(IfStmt.class)) {
            if (branch.getCondition() instanceof AssignExpr a && a.getOperator() == AssignExpr.Operator.ASSIGN
                    && a.getTarget() instanceof NameExpr n) {
                if (integral(m, n)) return "if 中对 " + n + " 赋值产生整数，不能作为布尔条件编译 | 若要判断相等，将赋值号改为 == 并覆盖相等和不等两条路径";
                return "if 中使用赋值表达式，会改写 " + n + " | 若只需测试右侧布尔值则直接判断它，若需保留赋值则先显式赋值再判断";
            }
        }
        for (var b : m.findAll(BinaryExpr.class)) {
            if (b.getOperator() == MULTIPLY && b.getLeft() instanceof BinaryExpr div && div.getOperator() == DIVIDE
                    && b.getParentNode().orElse(null) instanceof VariableDeclarator v
                    && v.getTypeAsString().matches("int|long") && v.getInitializer().orElse(null) == b) {
                if (div.getRight() instanceof NameExpr && div.getRight().equals(b.getRight()))
                    return "整数运算先整除再乘回相同步长会丢掉不足一步的余量 | 确认业务舍入方向，正数需进位时按商及非零余数补一步，再按目标单位换算并检查溢出";
                return "先整除后乘会丢失余数，导致结果偏差 | 若需保留比例精度，以足够精度先乘再除，检查中间溢出并按业务要求舍入";
            }
            if (b.getOperator() == MULTIPLY && b.getLeft() instanceof NameExpr l && b.getRight() instanceof NameExpr r
                    && integral(m, l) && integral(m, r) && b.getParentNode().orElse(null) instanceof BinaryExpr add
                    && add.getOperator() == PLUS)
                return "整数乘加可能在中间步骤溢出 | 按目标范围使用 Math.multiplyExact 和 Math.addExact，明确处理溢出或改用更大精度";
        }
        return null;
    }
}
