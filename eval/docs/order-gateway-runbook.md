# order-gateway 订单网关生产运维手册（v2.4）

## 1. order-gateway 核心超时与 Resilience4j 熔断参数
生产环境 `order-gateway` 承接全部下单与订单查询入口流量，必须严格遵循以下超时与熔断标准：上游读取超时 `upstream-read-timeout` 为 `1850ms`，TCP 连接建立超时 `connect-timeout` 为 `450ms`。Resilience4j 熔断器配置滑动窗口 `sliding-window-size` 为 `20` 次调用，失败率阈值 `failure-rate-threshold` 为 `45%`，慢调用判定阈值 `slow-call-threshold` 为 `1200ms`，熔断器进入 OPEN 状态后的等待恢复时长 `wait-duration-in-open-state` 为 `25s`。任何绕过该熔断标准的线上改动均视为违规变更。

## 2. order-gateway 限流、降级开关与 Redis 连接池配置
为防止突发大促流量击穿后端交易链路，`order-gateway` 单机令牌桶限流阈值 `rate-limit-qps` 固定为 `3200`。当库存服务发生雪崩时，需在配置中心开启热点商品秒杀降级开关 `feature.order.degrade-inventory=true`，此时网关将直接返回统一降级业务码 `GW_5031` 并附带排队提示。`order-gateway` 连接会话与限流集群的 Redis 连接池参数规范为：最大活跃连接数 `max-active=128`，单次 Redis 命令超时 `command-timeout=650ms`。

## 3. order-gateway 灰度发布窗口、回滚 SOP 与值班联系人
`order-gateway` 常规生产发布窗口限定为 `每周二、周四 10:00-11:30`（大促封网期间禁止发布）。发布采用三阶段金丝雀灰度策略：`5% -> 25% -> 100%`，每个灰度阶段必须至少观察 `15分钟` 且 5xx 错误率低于 `0.05%` 才可推进。如灰度期间出现异常需立即执行标准回滚命令：`opsctl rollback --service order-gateway --env prod-hz`。本服务主值班组为 `SRE-GATEWAY-ALPHA`，主值班负责人为 `陈子昂`，P0 故障升级通知群为 `#inc-order-gw-p0`。
