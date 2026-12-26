package com.sreleaf.agent.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sreleaf.agent.config.ModelManager;
import com.sreleaf.agent.services.LocalKnowledgeFallbackStore;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.scoring.ScoringModel;
import dev.langchain4j.model.scoring.onnx.OnnxScoringModel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 本地 0-Token ONNX Cross-Encoder 重排消融评测。
 * 默认 mvn test 不执行；通过 -Dsreleaf.eval.onnx=true -Dtest=OnnxRerankAblationTest 触发。
 */
@EnabledIfSystemProperty(named = "sreleaf.eval.onnx", matches = "true")
class OnnxRerankAblationTest {

    private record QueryCase(String id, String query, String expectedSectionTag) {
    }

    @Test
    void evaluateLocalOnnxRerankAblation() throws Exception {
        Path repoRoot = Path.of("..").toAbsolutePath().normalize();
        Path docsDir = repoRoot.resolve("eval").resolve("docs");

        LocalKnowledgeFallbackStore store = new LocalKnowledgeFallbackStore();
        List<String> allChunks = new ArrayList<>();
        long docId = 1L;
        for (String name : List.of(
                "order-gateway-runbook.md",
                "payment-db-migration-spec.md",
                "k8s-release-alert-manual.md")) {
            String text = Files.readString(docsDir.resolve(name), StandardCharsets.UTF_8);
            String[] sections = text.split("(?m)(?=^##\\s+)", -1);
            int idx = 0;
            for (String sec : sections) {
                String trimmed = sec.trim();
                if (!trimmed.startsWith("## ")) {
                    continue;
                }
                idx++;
                String tag = name + "#S" + idx;
                String chunk = "[DocId: " + docId + " | Document: " + tag + "] " + trimmed;
                store.registerChunk(docId, chunk);
                allChunks.add(chunk);
            }
            docId++;
        }

        ModelManager modelManager = new ModelManager();
        modelManager.extractModels();
        ScoringModel scoringModel = new OnnxScoringModel(modelManager.getModelPath(), modelManager.getTokenizerPath());

        List<QueryCase> cases = buildCases();
        int lexicalTop1 = 0;
        int onnxTop1 = 0;
        double lexicalMrr = 0.0;
        double onnxMrr = 0.0;
        long totalOnnxMs = 0L;
        List<Map<String, Object>> details = new ArrayList<>();

        for (QueryCase qc : cases) {
            List<String> candidates = store.search(qc.query(), 9);
            if (candidates.isEmpty()) {
                candidates = allChunks;
            }
            int lexRank = findRank(candidates, qc.expectedSectionTag());
            if (lexRank == 1) lexicalTop1++;
            if (lexRank > 0) lexicalMrr += 1.0 / lexRank;

            long t0 = System.nanoTime();
            List<Double> scores = scoringModel.scoreAll(
                    candidates.stream().map(TextSegment::from).toList(), qc.query()).content();
            totalOnnxMs += (System.nanoTime() - t0) / 1_000_000L;

            List<Map.Entry<String, Double>> pairs = new ArrayList<>();
            for (int i = 0; i < candidates.size(); i++) {
                pairs.add(Map.entry(candidates.get(i), scores.get(i)));
            }
            pairs.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed());
            List<String> reranked = pairs.stream().map(Map.Entry::getKey).toList();

            int onnxRank = findRank(reranked, qc.expectedSectionTag());
            if (onnxRank == 1) onnxTop1++;
            if (onnxRank > 0) onnxMrr += 1.0 / onnxRank;

            details.add(Map.of(
                    "id", qc.id(),
                    "expected", qc.expectedSectionTag(),
                    "candidateCount", candidates.size(),
                    "lexicalRank", lexRank,
                    "onnxRank", onnxRank,
                    "topOnnxScore", pairs.isEmpty() ? 0.0 : pairs.get(0).getValue()
            ));
        }

        int n = cases.size();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("totalQueries", n);
        summary.put("totalChunks", allChunks.size());
        summary.put("lexicalTop1Hits", lexicalTop1);
        summary.put("lexicalTop1Rate", round4((double) lexicalTop1 / n));
        summary.put("lexicalMrr", round4(lexicalMrr / n));
        summary.put("onnxTop1Hits", onnxTop1);
        summary.put("onnxTop1Rate", round4((double) onnxTop1 / n));
        summary.put("onnxMrr", round4(onnxMrr / n));
        summary.put("avgOnnxLatencyMs", round4((double) totalOnnxMs / n));
        summary.put("details", details);

        Path outFile = repoRoot.resolve("eval").resolve("onnx_ablation_result.json");
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(outFile.toFile(), summary);
        assertTrue(Files.isRegularFile(outFile));
    }

    private int findRank(List<String> list, String tag) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).contains(tag)) {
                return i + 1;
            }
        }
        return 0;
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private List<QueryCase> buildCases() {
        return List.of(
                new QueryCase("ONNX-01", "order-gateway upstream-read-timeout connect-timeout Resilience4j", "order-gateway-runbook.md#S1"),
                new QueryCase("ONNX-02", "order-gateway sliding-window-size failure-rate-threshold slow-call-threshold", "order-gateway-runbook.md#S1"),
                new QueryCase("ONNX-03", "order-gateway wait-duration-in-open-state 熔断恢复时长", "order-gateway-runbook.md#S1"),
                new QueryCase("ONNX-04", "order-gateway rate-limit-qps 单机令牌桶限流阈值", "order-gateway-runbook.md#S2"),
                new QueryCase("ONNX-05", "order-gateway feature.order.degrade-inventory GW_5031 降级开关", "order-gateway-runbook.md#S2"),
                new QueryCase("ONNX-06", "order-gateway Redis 连接池 max-active command-timeout", "order-gateway-runbook.md#S2"),
                new QueryCase("ONNX-07", "order-gateway 灰度发布窗口 金丝雀比例 5% 25% 100%", "order-gateway-runbook.md#S3"),
                new QueryCase("ONNX-08", "order-gateway 标准回滚命令 opsctl rollback prod-hz", "order-gateway-runbook.md#S3"),
                new QueryCase("ONNX-09", "order-gateway 主值班组 SRE-GATEWAY-ALPHA 负责人 告警群", "order-gateway-runbook.md#S3"),
                new QueryCase("ONNX-10", "payment-core-db ShardingSphere 分库分表 分片键 merchant_id", "payment-db-migration-spec.md#S1"),
                new QueryCase("ONNX-11", "payment-core-db HikariCP maximum-pool-size minimum-idle connection-timeout", "payment-db-migration-spec.md#S1"),
                new QueryCase("ONNX-12", "payment-core-db HikariCP max-lifetime 连接池规范", "payment-db-migration-spec.md#S1"),
                new QueryCase("ONNX-13", "payment-core-db slow-query-threshold 慢查询告警阈值", "payment-db-migration-spec.md#S2"),
                new QueryCase("ONNX-14", "payment-core-db gh-ost 在线 DDL max-load Threads_running", "payment-db-migration-spec.md#S2"),
                new QueryCase("ONNX-15", "payment-core-db 清算高峰 禁止 DDL 备份保留周期", "payment-db-migration-spec.md#S2"),
                new QueryCase("ONNX-16", "payment-core-db 发布窗口 周三 数据库结构变更", "payment-db-migration-spec.md#S3"),
                new QueryCase("ONNX-17", "payment-core-db replication-lag-limit 主从复制延迟 Failover 审批", "payment-db-migration-spec.md#S3"),
                new QueryCase("ONNX-18", "payment-core-db 主值班组 DBA-PAY-CORE 负责人 告警群", "payment-db-migration-spec.md#S3"),
                new QueryCase("ONNX-19", "k8s-prod-sh readinessProbe actuator health initialDelaySeconds failureThreshold", "k8s-release-alert-manual.md#S1"),
                new QueryCase("ONNX-20", "k8s-prod-sh livenessProbe initialDelaySeconds 存活探针", "k8s-release-alert-manual.md#S1"),
                new QueryCase("ONNX-21", "k8s-prod-sh memory request limit JVM MaxRAMPercentage", "k8s-release-alert-manual.md#S1"),
                new QueryCase("ONNX-22", "k8s-prod-sh Deployment 滚动更新 maxSurge maxUnavailable", "k8s-release-alert-manual.md#S2"),
                new QueryCase("ONNX-23", "k8s-prod-sh terminationGracePeriodSeconds preStop 优雅停机", "k8s-release-alert-manual.md#S2"),
                new QueryCase("ONNX-24", "k8s-prod-sh 发布窗口 回滚命令 kubectl rollout undo", "k8s-release-alert-manual.md#S2"),
                new QueryCase("ONNX-25", "k8s-prod-sh Prometheus P0 P1 告警响应 SLA", "k8s-release-alert-manual.md#S3"),
                new QueryCase("ONNX-26", "k8s-prod-sh Alertmanager 维护期静默 Silence CHG 变更单", "k8s-release-alert-manual.md#S3"),
                new QueryCase("ONNX-27", "k8s-prod-sh KubePodOomKilledHigh 主值班组 SRE-K8S-SH 负责人", "k8s-release-alert-manual.md#S3"),
                // 跨文档高混淆查询（故意不带服务名或仅含部分词，测试 ONNX 细粒度语义区分）
                new QueryCase("ONNX-28", "哪个服务使用 Resilience4j sliding-window-size 20 和 failure-rate-threshold", "order-gateway-runbook.md#S1"),
                new QueryCase("ONNX-29", "线上出现库存雪崩返回错误码降级怎么处理", "order-gateway-runbook.md#S2"),
                new QueryCase("ONNX-30", "生产数据库连接池 connection-timeout 和 maximum-pool-size 怎么配", "payment-db-migration-spec.md#S1"),
                new QueryCase("ONNX-31", "大表加索引限速工具 gh-ost 参数是多少", "payment-db-migration-spec.md#S2"),
                new QueryCase("ONNX-32", "主从复制延迟超过多少需要切换读流量以及谁审批", "payment-db-migration-spec.md#S3"),
                new QueryCase("ONNX-33", "容器内存溢出 OOMKilled 对应的告警规则和值班人", "k8s-release-alert-manual.md#S3"),
                new QueryCase("ONNX-34", "Kubernetes Pod 优雅停机前 preStop 休眠几秒摘流", "k8s-release-alert-manual.md#S2"),
                new QueryCase("ONNX-35", "Spring Boot 微服务在集群中的 readinessProbe 路径与重试次数", "k8s-release-alert-manual.md#S1"),
                new QueryCase("ONNX-36", "金丝雀发布每个阶段观察多少分钟以及回滚指令", "order-gateway-runbook.md#S3")
        );
    }
}
