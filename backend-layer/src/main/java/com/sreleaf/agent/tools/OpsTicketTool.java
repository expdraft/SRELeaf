package com.sreleaf.agent.tools;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sreleaf.agent.entity.OpsTicket;
import com.sreleaf.agent.mapper.OpsTicketMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
public class OpsTicketTool {

    private static final int MAX_QUERY_LIMIT = 10;
    private static final Set<String> VALID_STATUSES = Set.of("OPEN", "INVESTIGATING", "RESOLVED");
    private static final Set<String> VALID_SEVERITIES = Set.of("P0", "P1", "P2", "P3");
    private static final Pattern TICKET_NO_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{3,32}$");
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final OpsTicketMapper opsTicketMapper;
    private final ToolAuditSupport auditSupport;

    public OpsTicketTool(OpsTicketMapper opsTicketMapper, ToolAuditSupport auditSupport) {
        this.opsTicketMapper = opsTicketMapper;
        this.auditSupport = auditSupport;
    }

    @Tool("只读查询企业运维工单列表。支持按服务名(serviceName)、状态(status: OPEN/INVESTIGATING/RESOLVED)、严重级别(severity: P0/P1/P2/P3)筛选，最多返回 10 条。")
    public String queryOpsTickets(
            @P(value = "服务名称关键字，可为空", required = false) String serviceName,
            @P(value = "工单状态：OPEN、INVESTIGATING 或 RESOLVED，可为空", required = false) String status,
            @P(value = "严重级别：P0、P1、P2 或 P3，可为空", required = false) String severity,
            @ToolMemoryId Object memoryId) {

        String argsDesc = String.format("serviceName=%s, status=%s, severity=%s", serviceName, status, severity);
        return auditSupport.execute("queryOpsTickets", memoryId, argsDesc, () -> {
            String normStatus = normalizeUpper(status);
            if (normStatus != null && !VALID_STATUSES.contains(normStatus)) {
                return ToolAuditSupport.Outcome.rejected(
                        "参数校验失败：非法工单状态 '" + status + "'，仅允许 OPEN、INVESTIGATING 或 RESOLVED。");
            }
            String normSeverity = normalizeUpper(severity);
            if (normSeverity != null && !VALID_SEVERITIES.contains(normSeverity)) {
                return ToolAuditSupport.Outcome.rejected(
                        "参数校验失败：非法严重级别 '" + severity + "'，仅允许 P0、P1、P2 或 P3。");
            }
            String normService = trimToNull(serviceName);
            if (normService != null && normService.length() > 64) {
                return ToolAuditSupport.Outcome.rejected("参数校验失败：服务名长度不能超过 64 字符。");
            }

            LambdaQueryWrapper<OpsTicket> wrapper = new LambdaQueryWrapper<>();
            if (normService != null) {
                wrapper.like(OpsTicket::getServiceName, normService);
            }
            if (normStatus != null) {
                wrapper.eq(OpsTicket::getStatus, normStatus);
            }
            if (normSeverity != null) {
                wrapper.eq(OpsTicket::getSeverity, normSeverity);
            }
            wrapper.orderByDesc(OpsTicket::getCreatedAt).orderByDesc(OpsTicket::getId)
                    .last("LIMIT " + MAX_QUERY_LIMIT);

            List<OpsTicket> tickets = opsTicketMapper.selectList(wrapper);
            if (tickets == null || tickets.isEmpty()) {
                return ToolAuditSupport.Outcome.success("未查询到符合条件的运维工单。");
            }

            StringBuilder sb = new StringBuilder();
            sb.append("共查询到 ").append(tickets.size()).append(" 条运维工单（单次最多返回 10 条）：\n");
            for (OpsTicket t : tickets) {
                sb.append("- [").append(t.getTicketNo()).append("] ")
                        .append("[").append(t.getSeverity()).append(" | ").append(t.getStatus()).append("] ")
                        .append("服务=").append(t.getServiceName())
                        .append(" | 标题=").append(t.getTitle())
                        .append(" | 处理人=").append(t.getAssignee())
                        .append(" | 创建时间=").append(formatTs(t.getCreatedAt()))
                        .append("\n");
            }
            return ToolAuditSupport.Outcome.success(sb.toString().trim());
        });
    }

    @Tool("按工单编号精确查询单条运维工单的完整详情，例如 OPS-2026-0001。")
    public String getTicketDetail(
            @P("运维工单编号，例如 OPS-2026-0001") String ticketNo,
            @ToolMemoryId Object memoryId) {

        String argsDesc = "ticketNo=" + ticketNo;
        return auditSupport.execute("getTicketDetail", memoryId, argsDesc, () -> {
            String normalized = trimToNull(ticketNo);
            if (normalized == null || !TICKET_NO_PATTERN.matcher(normalized).matches()) {
                return ToolAuditSupport.Outcome.rejected("参数校验失败：工单编号格式不合法，应为 3-32 位字母/数字/横线组合。");
            }
            OpsTicket ticket = opsTicketMapper.selectOne(new LambdaQueryWrapper<OpsTicket>()
                    .eq(OpsTicket::getTicketNo, normalized)
                    .last("LIMIT 1"));
            if (ticket == null) {
                return ToolAuditSupport.Outcome.success("未找到编号为 " + normalized + " 的运维工单。");
            }

            String detail = String.format(
                    "工单详情：\n- 编号：%s\n- 服务：%s\n- 级别：%s\n- 状态：%s\n- 标题：%s\n- 处理人：%s\n- 创建时间：%s\n- 更新时间：%s\n- 描述：%s",
                    ticket.getTicketNo(),
                    ticket.getServiceName(),
                    ticket.getSeverity(),
                    ticket.getStatus(),
                    ticket.getTitle(),
                    ticket.getAssignee(),
                    formatTs(ticket.getCreatedAt()),
                    formatTs(ticket.getUpdatedAt()),
                    ticket.getDescription()
            );
            return ToolAuditSupport.Outcome.success(detail);
        });
    }

    @Tool("受控创建一条新的运维工单。需提供服务名、严重级别(P0/P1/P2/P3)、标题与问题描述，系统将自动生成工单号。")
    public String createOpsTicket(
            @P("所属服务名，例如 order-service 或 redis-cluster") String serviceName,
            @P("严重级别：P0、P1、P2 或 P3") String severity,
            @P("工单标题，不超过 200 字") String title,
            @P("工单详细描述，包含现象、影响或排查线索") String description,
            @ToolMemoryId Object memoryId) {

        String argsDesc = String.format("serviceName=%s, severity=%s, title=%s",
                serviceName, severity, auditSupport.sanitize(title, 60));
        return auditSupport.execute("createOpsTicket", memoryId, argsDesc, () -> {
            String normService = trimToNull(serviceName);
            String normSeverity = normalizeUpper(severity);
            String normTitle = trimToNull(title);
            String normDesc = trimToNull(description);

            if (normService == null || normService.length() > 64) {
                return ToolAuditSupport.Outcome.rejected("参数校验失败：serviceName 必填且长度不能超过 64 字符。");
            }
            if (normSeverity == null || !VALID_SEVERITIES.contains(normSeverity)) {
                return ToolAuditSupport.Outcome.rejected("参数校验失败：severity 必填，且仅允许 P0、P1、P2 或 P3。");
            }
            if (normTitle == null || normTitle.length() > 200) {
                return ToolAuditSupport.Outcome.rejected("参数校验失败：title 必填且长度不能超过 200 字符。");
            }
            if (normDesc == null) {
                return ToolAuditSupport.Outcome.rejected("参数校验失败：description 必填。");
            }
            if (normDesc.length() > 4000) {
                normDesc = normDesc.substring(0, 4000);
            }

            String ticketNo = "OPS-" + LocalDate.now().format(DATE_FMT) + "-"
                    + UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase(Locale.ROOT);

            OpsTicket ticket = new OpsTicket();
            ticket.setTicketNo(ticketNo);
            ticket.setServiceName(normService);
            ticket.setSeverity(normSeverity);
            ticket.setStatus(OpsTicket.STATUS_OPEN);
            ticket.setTitle(normTitle);
            ticket.setDescription(normDesc);
            ticket.setAssignee("oncall-triage");
            opsTicketMapper.insert(ticket);

            return ToolAuditSupport.Outcome.success(String.format(
                    "运维工单创建成功：\n- 工单号：%s\n- 服务：%s\n- 级别：%s\n- 状态：%s\n- 标题：%s\n- 默认处理人：%s",
                    ticket.getTicketNo(), ticket.getServiceName(), ticket.getSeverity(),
                    ticket.getStatus(), ticket.getTitle(), ticket.getAssignee()
            ));
        });
    }

    private String trimToNull(String val) {
        if (val == null) {
            return null;
        }
        String trimmed = val.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String normalizeUpper(String val) {
        String trimmed = trimToNull(val);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    private String formatTs(java.time.LocalDateTime time) {
        return time == null ? "-" : time.format(TS_FMT);
    }
}
