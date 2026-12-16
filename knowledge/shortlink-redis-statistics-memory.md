# Redis 统计数据膨胀：UV Bitmap 大 key 与待同步集合堆积

分类: 缓存
关键词: Redis 内存, BigKey, Bitmap, UV, SETBIT, INCR, pendingCodes, TTL, 内存告警, eviction, 慢查询

## 现象

Redis 内存使用率持续升高或触发 maxmemory 淘汰，应用出现 Redis 超时/慢查询；统计 PV/UV 的 key 数量快速增长；
单个 UV Bitmap key 约 2MB，活跃短码多时内存迅速膨胀；跳转接口 RT 抖动。

## 根因

1) UV Bitmap 按固定 2^24 位（约 2MB/key）分配，且按 `短码:日期` 拆分，活跃短码数×天数放大内存；
2) PV key 和 UV key 的 TTL `STATISTICS_TTL_SECONDS` 太长或未设置，历史 key 不回收；
3) `pendingCodes` Set 只增不清理（依赖日期归档），Set 不断变大；
4) 热点短码高频 SETBIT/INCR 集中在一个 key，单 key 成为瓶颈；
5) 缺少内存监控与淘汰策略。

## 处置

1) 用 `MEMORY USAGE`、`redis-cli --bigkeys`、slowlog 定位大 key 与热点；
2) 评估容量 = 活跃短码数 × 保留天数 × 2MB，缩短统计 TTL、冷数据落 MySQL 后删除；
3) 按天归档/清理 pending Set，避免历史残留；
4) 热点短码用本地聚合或分片 Bitmap，降低单 key 压力；
5) 配置 maxmemory 与合理淘汰策略，监控内存、key 数量、慢查询，必要时扩容或分片。
