# payment-core-db 支付核心库分库分表与运维规范（v3.1）

## 1. payment-core-db 分库分表路由与 HikariCP 连接池标准
支付核心交易库 `payment-core-db` 采用 ShardingSphere-JDBC 实现水平拆分，当前线上固定拓扑为 `4库 × 16表 = 64分片`，唯一标准分片键为 `merchant_id`（禁止无分片键的全路由广播查询）。所有直连 `payment-core-db` 的 Java 应用必须统一使用 HikariCP 连接池参数：`maximum-pool-size=48`、`minimum-idle=12`、`connection-timeout=2400ms`、`max-lifetime=1500s`，防止突发连接风暴拖垮主库线程池。

## 2. payment-core-db 慢查询治理、在线 DDL 与备份策略
`payment-core-db` 的生产慢查询告警阈值 `slow-query-threshold` 严格设为 `350ms`（超过即触发钉钉与工单告警）。对百万级以上核心支付表执行加字段或加索引等在线 DDL 时，禁止直接运行原生 `ALTER TABLE`，必须通过 `gh-ost` 工具执行，并强制附加负载限速参数 `--max-load=Threads_running=35`。每日清算与对账高峰期 `00:00-02:30` 严禁执行任何表结构变更。物理全量与 binlog 增量备份保留周期为 `35天`。

## 3. payment-core-db 发布窗口、主从切换 SOP 与值班联系人
涉及 `payment-core-db` 的数据库结构变更与常规发布窗口限定为 `每周三 14:00-16:00`。正常读写分离容忍的最大主从复制延迟 `replication-lag-limit` 为 `800ms`，超出阈值需自动将读流量切回主库或隔离从库。遇到主库宕机执行紧急主从切换（Failover）时，必须经过 `DBA-Lead` 与 `支付架构师` 双人审批确认。支付库主值班组为 `DBA-PAY-CORE`，主值班负责人为 `林致远`，P0 故障升级通知群为 `#inc-pay-db-p0`。
