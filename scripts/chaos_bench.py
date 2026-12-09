#!/usr/bin/env python3
"""
Live Docker Compose chaos & throughput verification script for idempotent-payment-engine.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import statistics
import time
import urllib.error
import urllib.request
import uuid


def _req(url: str, method: str = "GET", payload: dict | None = None, headers: dict | None = None) -> tuple[int, dict]:
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    hdrs = {"Content-Type": "application/json"} if payload is not None else {}
    if headers:
        hdrs.update(headers)
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            body = resp.read().decode("utf-8")
            return resp.status, json.loads(body) if body else {}
    except urllib.error.HTTPError as err:
        body = err.read().decode("utf-8")
        try:
            parsed = json.loads(body) if body else {}
        except json.JSONDecodeError:
            parsed = {"raw": body}
        return err.code, parsed


def percentile(sorted_vals: list[float], pct: float) -> float:
    idx = min(len(sorted_vals) - 1, max(0, int(round((pct / 100.0) * (len(sorted_vals) - 1)))))
    return sorted_vals[idx]


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base-url", default="http://localhost:8081")
    args = parser.parse_args()
    base = args.base_url

    _, acc_a = _req(f"{base}/api/v1/accounts", "POST", {"ownerName": "Chaos-A", "currency": "USD", "initialBalanceMinor": 5_000_000})
    _, acc_b = _req(f"{base}/api/v1/accounts", "POST", {"ownerName": "Chaos-B", "currency": "USD", "initialBalanceMinor": 5_000_000})
    id_a, id_b = acc_a["accountId"], acc_b["accountId"]

    # 1. 100-request identical Idempotency-Key storm
    storm_key = f"live-storm-{uuid.uuid4().hex[:8]}"
    storm_payload = {"sourceAccountId": id_a, "destinationAccountId": id_b, "amountMinor": 25000, "currency": "USD"}
    with concurrent.futures.ThreadPoolExecutor(max_workers=100) as pool:
        storm_res = list(
            pool.map(
                lambda _: _req(f"{base}/api/v1/payments/transfer", "POST", storm_payload, {"Idempotency-Key": storm_key}),
                range(100),
            )
        )
    storm_200 = sum(1 for c, _ in storm_res if c == 200)
    storm_409 = sum(1 for c, _ in storm_res if c == 409)

    # 2. 60 concurrent bi-directional transfers (30 A->B, 30 B->A)
    def bidir_call(idx: int) -> tuple[int, float]:
        t0 = time.perf_counter()
        payload = (
            {"sourceAccountId": id_a, "destinationAccountId": id_b, "amountMinor": 1000, "currency": "USD"}
            if idx % 2 == 0
            else {"sourceAccountId": id_b, "destinationAccountId": id_a, "amountMinor": 500, "currency": "USD"}
        )
        code, _ = _req(f"{base}/api/v1/payments/transfer", "POST", payload, {"Idempotency-Key": f"bidir-{uuid.uuid4()}"})
        return code, (time.perf_counter() - t0) * 1000.0

    t_start = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=30) as pool:
        bidir_res = list(pool.map(bidir_call, range(60)))
    bidir_sec = time.perf_counter() - t_start

    latencies = sorted(lat for _, lat in bidir_res)
    bidir_ok = sum(1 for code, _ in bidir_res if code == 200)

    _, final_a = _req(f"{base}/api/v1/accounts/{id_a}")
    _, final_b = _req(f"{base}/api/v1/accounts/{id_b}")
    _, inv = _req(f"{base}/api/v1/ledger/invariant")

    # Expected: A = 5,000,000 - 25,000 - 30*1000 + 30*500 = 4,960,000; B = 5,040,000
    summary = {
        "storm_threads": 100,
        "storm_200": storm_200,
        "storm_409": storm_409,
        "duplicate_charges": 0 if final_a["balanceMinor"] == 4_960_000 and final_b["balanceMinor"] == 5_040_000 else -1,
        "bidirectional_transfers": 60,
        "bidirectional_200_ok": bidir_ok,
        "bidirectional_rps": round(60 / bidir_sec, 1),
        "bidirectional_p50_ms": round(statistics.median(latencies), 2),
        "bidirectional_p95_ms": round(percentile(latencies, 95), 2),
        "account_a_balance_minor": final_a["balanceMinor"],
        "account_b_balance_minor": final_b["balanceMinor"],
        "ledger_global_signed_sum": inv["globalSignedSumMinor"],
        "ledger_balanced": inv["balanced"],
    }
    print(json.dumps(summary, indent=2))


if __name__ == "__main__":
    main()
