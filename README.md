# SRELeaf · 运维助手

从运维手册查发布和排障步骤，在对话中查询工单、查看 Agent 执行过程。

- 支持 PDF、Markdown 和纯文本，文件上传后在后台解析并建立索引。
- 快速模式逐段返回回答。Agent 模式会按问题选择查知识库、调用工单工具或直接回答，并在界面显示执行步骤。
- 会话和消息保存在 MySQL。Redis 用于模型回复缓存和请求限流。

## 本地运行

复制 `.env.example` 为 `.env`，填写模型 API Key、MySQL 应用与管理员密码，以及至少 32 字节的随机 JWT 密钥。使用其他 OpenAI 兼容服务时，在 `.env` 里更新模型地址和名称。

复用已有 Compose MySQL 数据卷时，将 `MYSQL_DATABASE` 和 `MYSQL_USERNAME` 设为原库名和应用账号。直接运行后端时，`MYSQL_URL` 优先于 `MYSQL_DATABASE`。

```sh
docker compose up -d --build
```

启动后打开 `http://localhost:3000` 并注册账号。把[订单网关运维手册](eval/docs/order-gateway-runbook.md)上传到知识库，等文档就绪后切换到 Agent 模式，试着问：

> 订单网关灰度发布时，满足什么条件才能进入下一阶段？

界面会显示 Agent 的检索、生成和自检步骤。[评测报告](eval/EVAL_REPORT.md)记录了知识库问答、工具调用、拒答和缓存的历史测试结果。

## 目录

- `backend-layer/` 存放 Java 21 / Spring Boot 后端，使用 LangChain4j 和 LangGraph4j。
- `frontend-layer/` 存放 React 页面。
- `eval/` 存放示例文档、评测脚本和结果摘要。

项目从 Redis 的 Java Context Engineering Workshop 示例演进，许可证见仓库根目录的 `LICENSE`。
