package com.example.codereviewagent.model;

/**
 * 评审结果 DTO：评审意见正文 + 本轮模型调用账本。
 * <p>
 * 曾经还有一个 testCode 字段（模型生成的 JUnit 测试类），已删除 —— 没有编译/执行回路时，
 * 生成的测试类无法验证对错，对使用者是负价值。
 * <p>
 * {@code usage} 是纯可观测性数据（每次模型调用的 token 与耗时），不参与任何判定。
 * 单参构造器保留给「空 diff / 全忽略」这类没调模型的早退路径，账本为空。
 */
public record ReviewReport(String reviewComments, UsageTrace usage) {

    /** 早退路径：没有模型调用，账本为空。 */
    public ReviewReport(String reviewComments) {
        this(reviewComments, UsageTrace.EMPTY);
    }
}
