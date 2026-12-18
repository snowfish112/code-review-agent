package com.example.codereviewagent.service;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 局部证据：同一方法失去守卫后，检查原先受保护的对象或索引是否仍被使用。 */
final class BoundaryRegression {
    private static final String NAME = "[A-Za-z_$][\\w$]*";
    private static final Pattern NULL_CHECK = Pattern.compile(
            "(?<![\\w$.])((?:this\\s*\\.\\s*)?" + NAME + ")\\s*(?:==|!=)\\s*null\\b"
                    + "|\\bnull\\s*(?:==|!=)\\s*((?:this\\s*\\.\\s*)?" + NAME + ")"
                    + "|\\brequireNonNull\\s*\\(\\s*((?:this\\s*\\.\\s*)?" + NAME + ")");
    private static final Pattern BOUNDS_CHECK = Pattern.compile(
            "(?<![\\w$.])(" + NAME + ")\\s*<\\s*((?:this\\s*\\.\\s*)?" + NAME + ")\\s*\\.\\s*length\\b");

    private BoundaryRegression() {}

    record Bound(String index, String array) {
        boolean exposedIn(String compactBody) {
            return containsExpression(compactBody, array + "[" + index + "]")
                    && !containsExpression(compactBody, index + "<" + array + ".length")
                    && !containsExpression(compactBody, index + ">=" + array + ".length")
                    && !containsExpression(compactBody, array + ".length>" + index)
                    && !containsExpression(compactBody, array + ".length<=" + index);
        }
    }

    static Optional<Bound> boundsCheck(String line) {
        Matcher matcher = BOUNDS_CHECK.matcher(line);
        return matcher.find() ? Optional.of(new Bound(matcher.group(1), compact(matcher.group(2)))) : Optional.empty();
    }

    static String nullSubject(String line) {
        Matcher matcher = NULL_CHECK.matcher(line);
        if (!matcher.find()) return null;
        for (int i = 1; i <= matcher.groupCount(); i++) {
            if (matcher.group(i) != null) return compact(matcher.group(i));
        }
        return null;
    }

    static boolean lostArrayGuard(MethodBodies.Slice slice) {
        String body = compact(CommentVerifier.stripStrings(CommentVerifier.stripComments(slice.body())));
        return slice.removedChecks().stream().map(BoundaryRegression::boundsCheck).flatMap(Optional::stream)
                .anyMatch(bound -> bound.exposedIn(body));
    }

    static boolean remainingNullUse(MethodBodies.Slice slice, String claim, boolean constructorArgument) {
        String body = CommentVerifier.stripStrings(CommentVerifier.stripComments(slice.body()));
        for (String check : slice.removedChecks()) {
            String subject = nullSubject(check);
            if (subject == null) continue;
            String simple = subject.startsWith("this.") ? subject.substring(5) : subject;
            if (!containsExpression(claim, simple)) continue;
            String normalizedBody = body.replaceAll("\\bthis\\s*\\.\\s*", "this.");
            String allowedSubject = Pattern.quote(subject);
            if (constructorArgument) {
                String compactBody = compact(normalizedBody);
                boolean existingCheck = containsExpression(compactBody, subject + "==null")
                        || containsExpression(compactBody, subject + "!=null")
                        || containsExpression(compactBody, "null==" + subject)
                        || containsExpression(compactBody, "null!=" + subject)
                        || containsExpression(compactBody, "requireNonNull(" + subject + ")");
                if (!existingCheck && Pattern.compile("\\bnew\\s+[\\w$.]+(?:\\s*<[^;()]*>)?\\s*\\(\\s*"
                        + allowedSubject + "\\s*\\)").matcher(normalizedBody).find()) return true;
            } else if (CommentVerifier.unguardedDerefOf(normalizedBody, subject)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsExpression(String text, String expression) {
        return Pattern.compile("(?<![\\w$])" + Pattern.quote(expression) + "(?![\\w$])").matcher(text).find();
    }

    private static String compact(String text) {
        return text.replaceAll("\\s*([.\\[\\]<>!=()+])\\s*", "$1");
    }
}
