# 线程池打满导致接口响应变慢（RejectedExecutionException）

分类: 应用
关键词: 线程池, 打满, RejectedExecutionException, 队列满, 响应变慢, 熔断, bulkhead, 隔离

## 现象

接口整体 RT 升高，日志出现 RejectedExecutionException: Task rejected from java.util.concurrent.ThreadPoolExecutor，
部分请求直接失败，线程池监控队列长度持续上升。

## 根因

1) 单接口耗时变长（慢 SQL、下游依赖超时），上游线程池被占满；
2) 核心线程数与队列配置过小，慢接口和快接口共用同一个线程池；
3) 缺少下游超时和熔断，故障级联扩散；
4) 同步调用慢接口占满 Tomcat 业务线程池。

## 处置

1) 用线程池监控和 jstack 确认是哪个池打满、线程卡在哪里；
2) 对慢依赖加超时和熔断降级，把慢调用从主链路移出或异步化；
3) 按接口或业务隔离线程池（bulkhead），避免一个慢接口拖垮全局；
4) 合理设置队列容量和拒绝策略，队列不要无限大，拒绝对上游返回明确错误；
5) 压测验证线程池参数与 QPS、耗时的匹配关系。
