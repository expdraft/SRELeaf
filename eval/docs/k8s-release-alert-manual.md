# k8s-prod-sh 生产 Kubernetes 集群发布与告警手册（v1.9）

## 1. k8s-prod-sh Java 微服务 Pod 探针与容器资源规范
部署在华东生产集群 `k8s-prod-sh` 的 Spring Boot 微服务必须显式配置健康探针：就绪探针 `readinessProbe` 路径为 `/actuator/health/readiness`，参数为 `initialDelaySeconds=35`、`periodSeconds=10`、`failureThreshold=3`；存活探针 `livenessProbe` 路径为 `/actuator/health/liveness`，`initialDelaySeconds=60`。常规业务容器默认资源配额为 `memory request=1Gi / limit=2Gi`，并统一开启 JVM 容器内存自适应参数 `-XX:MaxRAMPercentage=72.0`。

## 2. k8s-prod-sh 滚动更新、优雅停机与回滚 SOP
为保障发布期间零流量中断，`k8s-prod-sh` 集群所有核心 Deployment 滚动更新策略强制要求 `maxSurge=25%` 且 `maxUnavailable=0`。Pod 优雅停机参数 `terminationGracePeriodSeconds` 设为 `45`，同时必须在 `preStop` 钩子中休眠 `12s` 以等待上游负载均衡完成摘流。集群基础设施与非紧急应用发布的常规发布窗口为 `每周一、周三 15:00-17:30`。若上线后发现指标异常，标准回滚命令为：`kubectl rollout undo deployment/<app> -n prod-core`。

## 3. k8s-prod-sh Prometheus 告警 SLA、静默规则与值班联系人
`k8s-prod-sh` 集群接入统一 Prometheus 与 Alertmanager 告警体系：P0 级别告警响应 SLA 为 `5分钟`，P1 级别告警响应 SLA 为 `15分钟`。运维人员在 Alertmanager 创建维护期告警静默（Silence）时，单次静默时长上限为 `120分钟`，且备注中必须关联合法变更单号前缀 `CHG-*`。监控容器高频内存溢出的核心告警规则名称为 `KubePodOomKilledHigh`。本集群主值班组为 `SRE-K8S-SH`，主值班负责人为 `周明轩`，P0 故障升级通知群为 `#inc-k8s-infra-p0`。
