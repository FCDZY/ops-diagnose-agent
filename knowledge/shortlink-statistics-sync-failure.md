# 定时统计同步任务失败或 MySQL 统计数据不更新

分类: 应用
关键词: StatisticsSyncTask, 定时任务, PV, UV, Bitmap, 批量 upsert, t_short_link_statistics, 数据不增长, 任务日志, 多实例

## 现象

`GET /short-link/stats/{shortCode}` 返回 MySQL 中数据不更新或与 Redis 实时值不一致；
应用日志出现"开始同步统计数据 | date=... | pendingCount=..."后无"统计数据同步完成"，或出现 batchUpsert 超时/死锁；统计表有缺失或重复记录。

## 根因

1) Redis 中 PV key 首次 INCR 才设置 TTL，过期或 Redis 重启/主从切换后数据丢失；
2) `pendingCodes` Set 未正确加入或长期不清理导致同步范围异常；
3) 定时任务每 5 分钟执行，遇到 Redis/MySQL 异常直接失败，且幂等键/任务日志未重试；
4) 批量写入 500 条在慢 SQL、锁等待或连接池不足时失败；
5) 多实例部署下 @Scheduled 都会触发，仅靠分钟级幂等键防重，仍有竞争或漏跑风险。

## 处置

1) 查应用日志和 `t_scheduled_task_log` 任务执行记录，确认失败点与异常堆栈；
2) 检查 Redis 中待同步 Set、PV/UV key 是否存在及 TTL，必要时用真实访问数据核对；
3) 优化 `t_short_link_statistics` 的 upsert 幂等与索引，排查慢 SQL、死锁和连接池；
4) 失败自动重试并告警，多实例用分布式调度锁或只让一个实例执行定时任务；
5) 制定补数方案：从 Redis 快照或访问日志重建统计，保持重复同步幂等。
