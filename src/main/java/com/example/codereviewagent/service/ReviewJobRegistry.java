package com.example.codereviewagent.service;

import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 评审任务的登记处：同一时间只允许一个评审任务在跑，取消与进度按 job 隔离。
 * <p>
 * 为什么需要它（旧实现的真实故障）：取消标记和进度快照都是全局 {@code static}，
 * 两个请求并发时，B 开始评审会清掉 A 的取消标记、A 的进度会被 B 覆盖、点取消会把
 * 正在跑的另一个任务也停掉。本地单人自用不易触发，但「多人使用 / 同时开两个页签」
 * 必然踩到——功能是给人用的，正确性不能靠「反正只有我一个」兜底。
 * <p>
 * 设计取舍：
 * <ul>
 *   <li><b>单任务并发策略</b>：运行中再来的请求返回 409（而不是排队）——本地 CPU 推理
 *       并发只会互相抢算力，墙钟更慢，且 409 语义清晰、前端可直接提示；</li>
 *   <li><b>只保留有限历史</b>：结束的任务保留最近 {@value #KEEP} 个，供前端读取终态/取消旧任务，
 *       不无限增长；</li>
 *   <li><b>取消仍只在检查点生效</b>：模型调用是同步阻塞 HTTP，打断不了当前这一次，
 *       保证的是不再发起下一次调用（与旧语义一致）。</li>
 * </ul>
 */
@Component
public class ReviewJobRegistry {

    /** 前端轮询的进度快照。jobId / status 是新增字段，旧前端忽略也不影响。 */
    public record Progress(String stage, int percent, long startedAt, String jobId, String status) {
    }

    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String CANCELLED = "cancelled";
    public static final String FAILED = "failed";
    public static final String IDLE = "idle";

    private static final int KEEP = 30;

    /** 一次评审任务的隔离状态：取消标记、进度、起止时间。 */
    public static final class Job {
        private final String id;
        private final long startedAt;
        private final AtomicBoolean cancel = new AtomicBoolean(false);
        private final AtomicReference<Progress> progress;
        private volatile String status = RUNNING;

        Job(String id) {
            this.id = id;
            this.startedAt = System.currentTimeMillis();
            this.progress = new AtomicReference<>(new Progress("排队中", 0, startedAt, id, RUNNING));
        }

        public String id() {
            return id;
        }

        public long startedAt() {
            return startedAt;
        }

        public String status() {
            return status;
        }

        public boolean isCancelled() {
            return cancel.get();
        }

        public void requestCancel() {
            cancel.set(true);
        }

        public Progress progress() {
            return progress.get();
        }

        /** 进入新阶段：百分比归零；取消标记不在这里清——它属于整个 job，跨阶段有效。 */
        void begin(String stage) {
            progress.set(new Progress(stage, 0, startedAt, id, status));
        }

        /** 单调不回退：阶段权重是估计值，进度回跳比不准更伤观感（沿用旧口径）。 */
        void advance(String stage, int percent) {
            progress.updateAndGet(p -> new Progress(stage, Math.max(percent, p.percent()), startedAt, id, status));
        }

        void mark(String newStatus) {
            this.status = newStatus;
            progress.updateAndGet(p -> new Progress(p.stage(), p.percent(), startedAt, id, newStatus));
        }
    }

    private final AtomicReference<Job> active = new AtomicReference<>();
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();

    /**
     * 尝试开始一个任务。已有任务在跑返回 {@code null}（调用方转 409），
     * 成功则成为当前唯一的活动任务。
     */
    public Job tryStart() {
        Job job = new Job("job-" + UUID.randomUUID().toString().substring(0, 8));
        if (!active.compareAndSet(null, job)) return null;
        jobs.put(job.id(), job);
        prune();
        return job;
    }

    /** 当前正在跑的任务；没有则 null。 */
    public Job active() {
        return active.get();
    }

    /** 结束任务：写终态并释放活动槽。必须放在 finally 里调用，异常也不能把槽占死。 */
    public void finish(Job job, String status) {
        if (job == null) return;
        job.mark(status);
        active.compareAndSet(job, null);
    }

    /**
     * 按 jobId 找任务；jobId 为空时：有活动任务返回它，否则返回最近结束的那个（便于前端读终态），
     * 一个任务都没有返回 null。
     */
    public Job find(String jobId) {
        if (jobId != null && !jobId.isBlank()) return jobs.get(jobId);
        Job a = active.get();
        if (a != null) return a;
        return jobs.values().stream()
                .max(Comparator.comparingLong(Job::startedAt))
                .orElse(null);
    }

    /**
     * 请求取消。jobId 为空只取消当前活动任务；指定 jobId 时只取消那一个（已结束的返回 null）。
     * 这保证取消 A 不会误伤 B——旧静态实现做不到这件事。
     */
    public Job cancel(String jobId) {
        Job target;
        if (jobId != null && !jobId.isBlank()) {
            target = jobs.get(jobId);
        } else {
            target = active.get();
        }
        if (target == null || !RUNNING.equals(target.status())) return null;
        target.requestCancel();
        return target;
    }

    /** 当前活动任务或最近一个任务的进度；都没有时返回「空闲」快照。 */
    public Progress snapshot(String jobId) {
        Job j = find(jobId);
        return j == null ? new Progress("空闲", 0, 0L, null, IDLE) : j.progress();
    }

    /** 只保留最近 KEEP 个任务记录，避免长期运行后 map 无限增长（活动任务永不删除）。 */
    private void prune() {
        if (jobs.size() <= KEEP) return;
        jobs.values().stream()
                .filter(j -> j != active.get())
                .sorted(Comparator.comparingLong(Job::startedAt))
                .limit(jobs.size() - KEEP)
                .forEach(j -> jobs.remove(j.id()));
    }
}
