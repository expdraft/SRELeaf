-- SRELeaf 数据库初始化脚本
-- 字符集要求：utf8mb4 / utf8mb4_unicode_ci
-- 执行前选定目标数据库。Compose 通过 MYSQL_DATABASE 创建并选定数据库。

CREATE TABLE IF NOT EXISTS `sys_user` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '用户主键ID',
    `username`      VARCHAR(64)  NOT NULL COMMENT '登录用户名（唯一）',
    `password_hash` VARCHAR(100) NOT NULL COMMENT 'BCrypt 密码哈希',
    `nickname`      VARCHAR(64)  NOT NULL DEFAULT '' COMMENT '用户昵称',
    `status`        TINYINT      NOT NULL DEFAULT 1 COMMENT '账号状态：1-启用，0-禁用',
    `created_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_sys_user_username` (`username`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='系统用户表';

CREATE TABLE IF NOT EXISTS `chat_session` (
    `id`         BIGINT       NOT NULL AUTO_INCREMENT COMMENT '会话主键ID',
    `user_id`    BIGINT       NOT NULL COMMENT '所属用户ID',
    `title`      VARCHAR(128) NOT NULL DEFAULT '新对话' COMMENT '会话标题',
    `created_at` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at` DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `deleted`    TINYINT      NOT NULL DEFAULT 0 COMMENT '逻辑删除标记：0-未删除，1-已删除',
    PRIMARY KEY (`id`),
    KEY `idx_chat_session_user_id` (`user_id`),
    KEY `idx_chat_session_user_deleted_updated` (`user_id`, `deleted`, `updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='对话会话表';

CREATE TABLE IF NOT EXISTS `chat_message` (
    `id`          BIGINT      NOT NULL AUTO_INCREMENT COMMENT '消息主键ID',
    `session_id`  BIGINT      NOT NULL COMMENT '所属会话ID',
    `user_id`     BIGINT      NOT NULL COMMENT '所属用户ID',
    `role`        VARCHAR(16) NOT NULL COMMENT '消息角色：USER / ASSISTANT',
    `content`     MEDIUMTEXT  NOT NULL COMMENT '消息正文内容',
    `token_count` INT         DEFAULT NULL COMMENT 'Token 消耗估算或统计值',
    `latency_ms`  BIGINT      DEFAULT NULL COMMENT '模型响应耗时（毫秒）',
    `created_at`  DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_chat_message_session_id` (`session_id`),
    KEY `idx_chat_message_session_created` (`session_id`, `created_at`),
    KEY `idx_chat_message_user_id` (`user_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='对话消息记录表';

CREATE TABLE IF NOT EXISTS `kb_document` (
    `id`          BIGINT        NOT NULL AUTO_INCREMENT COMMENT '知识库文档主键ID',
    `user_id`     BIGINT        NOT NULL COMMENT '上传用户ID',
    `file_name`   VARCHAR(255)  NOT NULL COMMENT '原始文件名',
    `file_hash`   VARCHAR(64)   NOT NULL COMMENT '文件 SHA-256 哈希值（去重唯一）',
    `file_size`   BIGINT        NOT NULL DEFAULT 0 COMMENT '文件大小（字节）',
    `storage_path` VARCHAR(512) DEFAULT NULL COMMENT '本地存储路径',
    `status`      VARCHAR(16)   NOT NULL DEFAULT 'PENDING' COMMENT '处理状态：PENDING / PARSING / READY / FAILED',
    `chunk_count` INT           NOT NULL DEFAULT 0 COMMENT '切分入库片段数',
    `error_msg`   VARCHAR(1000) DEFAULT NULL COMMENT '处理失败原因',
    `created_at`  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`  DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_kb_document_file_hash` (`file_hash`),
    KEY `idx_kb_document_user_id` (`user_id`),
    KEY `idx_kb_document_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='知识库文档元数据表';

CREATE TABLE IF NOT EXISTS `llm_audit_log` (
    `id`                BIGINT        NOT NULL AUTO_INCREMENT COMMENT '审计日志主键ID',
    `trace_id`          VARCHAR(64)   NOT NULL COMMENT '全链路追踪ID',
    `user_id`           BIGINT        DEFAULT NULL COMMENT '用户ID',
    `session_id`        BIGINT        DEFAULT NULL COMMENT '会话ID',
    `model_name`        VARCHAR(128)  DEFAULT NULL COMMENT '实际调用的模型名称',
    `prompt_tokens`     INT           DEFAULT 0 COMMENT '输入 Prompt Token 数',
    `completion_tokens` INT           DEFAULT 0 COMMENT '输出 Completion Token 数',
    `total_tokens`      INT           DEFAULT 0 COMMENT '总 Token 消耗',
    `ttft_ms`           BIGINT        DEFAULT NULL COMMENT '首字延迟（毫秒）',
    `total_latency_ms`  BIGINT        DEFAULT NULL COMMENT '端到端总耗时（毫秒）',
    `rag_latency_ms`    BIGINT        DEFAULT NULL COMMENT 'RAG 检索与重排耗时（毫秒）',
    `cache_hit_type`    VARCHAR(32)   NOT NULL DEFAULT 'NONE' COMMENT '缓存命中类型：NONE / L1_EXACT / L2_SEMANTIC',
    `degraded`          TINYINT       NOT NULL DEFAULT 0 COMMENT '是否降级：0-否，1-是',
    `status`            VARCHAR(32)   NOT NULL COMMENT '调用状态：SUCCESS / ERROR / RATE_LIMITED',
    `error_msg`         VARCHAR(1000) DEFAULT NULL COMMENT '失败或限流原因摘要',
    `created_at`        DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    PRIMARY KEY (`id`),
    KEY `idx_llm_audit_log_trace_id` (`trace_id`),
    KEY `idx_llm_audit_log_user_id` (`user_id`),
    KEY `idx_llm_audit_log_created_at` (`created_at`),
    KEY `idx_llm_audit_log_user_created` (`user_id`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='LLM 调用可观测与 Token 审计日志表';

CREATE TABLE IF NOT EXISTS `ops_ticket` (
    `id`           BIGINT        NOT NULL AUTO_INCREMENT COMMENT '工单主键ID',
    `ticket_no`    VARCHAR(32)   NOT NULL COMMENT '工单编号（唯一）',
    `service_name` VARCHAR(64)   NOT NULL COMMENT '关联服务名称',
    `severity`     VARCHAR(8)    NOT NULL COMMENT '严重级别：P0 / P1 / P2 / P3',
    `status`       VARCHAR(16)   NOT NULL DEFAULT 'OPEN' COMMENT '工单状态：OPEN / INVESTIGATING / RESOLVED',
    `title`        VARCHAR(200)  NOT NULL COMMENT '工单标题',
    `description`  TEXT          NOT NULL COMMENT '故障现象与排查描述',
    `assignee`     VARCHAR(64)   NOT NULL DEFAULT 'oncall-triage' COMMENT '处理人',
    `created_at`   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `updated_at`   DATETIME      NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_ops_ticket_no` (`ticket_no`),
    KEY `idx_ops_ticket_service_status` (`service_name`, `status`),
    KEY `idx_ops_ticket_severity` (`severity`),
    KEY `idx_ops_ticket_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='研发与运维工单表';

INSERT IGNORE INTO `ops_ticket` (`ticket_no`, `service_name`, `severity`, `status`, `title`, `description`, `assignee`) VALUES
('OPS-2026-0001', 'redis-cluster', 'P0', 'INVESTIGATING', '生产 Redis 内存使用率飙升至 92%', '华东一区 redis-cluster 主节点在促销活动期间 used_memory 快速上升至 92%，大 key ops:cache:session:* 过期策略未生效，需排查缓存淘汰与 TTL 配置。', 'sre-chen'),
('OPS-2026-0002', 'order-service', 'P0', 'OPEN', '订单提交接口偶发 HTTP 502 Bad Gateway', '网关日志显示 /api/v1/orders/submit 在高峰时段出现 502 抖动，上游 Tomcat 线程池队列积压并伴随连接重置，疑似下游库存 RPC 超时引发雪崩。', 'dev-wang'),
('OPS-2026-0003', 'mysql-primary', 'P1', 'INVESTIGATING', '核心交易库慢查询激增导致 CPU 达 85%', '慢日志捕获大量订单对账 SQL 缺少联合索引 (merchant_id, created_at)，全表扫描行数超过 400 万行，正在评估在线加索引窗口。', 'dba-liu'),
('OPS-2026-0004', 'payment-gateway', 'P1', 'OPEN', '第三方支付回调验签超时告警', '近 30 分钟支付异步回调平均耗时从 120ms 上升至 3.8s，部分回调触发渠道重试，需排查出口 NAT 带宽及连接池配置。', 'dev-zhao'),
('OPS-2026-0005', 'report-worker', 'P2', 'RESOLVED', 'Kubernetes 报表导出 Pod 触发 OOMKilled', '批量导出大额 Excel 报表未启用流式写盘导致容器堆外内存超限被驱逐，已切换 EasyExcel 流式导出并调高 memory limit 至 2Gi。', 'sre-lin'),
('OPS-2026-0006', 'log-archiver', 'P3', 'RESOLVED', '历史审计日志归档任务延迟 40 分钟', '凌晨对象存储限速导致每日归档定时任务执行时间延长，已拆分分片并发度并增加断点续传。', 'sre-zhou');
