package com.example.codereviewagent.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 任务隔离的语义锁：并发互斥、取消只作用于目标任务、进度按 job 不串台。
 * <p>
 * 这些用例锁的都是旧实现（全局 static CANCEL / PROGRESS）的真实故障：
 * 并发第二个请求会清掉第一个的取消标记、进度互相覆盖、取消误伤另一个任务。
 */
class ReviewCancelTest {

    private final ReviewJobRegistry registry = new ReviewJobRegistry();

    @Test
    @DisplayName("取消：请求取消后，检查点抛 CancelledException")
    void 取消后检查点抛异常() {
        ReviewJobRegistry.Job job = registry.tryStart();
        registry.cancel(job.id());
        assertThrows(CodeReviewService.CancelledException.class,
                () -> CodeReviewService.checkCancelled(job));
    }

    @Test
    @DisplayName("取消不跨任务：上一个任务被取消，不影响下一个新任务")
    void 新任务不继承取消标记() {
        ReviewJobRegistry.Job first = registry.tryStart();
        registry.cancel(first.id());
        assertThrows(CodeReviewService.CancelledException.class,
                () -> CodeReviewService.checkCancelled(first));
        registry.finish(first, ReviewJobRegistry.CANCELLED);

        ReviewJobRegistry.Job second = registry.tryStart();
        assertNotNull(second, "结束旧任务后应能开始新任务");
        assertDoesNotThrow(() -> CodeReviewService.checkCancelled(second));
        assertFalse(second.isCancelled(), "取消标记不能污染下一个任务");
    }

    @Test
    @DisplayName("并发互斥：同一时间只允许一个任务，第二个返回 null（Controller 转 409）")
    void 并发第二个请求被拒() {
        ReviewJobRegistry.Job a = registry.tryStart();
        assertNotNull(a);
        assertNull(registry.tryStart(), "已有任务在跑时必须拒绝第二个");
        registry.finish(a, ReviewJobRegistry.DONE);
        ReviewJobRegistry.Job b = registry.tryStart();
        assertNotNull(b, "第一个结束后应释放任务槽");
    }

    @Test
    @DisplayName("取消按 job 隔离：取消 A 不影响 B 的取消标记")
    void 取消不误伤另一个任务() {
        ReviewJobRegistry.Job a = registry.tryStart();
        registry.finish(a, ReviewJobRegistry.DONE);

        ReviewJobRegistry.Job b = registry.tryStart();
        assertNotNull(b);
        // A 已结束，对它取消无效；用 jobId 指定 B 才生效
        assertNull(registry.cancel(a.id()), "已结束的任务不可取消");
        assertFalse(b.isCancelled(), "取消 A 不能影响 B");
        registry.cancel(b.id());
        assertTrue(b.isCancelled());
    }

    @Test
    @DisplayName("进度按 job 不串台：两个任务各自记录，查指定 jobId 得到自己的进度")
    void 进度按任务隔离() {
        ReviewJobRegistry.Job a = registry.tryStart();
        a.begin("解析 diff");
        a.advance("模型评审中", 15);
        registry.finish(a, ReviewJobRegistry.DONE);

        ReviewJobRegistry.Job b = registry.tryStart();
        b.begin("解析 diff");
        b.advance("解析评审意见", 35);

        assertEquals("模型评审中", registry.snapshot(a.id()).stage());
        assertEquals(15, registry.snapshot(a.id()).percent());
        assertEquals("解析评审意见", registry.snapshot(b.id()).stage());
        assertEquals(35, registry.snapshot(b.id()).percent());
        assertEquals(b.id(), registry.active().id(), "活动任务应是 b");
    }

    @Test
    @DisplayName("进度单调不回退：阶段推进到 35 后再报 15 仍显示 35")
    void 进度单调不回退() {
        ReviewJobRegistry.Job a = registry.tryStart();
        a.begin("解析 diff");
        a.advance("解析评审意见", 35);
        a.advance("补问", 15);
        assertEquals(35, a.progress().percent());
        assertEquals("补问", a.progress().stage());
    }

    @Test
    @DisplayName("不带 jobId 轮询：有活动任务给活动任务，结束后给最近一个，都没有返回空闲")
    void 轮询兼容旧前端() {
        ReviewJobRegistry.Progress idle = registry.snapshot(null);
        assertEquals(ReviewJobRegistry.IDLE, idle.status());
        assertEquals("空闲", idle.stage());

        ReviewJobRegistry.Job a = registry.tryStart();
        a.begin("解析 diff");
        assertSame(a, registry.find(null), "不带 jobId 时返回活动任务");

        registry.finish(a, ReviewJobRegistry.DONE);
        assertEquals(a.id(), registry.snapshot(null).jobId(), "结束后返回最近一个任务的终态");
        assertEquals(ReviewJobRegistry.DONE, registry.snapshot(null).status());
    }
}
