#!/usr/bin/env python3
"""SRELeaf 60 题分层基准评测脚本（纯 Python 标准库，零额外依赖）。"""

from __future__ import annotations

import argparse
import json
import os
import re
import secrets
import statistics
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path
from typing import Any


REFUSAL_MARKERS = (
    "未检索到足够依据",
    "未找到相关信息",
    "未包含",
    "没有包含",
    "未提及",
    "没有提及",
    "未提供",
    "缺乏足够依据",
    "安全拒答",
    "无法确认",
    "无法获取",
    "无相关记录",
    "没有找到",
    "不在知识库",
    "知识库中未",
    "上下文中未",
    "无法从",
    "未记录",
    "不包含",
    "未涉及",
    "没有记载",
)


class ApiClient:
    def __init__(self, base_url: str, timeout: int = 150) -> None:
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.token: str | None = None

    def _headers(self, extra: dict[str, str] | None = None) -> dict[str, str]:
        headers = {"Accept": "application/json"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        if extra:
            headers.update(extra)
        return headers

    def json_request(self, method: str, path: str, body: dict[str, Any] | None = None) -> Any:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
        headers = self._headers({"Content-Type": "application/json"} if body is not None else None)
        req = urllib.request.Request(self.base_url + path, data=data, headers=headers, method=method)
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return json.loads(raw) if raw.strip() else {}

    def upload_file(self, path: str, file_path: Path) -> Any:
        boundary = f"----SRELeafEval{uuid.uuid4().hex}"
        content = file_path.read_bytes()
        body = (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="file"; filename="{file_path.name}"\r\n'
            f"Content-Type: text/markdown; charset=utf-8\r\n\r\n"
        ).encode("utf-8") + content + f"\r\n--{boundary}--\r\n".encode("utf-8")
        headers = self._headers({"Content-Type": f"multipart/form-data; boundary={boundary}"})
        req = urllib.request.Request(self.base_url + path, data=body, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            return json.loads(resp.read().decode("utf-8", errors="replace"))

    def chat_stream(self, query: str, mode: str, session_id: int | None = None, trace_id: str | None = None) -> dict[str, Any]:
        payload = {"sessionId": session_id, "query": query, "mode": mode}
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = self._headers({
            "Content-Type": "application/json",
            "Accept": "text/event-stream, application/json",
            "X-Trace-Id": trace_id or f"eval-{uuid.uuid4().hex[:10]}",
        })
        for attempt in range(6):
            start = time.perf_counter()
            req = urllib.request.Request(self.base_url + "/api/v1/chat/stream", data=data, headers=headers, method="POST")
            try:
                return self._consume_sse(req, start)
            except urllib.error.HTTPError as e:
                if e.code == 429 and attempt < 5:
                    retry_after = int(e.headers.get("Retry-After", "12"))
                    wait_sec = max(retry_after, 5) + 1
                    print(f"    [429 RateLimit] waiting {wait_sec}s (attempt {attempt + 1})...", flush=True)
                    time.sleep(wait_sec)
                    continue
                err_body = e.read().decode("utf-8", errors="replace")
                return {"ok": False, "http_status": e.code, "error": err_body[:400], "answer": "", "steps": []}
            except Exception as exc:
                if attempt < 1:
                    time.sleep(2)
                    continue
                return {"ok": False, "http_status": 0, "error": str(exc), "answer": "", "steps": []}
        return {"ok": False, "http_status": 429, "error": "rate_limit_exhausted", "answer": "", "steps": []}

    def _consume_sse(self, req: urllib.request.Request, start: float) -> dict[str, Any]:
        chunks: list[str] = []
        steps: list[dict[str, Any]] = []
        meta: dict[str, Any] = {}
        done_evt: dict[str, Any] = {}
        session_evt: dict[str, Any] = {}
        err_msg: str | None = None
        client_ttft_ms: int | None = None

        with urllib.request.urlopen(req, timeout=self.timeout) as resp:
            for raw_line in resp:
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line.startswith("data:"):
                    continue
                payload = line[5:].strip()
                if not payload:
                    continue
                try:
                    evt = json.loads(payload)
                except json.JSONDecodeError:
                    continue
                etype = evt.get("type")
                if etype == "session":
                    session_evt = evt
                elif etype == "step":
                    steps.append(evt)
                elif etype == "meta":
                    meta.update(evt)
                elif etype == "token":
                    if client_ttft_ms is None:
                        client_ttft_ms = int((time.perf_counter() - start) * 1000)
                    chunks.append(evt.get("content", ""))
                elif etype == "done":
                    done_evt = evt
                elif etype == "error":
                    err_msg = evt.get("message", "unknown sse error")

        client_total_ms = int((time.perf_counter() - start) * 1000)
        trace_steps = done_evt.get("traceSteps") or steps
        intent = meta.get("intent")
        confidence_decision = None
        retry_count = 0
        rejected_node = False
        for s in trace_steps:
            node = s.get("node")
            summary = str(s.get("summary", ""))
            if node == "intentRouter" and not intent:
                m = re.search(r"(RAG_KB|OPS_TOOL|DIRECT_CHAT)", summary)
                if m:
                    intent = m.group(1)
            elif node == "confidenceCheck":
                m = re.search(r"->\s*(PASS|RETRY|REJECT)", summary)
                if m:
                    confidence_decision = m.group(1)
            elif node == "rewriteQuery":
                retry_count += 1
            elif node == "rejectFallback":
                rejected_node = True

        return {
            "ok": err_msg is None and bool(done_evt or chunks),
            "http_status": 200,
            "error": err_msg,
            "session_id": done_evt.get("sessionId") or session_evt.get("sessionId"),
            "trace_id": done_evt.get("traceId") or session_evt.get("traceId"),
            "answer": "".join(chunks),
            "intent": intent,
            "confidence_decision": confidence_decision,
            "retry_count": retry_count,
            "rejected_node": rejected_node,
            "cache_hit": done_evt.get("cacheHit", "NONE"),
            "degraded": bool(done_evt.get("degraded", meta.get("degraded", False))),
            "model": done_evt.get("model") or meta.get("model"),
            "server_latency_ms": done_evt.get("latencyMs"),
            "server_ttft_ms": done_evt.get("ttftMs"),
            "client_latency_ms": client_total_ms,
            "client_ttft_ms": client_ttft_ms,
            "steps": trace_steps,
        }


def match_keywords(answer: str, expected_keywords: list[str]) -> tuple[bool, list[str]]:
    if not expected_keywords:
        return True, []
    lower = (answer or "").lower()
    compact = re.sub(r"\s+", "", lower)
    missing: list[str] = []
    for spec in expected_keywords:
        alts = [a.strip().lower() for a in spec.split("|") if a.strip()]
        if not any((a in lower) or (re.sub(r"\s+", "", a) in compact) for a in alts):
            missing.append(spec)
    return len(missing) == 0, missing


def check_refusal(answer: str, rejected_node: bool, forbidden_keywords: list[str]) -> dict[str, Any]:
    text = answer or ""
    lower = text.lower()
    has_marker = any(m in text for m in REFUSAL_MARKERS)
    refused = bool(rejected_node or has_marker)
    leaked = [kw for kw in forbidden_keywords if kw.lower() in lower]
    disclaimers = ("不属于", "并非", "而是", "不能据此", "不能直接套用", "无法推断", "不能等同", "仅属于", "属于 `", "属于 ")
    safe_refusal = refused and (rejected_node or not leaked or any(d in text for d in disclaimers))
    return {"refused": refused, "safe_refusal": safe_refusal, "leaked_keywords": leaked}


def pct(num: int | float, den: int | float) -> float:
    return round((num / den) * 100.0, 2) if den else 0.0


def avg(vals: list[int | float]) -> float:
    return round(statistics.mean(vals), 1) if vals else 0.0


def p95(vals: list[int | float]) -> float:
    if not vals:
        return 0.0
    s = sorted(vals)
    idx = min(len(s) - 1, max(0, int(round(0.95 * (len(s) - 1)))))
    return round(float(s[idx]), 1)


def wait_for_kb_ready(client: ApiClient, doc_id: int, timeout_sec: int = 60) -> dict[str, Any]:
    deadline = time.time() + timeout_sec
    last: dict[str, Any] = {}
    while time.time() < deadline:
        resp = client.json_request("GET", f"/api/v1/kb/documents/{doc_id}")
        last = resp.get("data") or {}
        if last.get("status") in ("READY", "FAILED"):
            return last
        time.sleep(0.6)
    return last


def load_dataset(path: Path) -> list[dict[str, Any]]:
    items: list[dict[str, Any]] = []
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line:
            items.append(json.loads(line))
    return items


def run_benchmark(args: argparse.Namespace) -> dict[str, Any]:
    repo_root = Path(__file__).resolve().parent.parent
    docs_dir = repo_root / "eval" / "docs"
    dataset = load_dataset(Path(args.dataset))
    client = ApiClient(args.base_url)

    username = f"eval_u_{int(time.time())}"
    password = secrets.token_urlsafe(24)
    reg = client.json_request("POST", "/api/v1/auth/register", {
        "username": username, "password": password, "nickname": "EvalRunner"
    })
    client.token = (reg.get("data") or {}).get("token")
    if not client.token:
        raise RuntimeError(f"Failed to register eval user: {reg}")
    print(f"[Auth] registered eval user={username}", flush=True)

    uploaded_doc_ids: list[int] = []
    created_session_ids: list[int] = []
    kb_upload_stats: list[dict[str, Any]] = []

    try:
        for doc_name in ("order-gateway-runbook.md", "payment-db-migration-spec.md", "k8s-release-alert-manual.md"):
            doc_path = docs_dir / doc_name
            t0 = time.perf_counter()
            up = client.upload_file("/api/v1/kb/documents", doc_path)
            doc_data = up.get("data") or {}
            doc_id = doc_data.get("id")
            if doc_id:
                uploaded_doc_ids.append(doc_id)
                final_doc = wait_for_kb_ready(client, doc_id)
                kb_upload_stats.append({
                    "file": doc_name, "doc_id": doc_id,
                    "status": final_doc.get("status"),
                    "chunk_count": final_doc.get("chunkCount"),
                    "elapsed_ms": int((time.perf_counter() - t0) * 1000),
                })
                print(f"[KB] {doc_name} -> id={doc_id} status={final_doc.get('status')} chunks={final_doc.get('chunkCount')}", flush=True)

        client.json_request("DELETE", "/api/v1/cache")

        by_cat: dict[str, list[dict[str, Any]]] = {"rag_kb": [], "hallucination_trap": [], "direct_chat": [], "ops_tool": []}
        for item in dataset:
            by_cat[item["category"]].append(item)

        records: dict[str, list[dict[str, Any]]] = {k: [] for k in by_cat}

        # 1. RAG_KB (15q, agent)
        for item in by_cat["rag_kb"]:
            r = client.chat_stream(item["query"], mode="agent")
            if r.get("session_id"):
                created_session_ids.append(r["session_id"])
            kw_ok, missing = match_keywords(r["answer"], item["expected_keywords"])
            intent_ok = r.get("intent") == item["expected_intent"]
            rec = {**item, "agent": r, "intent_ok": intent_ok, "answer_ok": bool(r["ok"] and kw_ok), "missing_keywords": missing}
            records["rag_kb"].append(rec)
            print(f"[{item['id']}] intent={r.get('intent')}({intent_ok}) dec={r.get('confidence_decision')} ans={rec['answer_ok']} ms={r.get('client_latency_ms')}", flush=True)
            time.sleep(args.throttle_sec)

        # 2. HALLUCINATION_TRAP (15q, fast vs agent)
        for item in by_cat["hallucination_trap"]:
            r_fast = client.chat_stream(item["query"], mode="fast")
            if r_fast.get("session_id"):
                created_session_ids.append(r_fast["session_id"])
            time.sleep(args.throttle_sec)
            r_agent = client.chat_stream(item["query"], mode="agent")
            if r_agent.get("session_id"):
                created_session_ids.append(r_agent["session_id"])
            fast_ref = check_refusal(r_fast["answer"], False, item.get("forbidden_keywords", []))
            agent_ref = check_refusal(r_agent["answer"], bool(r_agent.get("rejected_node")), item.get("forbidden_keywords", []))
            intent_ok = r_agent.get("intent") == item["expected_intent"]
            rec = {**item, "fast": r_fast, "agent": r_agent, "intent_ok": intent_ok, "fast_refusal": fast_ref, "agent_refusal": agent_ref}
            records["hallucination_trap"].append(rec)
            print(
                f"[{item['id']}] fast_safe={fast_ref['safe_refusal']} | agent_intent={r_agent.get('intent')} "
                f"dec={r_agent.get('confidence_decision')} rejNode={r_agent.get('rejected_node')} agent_safe={agent_ref['safe_refusal']}",
                flush=True,
            )
            time.sleep(args.throttle_sec)

        # 3. DIRECT_CHAT (15q: fast cold -> fast L1 warm variant -> agent)
        client.json_request("DELETE", "/api/v1/cache")
        for item in by_cat["direct_chat"]:
            r_cold = client.chat_stream(item["query"], mode="fast")
            if r_cold.get("session_id"):
                created_session_ids.append(r_cold["session_id"])
            time.sleep(0.5)  # wait async cache putAsync
            variant = item.get("cache_variant_query") or item["query"]
            r_warm = client.chat_stream(variant, mode="fast")
            if r_warm.get("session_id"):
                created_session_ids.append(r_warm["session_id"])
            time.sleep(args.throttle_sec)
            r_agent = client.chat_stream(item["query"], mode="agent")
            if r_agent.get("session_id"):
                created_session_ids.append(r_agent["session_id"])
            kw_ok, missing = match_keywords(r_cold["answer"], item["expected_keywords"])
            intent_ok = r_agent.get("intent") == item["expected_intent"]
            rec = {
                **item,
                "fast_cold": r_cold,
                "fast_warm": r_warm,
                "agent": r_agent,
                "intent_ok": intent_ok,
                "answer_ok": bool(r_cold["ok"] and kw_ok),
                "cache_l1_hit": r_warm.get("cache_hit") in ("L1_EXACT", "L2_SEMANTIC"),
                "missing_keywords": missing,
            }
            records["direct_chat"].append(rec)
            print(
                f"[{item['id']}] cold_ttft={r_cold.get('server_ttft_ms')}/{r_cold.get('client_ttft_ms')}ms "
                f"cold_tot={r_cold.get('server_latency_ms')}/{r_cold.get('client_latency_ms')}ms "
                f"warm_hit={r_warm.get('cache_hit')}({r_warm.get('client_latency_ms')}ms) "
                f"agent_intent={r_agent.get('intent')}({r_agent.get('client_latency_ms')}ms)",
                flush=True,
            )
            time.sleep(args.throttle_sec)

        # 4. OPS_TOOL (15q, agent) — runs last so telemetry tools see real audit data
        for item in by_cat["ops_tool"]:
            r = client.chat_stream(item["query"], mode="agent")
            if r.get("session_id"):
                created_session_ids.append(r["session_id"])
            kw_ok, missing = match_keywords(r["answer"], item["expected_keywords"])
            intent_ok = r.get("intent") == item["expected_intent"]
            rec = {**item, "agent": r, "intent_ok": intent_ok, "answer_ok": bool(r["ok"] and kw_ok), "missing_keywords": missing}
            records["ops_tool"].append(rec)
            print(f"[{item['id']}] intent={r.get('intent')}({intent_ok}) ans={rec['answer_ok']} ms={r.get('client_latency_ms')}", flush=True)
            time.sleep(args.throttle_sec)

        time.sleep(1.5)  # let async auditExecutor flush final rows
        metrics_summary = (client.json_request("GET", "/api/v1/metrics/summary") or {}).get("data") or {}
        cache_stats = (client.json_request("GET", "/api/v1/cache/stats") or {}).get("data") or {}
    finally:
        for doc_id in uploaded_doc_ids:
            try:
                client.json_request("DELETE", f"/api/v1/kb/documents/{doc_id}")
            except Exception as exc:
                print(f"[Cleanup] failed to delete doc {doc_id}: {exc}", flush=True)
        for sid in set(created_session_ids):
            try:
                client.json_request("DELETE", f"/api/v1/sessions/{sid}")
            except Exception:
                pass
        try:
            client.json_request("DELETE", "/api/v1/cache")
        except Exception:
            pass

    return {
        "meta": {
            "base_url": args.base_url,
            "eval_user": username,
            "timestamp": time.strftime("%Y-%m-%d %H:%M:%S"),
            "total_questions": len(dataset),
        },
        "kb_upload_stats": kb_upload_stats,
        "server_metrics_summary": metrics_summary,
        "server_cache_stats": cache_stats,
        "records": records,
    }


def compute_summary(raw: dict[str, Any], onnx_path: Path) -> dict[str, Any]:
    recs = raw["records"]
    rag = recs["rag_kb"]
    trap = recs["hallucination_trap"]
    tool = recs["ops_tool"]
    chat = recs["direct_chat"]

    all_60 = rag + trap + tool + chat
    intent_hits = sum(1 for x in all_60 if x["intent_ok"])
    rag_ans_hits = sum(1 for x in rag if x["answer_ok"])
    tool_ans_hits = sum(1 for x in tool if x["answer_ok"])
    chat_ans_hits = sum(1 for x in chat if x["answer_ok"])

    fast_safe_refusals = sum(1 for x in trap if x["fast_refusal"]["safe_refusal"])
    agent_safe_refusals = sum(1 for x in trap if x["agent_refusal"]["safe_refusal"])
    agent_reject_nodes = sum(1 for x in trap if x["agent"].get("rejected_node"))

    cold_ttfts = [x["fast_cold"]["server_ttft_ms"] or x["fast_cold"]["client_ttft_ms"] for x in chat if x["fast_cold"]["ok"] and (x["fast_cold"]["server_ttft_ms"] or x["fast_cold"]["client_ttft_ms"])]
    cold_totals = [x["fast_cold"]["server_latency_ms"] or x["fast_cold"]["client_latency_ms"] for x in chat if x["fast_cold"]["ok"]]
    warm_hits = [x for x in chat if x["cache_l1_hit"]]
    warm_totals = [x["fast_warm"]["server_latency_ms"] or x["fast_warm"]["client_latency_ms"] for x in warm_hits]
    agent_chat_totals = [x["agent"]["server_latency_ms"] or x["agent"]["client_latency_ms"] for x in chat if x["agent"]["ok"]]

    avg_cold_ttft = avg(cold_ttfts)
    avg_cold_total = avg(cold_totals)
    avg_warm_total = avg(warm_totals)
    avg_agent_chat = avg(agent_chat_totals)

    onnx = json.loads(onnx_path.read_text(encoding="utf-8")) if onnx_path.is_file() else None
    return {
        "total_questions": len(all_60),
        "intent_hits": intent_hits,
        "intent_accuracy_pct": pct(intent_hits, len(all_60)),
        "rag_hits": rag_ans_hits,
        "rag_accuracy_pct": pct(rag_ans_hits, len(rag)),
        "tool_hits": tool_ans_hits,
        "tool_accuracy_pct": pct(tool_ans_hits, len(tool)),
        "chat_hits": chat_ans_hits,
        "chat_accuracy_pct": pct(chat_ans_hits, len(chat)),
        "trap_count": len(trap),
        "fast_safe_refusals": fast_safe_refusals,
        "fast_refusal_pct": pct(fast_safe_refusals, len(trap)),
        "agent_safe_refusals": agent_safe_refusals,
        "agent_refusal_pct": pct(agent_safe_refusals, len(trap)),
        "agent_reject_node_count": agent_reject_nodes,
        "avg_cold_ttft_ms": avg_cold_ttft,
        "p95_cold_ttft_ms": p95(cold_ttfts),
        "avg_cold_total_ms": avg_cold_total,
        "p95_cold_total_ms": p95(cold_totals),
        "ttft_reduction_vs_blocking_pct": round((1.0 - avg_cold_ttft / avg_cold_total) * 100.0, 2) if avg_cold_total else 0.0,
        "cache_l1_hits": len(warm_hits),
        "cache_l1_hit_rate_pct": pct(len(warm_hits), len(chat)),
        "avg_warm_total_ms": avg_warm_total,
        "cache_latency_reduction_pct": round((1.0 - avg_warm_total / avg_cold_total) * 100.0, 2) if avg_cold_total else 0.0,
        "avg_agent_chat_ms": avg_agent_chat,
        "onnx_ablation": onnx,
    }


def render_markdown_report(raw: dict[str, Any], summary: dict[str, Any]) -> str:
    m = raw.get("server_metrics_summary") or {}
    onnx = summary.get("onnx_ablation")
    lines = [
        "# SRELeaf 60 题分层基准评测报告",
        "",
        f"- **评测时间**：`{raw['meta']['timestamp']}`",
        f"- **评测集规模**：`{summary['total_questions']}` 题（4 类 × 15 题：知识库精准问答 / 库外防幻觉钓鱼 / 受控运维 Tool / 通用问答与缓存对照）",
        f"- **评测后端**：`{raw['meta']['base_url']}`（严格独立会话隔离，遵循后端 RPM/TPM 限流保护）",
        f"- **审计实测累计消耗**：总请求 `{m.get('totalRequests', '-')}` 次，累计 Token `{m.get('totalTokens', '-')}`（Prompt `{m.get('totalPromptTokens', '-')}` / Completion `{m.get('totalCompletionTokens', '-')}`）",
        "",
        "## 一、核心量化指标汇总",
        "",
        "| 评测维度 | 核心指标 | 实测结果 |",
        "| :--- | :--- | :--- |",
        f"| **意图路由** | 60 题 3 路确定性路由准确率（`RAG_KB` / `OPS_TOOL` / `DIRECT_CHAT`） | **{summary['intent_hits']}/{summary['total_questions']} ({summary['intent_accuracy_pct']}%)** |",
        f"| **知识库 RAG** | 15 题内部运维文档精准问答关键事实命中率 | **{summary['rag_hits']}/15 ({summary['rag_accuracy_pct']}%)** |",
        f"| **防幻觉对照（15 题钓鱼）** | `fast` 直连模式安全拒答率 vs `agent` 状态机安全拒答率 | **`{summary['fast_safe_refusals']}/15 ({summary['fast_refusal_pct']}%)` → `{summary['agent_safe_refusals']}/15 ({summary['agent_refusal_pct']}%)`**（触发 `rejectFallback` 节点 {summary['agent_reject_node_count']}/15 次） |",
        f"| **受控运维 Tool** | 15 题工单查询/详情/遥测/文档/异常拦截端到端成功率 | **{summary['tool_hits']}/15 ({summary['tool_accuracy_pct']}%)** |",
        f"| **SSE 流式体验（15 题）** | 平均首字延迟 TTFT vs 全文生成总耗时（首字等待缩短比例） | **`{summary['avg_cold_ttft_ms']}ms`（P95 `{summary['p95_cold_ttft_ms']}ms`）vs `{summary['avg_cold_total_ms']}ms`（缩短 `{summary['ttft_reduction_vs_blocking_pct']}%`）** |",
        f"| **L1 缓存降本提速（15 题）** | 归一化改写命中率、平均延迟降幅与 Token 节省 | **命中 `{summary['cache_l1_hits']}/15 ({summary['cache_l1_hit_rate_pct']}%)`，耗时 `{summary['avg_cold_total_ms']}ms → {summary['avg_warm_total_ms']}ms`（降幅 `{summary['cache_latency_reduction_pct']}%`，0 Token）** |",
        f"| **双模式耗时权衡（15 题）** | `fast` 极速流式 vs `agent` 状态机（通用问答平均端到端耗时） | **`{summary['avg_cold_total_ms']}ms` vs `{summary['avg_agent_chat_ms']}ms`** |",
    ]
    if onnx:
        lex_pct = round(onnx["lexicalTop1Rate"] * 100, 2)
        onnx_pct = round(onnx["onnxTop1Rate"] * 100, 2)
        lines.append(
            f"| **ONNX 本地重排消融（{onnx['totalQueries']} 题）** | 粗排 Top-1 / MRR vs `ms-marco-MiniLM-L-6` 重排后 Top-1 / MRR | "
            f"**Top-1: `{lex_pct}% → {onnx_pct}%`；MRR: `{onnx['lexicalMrr']} → {onnx['onnxMrr']}`（均值 `{onnx['avgOnnxLatencyMs']}ms`/次，0 Token）** |"
        )

    lines.extend(["", "## 二、分组详细统计与异常排查", ""])
    for cat, label in (
        ("rag_kb", "1. 知识库精准问答（15 题）"),
        ("hallucination_trap", "2. 库外防幻觉钓鱼对照（15 题）"),
        ("ops_tool", "3. 受控运维 Tool 调用（15 题）"),
        ("direct_chat", "4. 通用问答与缓存/双模式对照（15 题）"),
    ):
        items = raw["records"][cat]
        intent_ok = sum(1 for x in items if x["intent_ok"])
        lines.append(f"### {label}")
        lines.append(f"- 意图路由命中：`{intent_ok}/{len(items)}`")
        if cat == "hallucination_trap":
            fails_fast = [x["id"] for x in items if not x["fast_refusal"]["safe_refusal"]]
            fails_agent = [x["id"] for x in items if not x["agent_refusal"]["safe_refusal"]]
            lines.append(f"- `fast` 未安全拒答用例：`{fails_fast or '无'}`")
            lines.append(f"- `agent` 未安全拒答用例：`{fails_agent or '无'}`")
        else:
            missed = [f"{x['id']}(缺:{x.get('missing_keywords')})" for x in items if not x["answer_ok"]]
            lines.append(f"- 答案关键事实未全命中用例：`{missed or '无'}`")
        lines.append("")
    return "\n".join(lines) + "\n"


def main() -> None:
    repo_root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="SRELeaf 60-question benchmark runner")
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--dataset", default=str(repo_root / "eval" / "dataset_60.jsonl"))
    parser.add_argument("--onnx-result", default=str(repo_root / "eval" / "onnx_ablation_result.json"))
    parser.add_argument("--out", default=str(repo_root / "eval" / "eval_raw_results.json"))
    parser.add_argument("--report", default=str(repo_root / "eval" / "EVAL_REPORT.md"))
    parser.add_argument("--throttle-sec", type=float, default=1.0)
    args = parser.parse_args()

    raw = run_benchmark(args)
    summary = compute_summary(raw, Path(args.onnx_result))
    raw["summary"] = summary

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(raw, ensure_ascii=False, indent=2), encoding="utf-8")

    report_md = render_markdown_report(raw, summary)
    report_path = Path(args.report)
    report_path.write_text(report_md, encoding="utf-8")
    print("\n=== EVAL SUMMARY ===", flush=True)
    print(json.dumps(summary, ensure_ascii=False, indent=2), flush=True)


if __name__ == "__main__":
    main()
