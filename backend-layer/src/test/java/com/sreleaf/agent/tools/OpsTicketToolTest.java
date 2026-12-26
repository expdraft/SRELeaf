package com.sreleaf.agent.tools;

import com.sreleaf.agent.entity.OpsTicket;
import com.sreleaf.agent.mapper.OpsTicketMapper;
import com.sreleaf.agent.observability.AiMetricsRecorder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OpsTicketToolTest {

    private OpsTicketMapper opsTicketMapper;
    private SimpleMeterRegistry meterRegistry;
    private OpsTicketTool opsTicketTool;

    @BeforeEach
    void setUp() {
        opsTicketMapper = mock(OpsTicketMapper.class);
        meterRegistry = new SimpleMeterRegistry();
        ToolAuditSupport auditSupport = new ToolAuditSupport(new AiMetricsRecorder(meterRegistry));
        opsTicketTool = new OpsTicketTool(opsTicketMapper, auditSupport);
    }

    @Test
    void queryOpsTicketsShouldRejectInvalidStatusOrSeverityWithoutQueryingDb() {
        String badStatus = opsTicketTool.queryOpsTickets(null, "DROPPED", null, "1:1");
        String badSeverity = opsTicketTool.queryOpsTickets(null, "OPEN", "P9", "1:1");

        assertTrue(badStatus.contains("参数校验失败"));
        assertTrue(badSeverity.contains("参数校验失败"));
        verify(opsTicketMapper, never()).selectList(any());
        double rejected = meterRegistry.get(AiMetricsRecorder.METRIC_TOOL_CALLS)
                .tag("tool", "queryOpsTickets").tag("status", "REJECTED").counter().count();
        assertEquals(2.0, rejected);
    }

    @Test
    void queryOpsTicketsShouldReturnFormattedSummaryForValidFilters() {
        OpsTicket ticket = new OpsTicket();
        ticket.setTicketNo("OPS-2026-0002");
        ticket.setServiceName("order-service");
        ticket.setSeverity("P0");
        ticket.setStatus("OPEN");
        ticket.setTitle("订单接口 502");
        ticket.setAssignee("dev-wang");
        ticket.setCreatedAt(LocalDateTime.of(2026, 12, 20, 10, 0));
        when(opsTicketMapper.selectList(any())).thenReturn(List.of(ticket));

        String result = opsTicketTool.queryOpsTickets("order", "open", "p0", "1:1");

        assertTrue(result.contains("OPS-2026-0002"));
        assertTrue(result.contains("order-service"));
        verify(opsTicketMapper, times(1)).selectList(any());
    }

    @Test
    void getTicketDetailShouldRejectInvalidTicketNoFormat() {
        String res = opsTicketTool.getTicketDetail("bad; DROP TABLE ops_ticket", "1:1");
        assertTrue(res.contains("参数校验失败"));
        verify(opsTicketMapper, never()).selectOne(any());
    }

    @Test
    void createOpsTicketShouldValidateAndInsertTicket() {
        String invalid = opsTicketTool.createOpsTicket("order-service", "P9", "title", "desc", "1:1");
        assertTrue(invalid.contains("参数校验失败"));
        verify(opsTicketMapper, never()).insert(any(OpsTicket.class));

        String created = opsTicketTool.createOpsTicket("order-service", "p1", "高延迟告警", "P99 超过 2s", "1:1");
        ArgumentCaptor<OpsTicket> captor = ArgumentCaptor.forClass(OpsTicket.class);
        verify(opsTicketMapper, times(1)).insert(captor.capture());

        OpsTicket saved = captor.getValue();
        assertTrue(saved.getTicketNo().startsWith("OPS-"));
        assertEquals("P1", saved.getSeverity());
        assertEquals("OPEN", saved.getStatus());
        assertTrue(created.contains(saved.getTicketNo()));
    }
}
