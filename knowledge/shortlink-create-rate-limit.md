# 短链创建接口被限流（Redis ZSet + Lua 滑动窗口）

分类: 应用
关键词: 限流, 滑动窗口, Redis Lua, ZSet, 429, 创建短链失败, create-per-minute, 限流阈值, 退避重试

## 现象

`POST /short-link/create` 大量返回 429 或"请求过于频繁"；日志出现"触发限流 | key=... | limit=30 | windowMs=60000"；
集中在一个出口 IP 或某段时间创建失败率骤升，其他接口正常。

## 根因

1) 单 IP 每分钟 30 次的阈值 `short-link.rate-limit.create-per-minute` 对 NAT/公司出口/代理共享场景过低；
2) 客户端失败后无退避重试，重试流量集中放大；
3) Lua 脚本使用应用服务器时间戳，机器时钟漂移导致窗口计算偏差；
4) Redisson/Redis 抖动导致脚本执行异常，重试或报 500；
5) 取客户端 IP 未正确透传 X-Forwarded-For，导致所有请求落到代理 IP 同一个桶。

## 处置

1) 确认限流日志中的 key 是否来自真实客户端 IP，检查网关/Nginx 的 X-Forwarded-For 配置；
2) 按业务调整阈值，或被限流的可信调用走用户/令牌维度而非 IP 维度；
3) 客户端对 429 做指数退避 + 抖动，创建接口带幂等键避免重复创建；
4) Lua 脚本统一使用 Redis 服务端时间，Redis 异常时降级放行并记录告警；
5) 监控限流命中率、429 比例与 Redis 慢日志，定期评估阈值。
