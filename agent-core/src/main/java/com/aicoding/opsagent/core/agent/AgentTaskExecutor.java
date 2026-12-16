package com.aicoding.opsagent.core.agent;

import com.aicoding.opsagent.core.agent.exception.AgentBusyException;
import com.aicoding.opsagent.core.config.OpsAgentProperties;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 诊断任务专用有界线程池。
 *
 * <p>为什么要单独建池而不是直接用 Tomcat / boundedElastic？
 * 每次诊断背后都是多轮大模型调用（真金白银 + 长时间阻塞），必须隔离并设置上限；
 * 队列满时快速失败返回 429，而不是无限堆积把内存和连接拖垮。
 *
 * <p>Semaphore 与线程池容量联动（maxSize + queueCapacity），让 Controller 在返回 Flux 之前
 * 就能判断"是否已满"，从而对 SSE 接口也能返回真正的 HTTP 429。
 */
@Component
public class AgentTaskExecutor {

    private static final Logger log = LoggerFactory.getLogger(AgentTaskExecutor.class);

    private final ThreadPoolExecutor pool;
    private final Semaphore capacity;

    public AgentTaskExecutor(OpsAgentProperties properties) {
        OpsAgentProperties.Executor cfg = properties.executor();
        AtomicInteger seq = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(
                cfg.coreSize(), cfg.maxSize(), 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(cfg.queueCapacity()),
                r -> {
                    Thread t = new Thread(r, "agent-task-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
        this.pool.allowCoreThreadTimeOut(true);
        this.capacity = new Semaphore(cfg.maxSize() + cfg.queueCapacity());
        log.info("诊断线程池初始化: core={}, max={}, queue={}",
                cfg.coreSize(), cfg.maxSize(), cfg.queueCapacity());
    }

    /** 占一个任务名额；调用方成功后必须 submit（任务结束会自动释放） */
    public boolean tryAcquire() {
        return capacity.tryAcquire();
    }

    public <T> CompletableFuture<T> submit(Callable<T> task) {
        CompletableFuture<T> future = new CompletableFuture<>();
        try {
            pool.execute(() -> {
                try {
                    future.complete(task.call());
                } catch (Throwable t) {
                    future.completeExceptionally(t);
                } finally {
                    capacity.release();
                }
            });
        } catch (RejectedExecutionException e) {
            capacity.release();
            future.completeExceptionally(new AgentBusyException("诊断任务过多，队列已满，请稍后重试"));
        }
        return future;
    }

    public int availablePermits() {
        return capacity.availablePermits();
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) {
                pool.shutdownNow();
            }
        } catch (InterruptedException e) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
