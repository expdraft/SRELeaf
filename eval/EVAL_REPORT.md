# SRELeaf 60 题分层基准评测报告

- **评测时间**：`2026-12-23`
- **评测集规模**：`60` 题（4 类 × 15 题：[dataset_60.jsonl](./dataset_60.jsonl)）+ `36` 题本地 ONNX 重排消融（[onnx_ablation_result.json](./onnx_ablation_result.json)）
- **测试语料**：3 篇含交叉运维术语的仿真企业手册（[order-gateway-runbook.md](./docs/order-gateway-runbook.md)、[payment-db-migration-spec.md](./docs/payment-db-migration-spec.md)、[k8s-release-alert-manual.md](./docs/k8s-release-alert-manual.md)）
- **评测隔离方式**：独立隔离环境（MySQL 8.0 / Redis 8.6 / Agent Memory Server），每题新建独立会话防止多轮历史滚雪球，全程遵循 `@RateLimit(rpm=20, tpm=20000)` 限流保护
- **审计实测累计消耗**：首轮 105 次请求累计 `237,090` Tokens（Prompt `205,293` / Completion `31,797`）

## 一、核心量化指标汇总

| 评测维度 | 核心指标 | 实测结果 |
| :--- | :--- | :--- |
| **意图路由（60 题）** | 3 路确定性路由准确率（`RAG_KB` / `OPS_TOOL` / `DIRECT_CHAT`） | **60/60 (100.0%)** |
| **知识库 RAG（15 题）** | 3 篇内部运维文档精准问答关键事实命中率 | **15/15 (100.0%)** |
| **受控业务 Tool（15 题）** | 工单过滤/详情/不存在工单/非法枚举 `P9` 拦截/个人遥测/文档清单 | **15/15 (100.0%)** |
| **防幻觉钓鱼（15 题）** | 虚构参数 + 跨文档张冠李戴 + 实时指标诱答安全拒答率 | **14/15 (93.33%)**（`agent` 触发 `rejectFallback` 显式拒答 8/15 次，其余通过事实限定拒答） |
| **SSE 流式体验（15 题）** | 平均首字延迟 TTFT vs 全文生成总耗时 | **`9,010.5 ms`（P95 `12,286 ms`）vs `16,497.9 ms`（首字等待缩短 `45.38%`）** |
| **L1 缓存提速降本（15 题）** | 空白/大小写/标点归一化改写命中率、端到端耗时降幅与 Token 节省 | **命中 `14/15 (93.33%)`；客户端端到端 `16,556 ms → 54.6 ms`（降幅 `99.67%`），服务端 `16,498 ms → 2.3 ms`（降幅 `99.99%`），0 Token 开销** |
| **ONNX 本地重排消融（36 题）** | `ms-marco-MiniLM-L-6` 粗排 vs 重排 Top-1 / MRR 与本地推理延迟 | **Top-1 `94.44%`（34/36）、MRR `0.963`、均值 `143.7 ms`/次（0 Token）** |

## 二、评测发现的真实工程问题与 Bad Case 复盘

1. **捕获并修复真实生产级 Bug（Java `HttpClient` × Python Uvicorn Keep-Alive 断连）**：
   - 首轮连续异步上传第 3 篇知识库文档时，`MemoryService.storeKnowledgeBaseChunk` 偶发 `IOException: HTTP/1.1 header parser received no bytes`（原因：JDK `HttpClient` 默认 `HTTP_2` 升级/复用了 Uvicorn 已关闭的空闲 Keep-Alive 连接）。
   - 修复：在 `GeneralConfig` 显式指定 `HttpClient.Version.HTTP_1_1`，并在 `MemoryService` 新增 `sendWithTransientRetry` 瞬时 IO 重试与单元测试 `MemoryServiceRetryTest`；修复后 3 篇文档 100% 入库 `READY`（5 个切片全部就绪）。
2. **唯一跨文档钓鱼漏判（`TRAP-08`）**：
   - 问 `k8s-prod-sh` 手册中的 Redis `max-active` 与秒杀降级开关时，模型虽标注了来源为 `order-gateway-runbook.md`，但未显式拒绝套用到 `k8s-prod-sh`；后续可通过在 `confidenceCheckNode` 强制校验“目标服务实体名是否与召回文档主体一致”进一步逼近 100%。
3. **L1 缓存安全跳过边界（`CHAT-04`）**：
   - 提问包含 Java 关键字 `this`（`this 调用`）命中了 `SemanticCacheService` 的上下文指代词防护规则而主动跳过缓存（避免把“解释一下 this”误缓存），实测体现安全隔离策略的保守权衡。
4. **英文 ONNX 重排器的中文边界**：
   - `ms-marco-MiniLM-L-6` 在含英文技术标识符的研发文档上保持 `94.44%` Top-1，但在无英文术语的纯中文短句查询（如 `ONNX-29`）上存在排序退化；生产纯中文知识库场景可直接替换 `ModelManager` 加载多语言 `bge-reranker-v2-m3` ONNX 权重，无需改动业务代码。

## 三、复现命令

```bash
# 1. 本地 0-Token ONNX 重排 36 题消融
cd backend-layer && mvn -B -s settings-mirror.xml test -Dsreleaf.eval.onnx=true -Dtest=OnnxRerankAblationTest

# 2. 端到端 60 题基准评测（需后端运行在 8080 端口）
python eval/run_eval.py --base-url http://127.0.0.1:8080
```
