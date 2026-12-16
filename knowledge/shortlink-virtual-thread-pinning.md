# 虚拟线程 pinning 或阻塞导致短链服务吞吐下降

分类: 应用
关键词: 虚拟线程, virtual threads, pinning, synchronized, carrier thread, JDK21, Spring Boot 4, 连接池, 接口变慢, 线程 dump

## 现象

开启 `spring.threads.virtual.enabled=true` 后并发压测吞吐不升反降、接口 RT 升高；
CPU 利用率不高但活跃请求堆积；线程 dump 或指标可见大量任务卡在锁/连接池；部分请求出现超时。

## 根因

1) 虚拟线程在 `synchronized` 块内执行 Redis/MySQL/HTTP 等阻塞 IO，在 JDK 21 可能发生 carrier thread pinning；
2) Lettuce 连接池 max-size 32、HikariCP 连接数有限，数据库/Redis 等待成为瓶颈；
3) 少量 synchronized 热点（如雪花 ID 生成）在极高并发下竞争；
4) 阻塞调用仍在虚拟线程调度器线程池上排队；
5) 未做平台线程与虚拟线程的压测对照。

## 处置

1) 用 `jcmd <pid> Thread.dump_to_file -format=json` 或启动参数 `-Djdk.tracePinnedThreads=full` 定位 pinning 栈；
2) 将 synchronized 内的阻塞 IO 移出或换用 `ReentrantLock`，缩短临界区；
3) 调整 Lettuce/HikariCP 池大小与超时，匹配真实并发；
4) 对 CPU 密集/本地锁竞争场景做隔离或限制并发；
5) 压测对比虚拟线程开/关的 QPS/P99 与线程栈，确认收益后再全量开启。
