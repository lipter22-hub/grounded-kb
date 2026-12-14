#!/usr/bin/env python3
"""知源知识库（grounded-kb）压测脚本 —— 纯 Python 3 标准库，无第三方依赖。

用法示例（在仓库根目录执行）：
  # 1) chat 接口并发压测：5 并发、共 20 次、topK=5；--spoof-ip 让每个请求带随机 X-Forwarded-For，
  #    避免同一个 IP 触发 /api/chat 的 20 次/分钟限流（每个请求都会真实调用模型，按量计费，慎调大 total）
  python scripts/loadtest.py --mode chat --concurrency 5 --total 20 --top-k 5 --spoof-ip

  # 2) 检索接口压测：不调用模型，可放心加大并发/次数
  python scripts/loadtest.py --mode search --concurrency 10 --total 100 --top-k 5 --spoof-ip

  # 3) 限流验证（独立模式，不跑压测循环）：用同一个随机测试 IP 连续请求 /api/chat 共 chat-limit+5 次，
  #    期望前 chat-limit 次通过、之后返回 HTTP 429 + Retry-After 响应头。
  #    --chat-limit 必须与服务端 RATE_LIMIT_CHAT_LIMIT（默认 20）一致。
  python scripts/loadtest.py --rate-limit-test --chat-limit 20

  # 4) 压测结果：默认写 scripts/loadtest-report.json，同时写同名 .md 摘要；可用 --output 指定。
  python scripts/loadtest.py --mode search --total 50 --output scripts/loadtest-search-report.json

说明：
- 服务地址默认 http://127.0.0.1:8080，可用 --base-url 覆盖；compose 用 APP_PORT=18080 时改成 http://127.0.0.1:18080。
- 脚本通过 urllib 直连目标地址（显式禁用系统代理），避免本机代理环境变量干扰 localhost 压测。
- 真实问题默认读取 backend/eval/questions.jsonl 中 should_refuse=false 的题目并轮转使用；
  文件不存在时回退到内置问题列表（含「知源知识库支持哪些文档格式？」）。
- chat 统计：HTTP 状态、错误率、latency min/avg/P50/P90/P95/P99/max、吞吐（req/s）、refused 数量、平均引用数。
  search 统计：同样延迟/错误指标，额外统计平均检索结果数与 top1 文档。
- 退出码：压测模式恒为 0（统计结果见报告）；--rate-limit-test 通过为 0、失败为 1；参数错误为 2。
"""

from __future__ import annotations

import argparse
import json
import math
import random
import statistics
import sys
import time
import urllib.error
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

# 内置兜底问题（backend/eval/questions.jsonl 缺失时使用）；均为知识库可回答的真实问题
DEFAULT_QUESTIONS: List[str] = [
    "知源知识库支持哪些文档格式？",
    "支持哪些文件格式？",
    "单个文件大小上限是多少？",
    "文档从上传到可用要经历哪些状态？",
    "切块的默认参数是什么？",
    "为什么选择 PostgreSQL + pgvector？",
    "RRF 的默认 k 是多少？",
    "拒答有哪两条路径？",
    "评测关注哪些指标？",
    "MRR 指标的含义是什么？",
]

# 用于 --spoof-ip 的“公网样式”IP 首段（仅作为限流 key，不会真的发包到这些地址）
_SPOOF_FIRST_OCTETS = (11, 23, 45, 67, 89, 101, 113, 134, 151, 167, 183, 199, 211)

# 禁用环境代理（HTTP_PROXY 等），确保直连 --base-url
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


# ---------------------------------------------------------------------------
# 基础工具
# ---------------------------------------------------------------------------
def configure_stdio() -> None:
    """尽量把标准输出切到 UTF-8，避免 Windows 重定向/CI 下的乱码。"""
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[attr-defined]
        except Exception:
            pass


def now_iso() -> str:
    return datetime.now().astimezone().isoformat(timespec="seconds")


def load_questions(explicit: Optional[str]) -> Tuple[List[str], str]:
    """加载真实问题列表；返回 (问题列表, 来源说明)。"""
    if explicit:
        candidates = [Path(explicit)]
    else:
        here = Path(__file__).resolve()
        candidates = [
            Path.cwd() / "backend" / "eval" / "questions.jsonl",
            here.parent.parent / "backend" / "eval" / "questions.jsonl",
        ]
    for path in candidates:
        if not path.is_file():
            continue
        questions: List[str] = []
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line:
                continue
            try:
                item = json.loads(line)
            except json.JSONDecodeError:
                continue
            if isinstance(item, dict) and item.get("should_refuse") is False and item.get("question"):
                questions.append(str(item["question"]))
        if questions:
            return questions, str(path)
        if explicit:
            raise SystemExit(f"[loadtest] 问题文件 {path} 中没有 should_refuse=false 的题目")
    if explicit:
        raise SystemExit(f"[loadtest] 问题文件不存在：{explicit}")
    return list(DEFAULT_QUESTIONS), "built-in fallback (backend/eval/questions.jsonl not found)"


def random_spoof_ip(rng: random.Random) -> str:
    """生成随机公网样式 IP，仅用作 X-Forwarded-For 限流 key。"""
    return "{}.{}.{}.{}".format(
        rng.choice(_SPOOF_FIRST_OCTETS),
        rng.randint(0, 255),
        rng.randint(0, 255),
        rng.randint(1, 254),
    )


def new_rate_limit_ip() -> str:
    """为限流测试生成一个本次运行专用的测试 IP（RFC 5737 文档网段，随机取一个，避免跨次运行互相污染）。"""
    prefix = random.SystemRandom().choice(("192.0.2", "198.51.100", "203.0.113"))
    return f"{prefix}.{random.SystemRandom().randint(1, 254)}"


def endpoint_url(base_url: str, path: str) -> str:
    return base_url.rstrip("/") + path


# ---------------------------------------------------------------------------
# HTTP
# ---------------------------------------------------------------------------
def post_json(
    url: str,
    payload: Dict[str, Any],
    extra_headers: Optional[Dict[str, str]],
    timeout: float,
) -> Dict[str, Any]:
    """发送 POST JSON 请求，绝不抛异常；返回 status/latency/headers/body/raw_text/network_error。"""
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json", "Accept": "application/json"}
    if extra_headers:
        headers.update(extra_headers)
    request = urllib.request.Request(url, data=data, headers=headers, method="POST")

    started = time.perf_counter()
    status: Optional[int] = None
    response_headers: Dict[str, str] = {}
    raw = b""
    network_error: Optional[str] = None
    try:
        with _OPENER.open(request, timeout=timeout) as response:
            status = int(response.status)
            response_headers = {str(k).lower(): str(v) for k, v in response.headers.items()}
            raw = response.read()
    except urllib.error.HTTPError as exc:
        status = int(exc.code)
        try:
            response_headers = {str(k).lower(): str(v) for k, v in exc.headers.items()} if exc.headers else {}
            raw = exc.read()
        except Exception:
            raw = b""
    except Exception as exc:  # 连接拒绝、超时、DNS 等
        network_error = f"{type(exc).__name__}: {exc}"
    latency_s = time.perf_counter() - started

    body: Any = None
    parse_error: Optional[str] = None
    if raw:
        try:
            body = json.loads(raw.decode("utf-8", errors="replace"))
        except Exception as exc:
            parse_error = f"响应不是合法 JSON: {exc}"
    raw_text = raw.decode("utf-8", errors="replace") if raw else ""

    return {
        "status": status,
        "latency_s": latency_s,
        "headers": response_headers,
        "body": body,
        "raw_text": raw_text,
        "network_error": network_error,
        "parse_error": parse_error,
    }


_NETWORK_HINTS = {
    "ConnectionRefusedError": "连接被拒绝：服务未启动或地址/端口不对",
    "URLError": "无法连接：服务未启动或地址/端口不对（也可能是代理/防火墙）",
    "TimeoutError": "请求超时：可调大 --timeout；chat 模式下模型响应可能较慢",
    "socket.timeout": "请求超时：可调大 --timeout；chat 模式下模型响应可能较慢",
}


def describe_network_error(error: str) -> str:
    for key, hint in _NETWORK_HINTS.items():
        if error.startswith(key) or key in error:
            return f"{error}（{hint}）"
    return error


def preview_text(text: str, limit: int = 200) -> Optional[str]:
    text = " ".join(text.split())
    if not text:
        return None
    return text if len(text) <= limit else text[:limit] + "…"


# ---------------------------------------------------------------------------
# 单请求执行与结果解析
# ---------------------------------------------------------------------------
def execute_one(
    index: int,
    args: argparse.Namespace,
    base_url: str,
    question: str,
    spoof_ip: Optional[str],
) -> Dict[str, Any]:
    """执行一次 chat/search 请求并返回结构化记录（不抛异常）。"""
    is_chat = args.mode == "chat"
    extra_headers = {"X-Forwarded-For": spoof_ip} if spoof_ip else None
    if is_chat:
        url = endpoint_url(base_url, "/api/chat")
        payload: Dict[str, Any] = {"question": question, "topK": args.top_k}
    else:
        url = endpoint_url(base_url, "/api/search")
        payload = {"query": question, "topK": args.top_k, "candidates": args.candidates}

    res = post_json(url, payload, extra_headers, args.timeout)
    status = res["status"]
    body = res["body"]
    headers = res["headers"]
    data = body.get("data") if isinstance(body, dict) and isinstance(body.get("data"), dict) else {}
    code = body.get("code") if isinstance(body, dict) else None
    ok = status == 200 and isinstance(body, dict) and code == 200

    error: Optional[str] = None
    if res["network_error"]:
        error = describe_network_error(res["network_error"])
    elif res["parse_error"]:
        error = res["parse_error"]
    elif not ok:
        message = body.get("message") if isinstance(body, dict) else None
        if message:
            error = f"HTTP {status}: {message}"
        elif status is not None and status != 200:
            error = f"HTTP {status}: {preview_text(res['raw_text'], 160) or '无响应体'}"
        else:
            error = f"HTTP {status}, code={code}: {preview_text(res['raw_text'], 160) or '无响应体'}"

    server_latency = data.get("latencyMs") if isinstance(data.get("latencyMs"), (int, float)) else None
    record: Dict[str, Any] = {
        "index": index,
        "kind": args.mode,
        "input": question,
        "spoof_ip": spoof_ip,
        "status": status,
        "ok": ok,
        "latency_ms": round(res["latency_s"] * 1000.0, 1),
        "server_latency_ms": round(float(server_latency), 1) if server_latency is not None else None,
        "retry_after": headers.get("retry-after"),
        "error": error,
    }

    if is_chat:
        refused = data.get("refused")
        citations = data.get("citations")
        answer = data.get("answer")
        record["refused"] = refused if isinstance(refused, bool) else None
        record["citations"] = len(citations) if isinstance(citations, list) else None
        record["answer_preview"] = preview_text(answer, 80) if isinstance(answer, str) else None
    else:
        results = data.get("results")
        results_list = results if isinstance(results, list) else None
        record["result_count"] = len(results_list) if results_list is not None else None
        top_doc = None
        top_score = None
        if results_list:
            first = results_list[0]
            if isinstance(first, dict):
                top_doc = first.get("documentName") or first.get("documentId")
                top_score = first.get("fusedScore")
        record["top_document"] = top_doc
        record["top_score"] = round(float(top_score), 6) if isinstance(top_score, (int, float)) else None

    if not ok:
        record["response_preview"] = preview_text(res["raw_text"], 200)
    return record


# ---------------------------------------------------------------------------
# 统计
# ---------------------------------------------------------------------------
def percentile(sorted_values: Sequence[float], p: float) -> Optional[float]:
    """线性插值分位数（p 取 0–100）；输入必须已升序。"""
    if not sorted_values:
        return None
    if len(sorted_values) == 1:
        return float(sorted_values[0])
    k = (len(sorted_values) - 1) * (p / 100.0)
    lo = math.floor(k)
    hi = math.ceil(k)
    if lo == hi:
        return float(sorted_values[lo])
    return float(sorted_values[lo] + (sorted_values[hi] - sorted_values[lo]) * (k - lo))


def latency_stats(values: Sequence[Optional[float]]) -> Dict[str, Optional[float]]:
    """输入毫秒延迟序列，输出 min/avg/P50/P90/P95/P99/max。"""
    vals = sorted(float(v) for v in values if v is not None)
    if not vals:
        return {"count": 0, "min_ms": None, "avg_ms": None, "p50_ms": None,
                "p90_ms": None, "p95_ms": None, "p99_ms": None, "max_ms": None}
    return {
        "count": len(vals),
        "min_ms": round(vals[0], 1),
        "avg_ms": round(statistics.fmean(vals), 1),
        "p50_ms": round(percentile(vals, 50), 1),
        "p90_ms": round(percentile(vals, 90), 1),
        "p95_ms": round(percentile(vals, 95), 1),
        "p99_ms": round(percentile(vals, 99), 1),
        "max_ms": round(vals[-1], 1),
    }


def build_load_summary(
    records: List[Dict[str, Any]],
    args: argparse.Namespace,
    duration_s: float,
    total_planned: int,
) -> Dict[str, Any]:
    """汇总压测统计。"""
    total = len(records)
    ok_records = [r for r in records if r["ok"]]
    errors = total - len(ok_records)
    status_counts: Counter = Counter()
    for r in records:
        status_counts[str(r["status"]) if r["status"] is not None else "network_error"] += 1

    all_latency = latency_stats([r["latency_ms"] for r in records])
    ok_latency = latency_stats([r["latency_ms"] for r in ok_records])

    summary: Dict[str, Any] = {
        "total": total,
        "planned": total_planned,
        "success": len(ok_records),
        "errors": errors,
        "error_rate": round(errors / total, 4) if total else None,
        "success_rate": round(len(ok_records) / total, 4) if total else None,
        "status_counts": dict(sorted(status_counts.items())),
        "duration_seconds": round(duration_s, 3),
        "throughput_rps": round(total / duration_s, 2) if duration_s > 0 and total else None,
        "latency_ms": all_latency,
        "success_latency_ms": ok_latency,
        "latency_scope": "latency_ms 覆盖全部已完成请求（含 HTTP 错误/超时）；success_latency_ms 仅统计成功请求",
    }

    if args.mode == "chat":
        refused_count = sum(1 for r in ok_records if r.get("refused") is True)
        citation_values = [r["citations"] for r in ok_records if isinstance(r.get("citations"), int)]
        server_latencies = [r["server_latency_ms"] for r in ok_records if r.get("server_latency_ms") is not None]
        summary["chat"] = {
            "refused": refused_count,
            "refused_rate": round(refused_count / len(ok_records), 4) if ok_records else None,
            "answered": len(ok_records) - refused_count,
            "avg_citations": round(statistics.fmean(citation_values), 2) if citation_values else None,
            "citations_min": min(citation_values) if citation_values else None,
            "citations_max": max(citation_values) if citation_values else None,
            "avg_server_latency_ms": round(statistics.fmean(server_latencies), 1) if server_latencies else None,
        }
    else:
        result_counts = [r["result_count"] for r in ok_records if isinstance(r.get("result_count"), int)]
        top_docs = Counter(r["top_document"] for r in ok_records if r.get("top_document"))
        summary["search"] = {
            "avg_results": round(statistics.fmean(result_counts), 2) if result_counts else None,
            "results_min": min(result_counts) if result_counts else None,
            "results_max": max(result_counts) if result_counts else None,
            "top_documents": dict(top_docs.most_common(5)),
        }
    return summary


# ---------------------------------------------------------------------------
# 压测主流程
# ---------------------------------------------------------------------------
def run_load(args: argparse.Namespace, base_url: str, questions: List[str]) -> int:
    started_at = now_iso()
    total = args.total
    rng = random.Random(args.seed)  # 仅用于可复现地生成 spoof IP；问题按顺序轮转
    spoof_ips: List[Optional[str]] = [random_spoof_ip(rng) if args.spoof_ip else None for _ in range(total)]
    inputs = [questions[i % len(questions)] for i in range(total)]

    print(
        f"[loadtest] mode={args.mode} base_url={base_url} concurrency={args.concurrency} total={total} "
        f"top_k={args.top_k}" + (f" candidates={args.candidates}" if args.mode == "search" else "")
        + f" spoof_ip={'on' if args.spoof_ip else 'off'}"
    )

    records: List[Dict[str, Any]] = []
    started = time.perf_counter()
    with ThreadPoolExecutor(max_workers=args.concurrency, thread_name_prefix="loadtest") as pool:
        futures = {
            pool.submit(execute_one, i, args, base_url, inputs[i], spoof_ips[i]): i
            for i in range(total)
        }
        done = 0
        for future in as_completed(futures):
            record = future.result()
            records.append(record)
            done += 1
            if args.mode == "chat":
                extra = (
                    f"refused={record.get('refused')} citations={record.get('citations')}"
                    if record["ok"]
                    else (record.get("error") or "error")
                )
            else:
                extra = (
                    f"results={record.get('result_count')} top={record.get('top_document')}"
                    if record["ok"]
                    else (record.get("error") or "error")
                )
            print(
                f"[{done}/{total}] #{record['index'] + 1} status={record['status']} "
                f"latency={record['latency_ms']}ms {extra}"
            )
    duration_s = time.perf_counter() - started
    records.sort(key=lambda r: r["index"])

    summary = build_load_summary(records, args, duration_s, total)
    report: Dict[str, Any] = {
        "meta": {
            "tool": "scripts/loadtest.py",
            "report_type": "load",
            "mode": args.mode,
            "base_url": base_url,
            "endpoint": "/api/chat" if args.mode == "chat" else "/api/search",
            "concurrency": args.concurrency,
            "total": total,
            "top_k": args.top_k,
            "candidates": args.candidates if args.mode == "search" else None,
            "timeout_seconds": args.timeout,
            "spoof_ip": args.spoof_ip,
            "seed": args.seed,
            "questions_source": args.questions_source,
            "started_at": started_at,
            "finished_at": now_iso(),
            "duration_seconds": round(duration_s, 3),
        },
        "summary": summary,
        "requests": records,
    }

    json_path, md_path = write_reports(args.output, report, render_load_markdown(report))
    print_summary(summary, args.mode)
    print(f"[loadtest] 报告已写入：{json_path}")
    print(f"[loadtest] 摘要已写入：{md_path}")
    return 0


# ---------------------------------------------------------------------------
# 限流验证（--rate-limit-test）
# ---------------------------------------------------------------------------
def run_rate_limit_test(args: argparse.Namespace, base_url: str, questions: List[str]) -> int:
    limit = args.chat_limit
    if limit <= 0:
        print("[loadtest] --chat-limit 必须为正整数", file=sys.stderr)
        return 2
    send = limit + 5
    question = questions[0]
    probe_ip = new_rate_limit_ip()
    url = endpoint_url(base_url, "/api/chat")
    started_at = now_iso()

    print(
        f"[loadtest] rate-limit test: POST {url} x{send}（limit={limit} + 5）"
        f" spoof_ip={probe_ip} topK=1 timeout={args.timeout}s"
    )

    records: List[Dict[str, Any]] = []
    started = time.perf_counter()
    for i in range(send):
        record = execute_one(i, args, base_url, question, probe_ip)
        # 限流测试只需状态/耗时/Retry-After，不保留答案正文，报告更精简
        record.pop("answer_preview", None)
        record.pop("response_preview", None)
        records.append(record)
        print(
            f"[rate-limit {i + 1}/{send}] status={record['status']} latency={record['latency_ms']}ms"
            + (f" retry_after={record['retry_after']}" if record["retry_after"] else "")
            + ("" if record["ok"] or record["status"] == 429 else f" {record.get('error')}")
        )
    duration_s = time.perf_counter() - started

    ok_429 = [r for r in records if r["status"] == 429]
    first_429_index = next((r["index"] for r in records if r["status"] == 429), None)
    retry_after_values = [r["retry_after"] for r in ok_429]
    retry_after_ok = bool(ok_429) and all(
        r["retry_after"] is not None
        and str(r["retry_after"]).strip().isdigit()
        and int(str(r["retry_after"]).strip()) >= 1
        for r in ok_429
    )
    network_errors = sum(1 for r in records if r["status"] is None)
    non_429_errors = sum(1 for r in records if r["status"] not in (None, 200, 429))
    passed = len(ok_429) >= 5 and retry_after_ok
    status_counts: Counter = Counter()
    for r in records:
        status_counts[str(r["status"]) if r["status"] is not None else "network_error"] += 1

    if network_errors:
        verdict = "无法连接服务，限流验证未执行成功"
    elif passed and first_429_index == limit:
        verdict = f"通过：前 {limit} 次放行，第 {limit + 1} 次起返回 429，且带合法 Retry-After"
    elif passed:
        verdict = (
            f"通过（429 + Retry-After 正常），但首次 429 出现在第 {(first_429_index or 0) + 1} 次，"
            f"与服务端期望 limit={limit} 不一致，请核对服务端 RATE_LIMIT_CHAT_LIMIT"
        )
    elif not ok_429:
        verdict = f"未观察到 429：{send} 次请求均未触发限流（检查 RATE_LIMIT_ENABLED / limit 是否大于 {send}）"
    else:
        verdict = f"出现 {len(ok_429)} 次 429，但 Retry-After 响应头缺失或非法"

    rate_limit_result: Dict[str, Any] = {
        "description": "同一 IP 连续 POST /api/chat，期望 limit 次放行后返回 429 + Retry-After",
        "passed": passed,
        "verdict": verdict,
        "spoof_ip": probe_ip,
        "endpoint": "/api/chat",
        "question": question,
        "expected_limit": limit,
        "requests_sent": send,
        "first_429_index": first_429_index,
        "first_429_request_number": (first_429_index + 1) if first_429_index is not None else None,
        "limit_matches_expectation": first_429_index == limit,
        "count_429": len(ok_429),
        "retry_after_values": retry_after_values,
        "retry_after_valid": retry_after_ok,
        "status_counts": dict(sorted(status_counts.items())),
        "duration_seconds": round(duration_s, 3),
        "requests": records,
    }
    report: Dict[str, Any] = {
        "meta": {
            "tool": "scripts/loadtest.py",
            "report_type": "rate_limit",
            "base_url": base_url,
            "chat_limit": limit,
            "timeout_seconds": args.timeout,
            "started_at": started_at,
            "finished_at": now_iso(),
            "duration_seconds": round(duration_s, 3),
        },
        "rate_limit_test": rate_limit_result,
    }

    json_path, md_path = write_reports(args.output, report, render_rate_limit_markdown(report))
    print(f"[rate-limit] 结论：{'PASS' if passed else 'FAIL'} — {verdict}")
    print(
        f"[rate-limit] 状态码分布={rate_limit_result['status_counts']} "
        f"首次429={'第 ' + str(rate_limit_result['first_429_request_number']) + ' 次' if first_429_index is not None else '无'} "
        f"Retry-After={sorted(set(str(v) for v in retry_after_values))}"
    )
    print(f"[loadtest] 报告已写入：{json_path}")
    print(f"[loadtest] 摘要已写入：{md_path}")
    return 0 if passed else 1


# ---------------------------------------------------------------------------
# 报告输出
# ---------------------------------------------------------------------------
def write_reports(output_arg: str, report: Dict[str, Any], markdown: str) -> Tuple[str, str]:
    json_path = Path(output_arg)
    if json_path.suffix.lower() != ".json":
        json_path = json_path.with_suffix(".json")
    md_path = json_path.with_suffix(".md")
    json_path.parent.mkdir(parents=True, exist_ok=True)
    md_path.parent.mkdir(parents=True, exist_ok=True)
    json_path.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    md_path.write_text(markdown, encoding="utf-8")
    return str(json_path), str(md_path)


def md_escape(text: Any, limit: int = 60) -> str:
    s = " ".join(str(text if text is not None else "").split())
    if len(s) > limit:
        s = s[: limit - 1] + "…"
    return s.replace("|", "\\|")


def md_table(headers: Sequence[str], rows: Sequence[Sequence[Any]]) -> List[str]:
    lines = ["| " + " | ".join(headers) + " |", "| " + " | ".join("---" for _ in headers) + " |"]
    for row in rows:
        lines.append("| " + " | ".join("" if c is None else str(c) for c in row) + " |")
    return lines


def _fmt_num(value: Any, digits: int = 1) -> str:
    if value is None:
        return "-"
    if isinstance(value, float):
        return f"{value:.{digits}f}"
    return str(value)


def _latency_rows(stats: Dict[str, Optional[float]]) -> List[List[Any]]:
    return [
        ["全部已完成请求", stats.get("count"), _fmt_num(stats.get("min_ms")), _fmt_num(stats.get("avg_ms")),
         _fmt_num(stats.get("p50_ms")), _fmt_num(stats.get("p90_ms")), _fmt_num(stats.get("p95_ms")),
         _fmt_num(stats.get("p99_ms")), _fmt_num(stats.get("max_ms"))],
    ]


def render_load_markdown(report: Dict[str, Any]) -> str:
    meta = report["meta"]
    summary = report["summary"]
    records = report["requests"]
    mode = meta["mode"]
    is_chat = mode == "chat"
    lines: List[str] = []
    lines.append("# 知源知识库压测报告（Load Test）")
    lines.append("")
    lines.append(f"- 生成时间：{meta['finished_at']}")
    lines.append(f"- 目标：`{meta['base_url']}{meta['endpoint']}`（mode=`{mode}`）")
    lines.append(
        f"- 并发：{meta['concurrency']}；总请求：{meta['total']}；topK：{meta['top_k']}"
        + (f"；candidates：{meta['candidates']}" if not is_chat and meta.get("candidates") is not None else "")
    )
    lines.append(
        f"- X-Forwarded-For 随机：{'开启' if meta['spoof_ip'] else '关闭'}；"
        f"问题来源：`{meta['questions_source']}`；超时：{meta['timeout_seconds']}s"
    )
    lines.append("")
    lines.append("## 汇总")
    lines.append("")
    rows: List[List[Any]] = [
        ["总请求数", summary["total"]],
        ["成功数", summary["success"]],
        ["失败数", summary["errors"]],
        ["错误率", f"{summary['error_rate'] * 100:.2f}%" if summary["error_rate"] is not None else "-"],
        ["HTTP 状态分布", ", ".join(f"{k}: {v}" for k, v in summary["status_counts"].items()) or "-"],
        ["总耗时", f"{summary['duration_seconds']} s"],
        ["吞吐", f"{summary['throughput_rps']} req/s" if summary["throughput_rps"] is not None else "-"],
    ]
    if is_chat:
        chat = summary.get("chat", {})
        rows += [
            ["refused 数量", chat.get("refused")],
            ["拒答率（成功请求中）", f"{chat['refused_rate'] * 100:.2f}%" if chat.get("refused_rate") is not None else "-"],
            ["平均引用数", _fmt_num(chat.get("avg_citations"), 2)],
            ["引用数范围", f"{chat.get('citations_min')}–{chat.get('citations_max')}" if chat.get("citations_min") is not None else "-"],
            ["平均服务端耗时（latencyMs）", _fmt_num(chat.get("avg_server_latency_ms"), 1) + " ms" if chat.get("avg_server_latency_ms") is not None else "-"],
        ]
    else:
        search = summary.get("search", {})
        rows += [
            ["平均检索结果数", _fmt_num(search.get("avg_results"), 2)],
            ["结果数范围", f"{search.get('results_min')}–{search.get('results_max')}" if search.get("results_min") is not None else "-"],
            ["top1 文档分布", ", ".join(f"{k}×{v}" for k, v in (search.get("top_documents") or {}).items()) or "-"],
        ]
    lines += md_table(["指标", "值"], rows)
    lines.append("")
    lines.append("## 延迟（毫秒）")
    lines.append("")
    lat_headers = ["范围", "样本数", "min", "avg", "P50", "P90", "P95", "P99", "max"]
    lat_rows = _latency_rows(summary["latency_ms"])
    lat_rows.append(
        ["仅成功请求", summary["success_latency_ms"].get("count"), _fmt_num(summary["success_latency_ms"].get("min_ms")),
         _fmt_num(summary["success_latency_ms"].get("avg_ms")), _fmt_num(summary["success_latency_ms"].get("p50_ms")),
         _fmt_num(summary["success_latency_ms"].get("p90_ms")), _fmt_num(summary["success_latency_ms"].get("p95_ms")),
         _fmt_num(summary["success_latency_ms"].get("p99_ms")), _fmt_num(summary["success_latency_ms"].get("max_ms"))]
    )
    lines += md_table(lat_headers, lat_rows)
    lines.append("")
    lines.append("## 逐请求明细")
    lines.append("")
    detail_headers = ["#", "问题/查询", "HTTP", "耗时(ms)", "结果", "备注"]
    detail_rows: List[List[Any]] = []
    max_detail_rows = 200
    for r in records[:max_detail_rows]:
        if r["ok"]:
            if is_chat:
                result = f"refused={r.get('refused')}, citations={r.get('citations')}"
                note = r.get("answer_preview") or ""
            else:
                result = f"results={r.get('result_count')}"
                note = f"top={r.get('top_document')}" if r.get("top_document") else ""
        else:
            result = "ERROR"
            note = r.get("error") or ""
        detail_rows.append([r["index"] + 1, md_escape(r["input"], 36), r["status"], r["latency_ms"], result, md_escape(note, 80)])
    lines += md_table(detail_headers, detail_rows)
    if len(records) > max_detail_rows:
        lines.append("")
        lines.append(f"> 明细仅展示前 {max_detail_rows} 条，完整 {len(records)} 条见同名 JSON 的 `requests` 数组。")
    lines.append("")
    lines.append("## 口径说明")
    lines.append("")
    lines.append("- 延迟为客户端端到端计时（含建连、排队、模型/检索处理与读响应）；`latency_ms` 覆盖全部已完成请求，失败请求（含 429/超时）也会计入。")
    lines.append("- 错误率 = 非成功请求数 / 总请求数；成功指 HTTP 200 且响应体 `code == 200`。")
    lines.append("- 吞吐 = 总请求数 / 墙钟耗时（并发下的整体吞吐，不是单连接 QPS）。")
    if is_chat:
        lines.append("- chat 每次请求都会真实调用模型（按量计费），`--spoof-ip` 只是给限流器不同的 IP key，避免 20 次/分钟限流干扰压测。")
    lines.append("")
    return "\n".join(lines)


def render_rate_limit_markdown(report: Dict[str, Any]) -> str:
    meta = report["meta"]
    result = report["rate_limit_test"]
    records = result["requests"]
    lines: List[str] = []
    lines.append("# 知源知识库限流验证报告（Rate Limit Test）")
    lines.append("")
    lines.append(f"- 结论：**{'PASS ✅' if result['passed'] else 'FAIL ❌'}** — {result['verdict']}")
    lines.append(f"- 生成时间：{meta['finished_at']}")
    lines.append(f"- 目标：`{meta['base_url']}{result['endpoint']}`；测试 IP（X-Forwarded-For）：`{result['spoof_ip']}`")
    lines.append(f"- 问题：`{result['question']}`（topK=1）")
    lines.append("")
    lines.append("## 汇总")
    lines.append("")
    rows: List[List[Any]] = [
        ["期望限流阈值（--chat-limit）", result["expected_limit"]],
        ["实际发送请求数（limit + 5）", result["requests_sent"]],
        ["首次 429 出现在", f"第 {result['first_429_request_number']} 次" if result["first_429_request_number"] is not None else "未出现"],
        ["429 次数", result["count_429"]],
        ["Retry-After（去重）", ", ".join(sorted(set(str(v) for v in result["retry_after_values"]))) or "-"],
        ["Retry-After 合法（正整数）", "是" if result["retry_after_valid"] else "否"],
        ["首次 429 与期望阈值一致", "是" if result["limit_matches_expectation"] else "否（请核对服务端 RATE_LIMIT_CHAT_LIMIT）"],
        ["HTTP 状态分布", ", ".join(f"{k}: {v}" for k, v in result["status_counts"].items()) or "-"],
        ["总耗时", f"{result['duration_seconds']} s"],
    ]
    lines += md_table(["指标", "值"], rows)
    lines.append("")
    lines.append("## 逐请求明细")
    lines.append("")
    detail_rows = [
        [r["index"] + 1, r["status"], r["latency_ms"], r.get("retry_after") or "-",
         "放行" if r["ok"] else ("限流 429" if r["status"] == 429 else ("错误" if r["status"] is not None else "网络错误")),
         "" if r["ok"] or r["status"] == 429 else md_escape(r.get("error") or "", 80)]
        for r in records
    ]
    lines += md_table(["#", "HTTP", "耗时(ms)", "Retry-After", "结果", "备注"], detail_rows)
    lines.append("")
    lines.append("## 口径说明")
    lines.append("")
    lines.append("- 同一测试 IP 顺序请求 `/api/chat`；限流过滤器在进入业务逻辑前计数，因此前 `--chat-limit` 次放行，之后返回 429。")
    lines.append("- 期望 429 响应为 `{\"code\":429,\"message\":\"请求过于频繁，请稍后再试\"}` 且带 `Retry-After`（默认等于限流窗口 60 秒）。")
    lines.append("- 限流阈值由服务端 `RATE_LIMIT_CHAT_LIMIT`（默认 20）决定，`--chat-limit` 必须与之保持一致。")
    lines.append("- 每次运行随机使用一个 RFC 5737 测试网段 IP，避免上次运行的限流窗口影响本次结果；如两次运行间隔小于 60 秒且随机到同一 IP，可能提前出现 429。")
    lines.append("")
    return "\n".join(lines)


def print_summary(summary: Dict[str, Any], mode: str) -> None:
    lat = summary["latency_ms"]
    print("")
    print("=" * 72)
    print(f"压测汇总（mode={mode}）")
    print(f"  总请求={summary['total']} 成功={summary['success']} 失败={summary['errors']} "
          f"错误率={summary['error_rate'] * 100:.2f}%" if summary["error_rate"] is not None else "  总请求=0")
    print(f"  状态分布={summary['status_counts']}")
    print(f"  耗时={summary['duration_seconds']}s 吞吐={summary['throughput_rps']} req/s")
    print(f"  延迟(ms) 全部: min={lat['min_ms']} avg={lat['avg_ms']} P50={lat['p50_ms']} "
          f"P90={lat['p90_ms']} P95={lat['p95_ms']} P99={lat['p99_ms']} max={lat['max_ms']}")
    if mode == "chat":
        chat = summary.get("chat", {})
        print(f"  refused={chat.get('refused')} (拒答率={chat.get('refused_rate')}) "
              f"平均引用数={chat.get('avg_citations')} 平均服务端耗时={chat.get('avg_server_latency_ms')}ms")
    else:
        search = summary.get("search", {})
        print(f"  平均检索结果数={search.get('avg_results')} top1文档={search.get('top_documents')}")
    print("=" * 72)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------
def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="loadtest.py",
        description="知源知识库（grounded-kb）压测与限流验证脚本（纯标准库）",
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "示例：\n"
            "  python scripts/loadtest.py --mode chat --concurrency 5 --total 20 --spoof-ip\n"
            "  python scripts/loadtest.py --mode search --concurrency 10 --total 100 --spoof-ip\n"
            "  python scripts/loadtest.py --rate-limit-test --chat-limit 20\n"
            "  python scripts/loadtest.py --mode chat --total 10 --base-url http://127.0.0.1:18080 --spoof-ip\n"
        ),
    )
    parser.add_argument("--base-url", default="http://127.0.0.1:8080", help="服务地址（默认 http://127.0.0.1:8080）")
    parser.add_argument("--mode", choices=("chat", "search"), default="chat",
                        help="压测接口：chat=POST /api/chat；search=POST /api/search（默认 chat）")
    parser.add_argument("--concurrency", type=int, default=5, help="并发线程数（默认 5）")
    parser.add_argument("--total", type=int, default=20, help="总请求数（默认 20）")
    parser.add_argument("--top-k", type=int, default=5, help="请求 topK（默认 5）")
    parser.add_argument("--candidates", type=int, default=20, help="search 模式的 candidates 参数（默认 20）")
    parser.add_argument("--timeout", type=float, default=180.0, help="单请求超时秒数（默认 180）")
    parser.add_argument("--spoof-ip", action="store_true",
                        help="每个请求带随机 X-Forwarded-For（避免 chat 按 IP 20 次/分钟限流影响压测）")
    parser.add_argument("--seed", type=int, default=42, help="spoof IP 随机种子（默认 42；问题按顺序轮转）")
    parser.add_argument("--questions-file", default=None,
                        help="真实问题文件（默认自动读取 backend/eval/questions.jsonl 中 should_refuse=false 的题目）")
    parser.add_argument("--rate-limit-test", action="store_true",
                        help="限流验证模式（独立运行，不跑压测循环）：同一 IP 连续请求 /api/chat 共 chat-limit+5 次，验证 429 + Retry-After")
    parser.add_argument("--chat-limit", type=int, default=20,
                        help="服务端 /api/chat 限流阈值（默认 20，需与服务端 RATE_LIMIT_CHAT_LIMIT 一致；仅 --rate-limit-test 使用）")
    parser.add_argument("--output", default="scripts/loadtest-report.json",
                        help="报告输出路径（默认 scripts/loadtest-report.json；同时写同名 .md 摘要）")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    configure_stdio()
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.concurrency <= 0:
        parser.error("--concurrency 必须大于 0")
    if args.total <= 0:
        parser.error("--total 必须大于 0")
    if args.top_k <= 0:
        parser.error("--top-k 必须大于 0")
    if args.candidates <= 0:
        parser.error("--candidates 必须大于 0")
    if args.timeout <= 0:
        parser.error("--timeout 必须大于 0")

    questions, source = load_questions(args.questions_file)
    args.questions_source = source
    base_url = args.base_url.rstrip("/")

    if args.rate_limit_test:
        return run_rate_limit_test(args, base_url, questions)
    return run_load(args, base_url, questions)


if __name__ == "__main__":
    sys.exit(main())
