#!/usr/bin/env python3
"""Volume V1 transfer / V2 deposit / V3 withdraw — nhịp gần theo giây trong 1 lần cron."""
from __future__ import annotations

import random
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from common import (  # noqa: E402
    FineractClient,
    account_transfer,
    cfg_float,
    cfg_int,
    client_label,
    clients_with_savings,
    ensure_business_date,
    format_vnd,
    load_env,
    load_state,
    new_correlation_id,
    savings_deposit,
    savings_withdraw,
    setup_warnings,
    today_str,
)


def _log_line(
    *,
    ok: bool,
    kind: str,
    amount: float | int,
    corr: str,
    r: dict,
    detail: str,
) -> None:
    status = "ok" if ok else "FAIL"
    ft = r.get("ft") or "-"
    rid = r.get("resource_id")
    tid = r.get("trace_id") or "-"
    rid_s = f"id={rid}" if rid is not None else "id=-"
    base = (
        f"[volume] {status} {kind} FT={ft} {rid_s} amount={format_vnd(amount)} "
        f"| {detail} | date={today_str()} | corr={corr} trace={tid}"
    )
    if ok:
        print(base)
    else:
        err = r.get("detail") or ""
        print(f"{base} — {err}")


def main() -> int:
    load_env()
    setup_warnings()
    api = FineractClient()
    try:
        ensure_business_date(api)
    except RuntimeError as e:
        print(str(e))
        return 1
    state = load_state()
    payment_type_id = int(state.get("payment_type_id") or 1)
    pool = clients_with_savings()
    if len(pool) < 2:
        print("[volume] need >=2 clients with savings — chạy job_seed trước")
        return 1

    rounds = cfg_int("VOLUME_ROUNDS", 40)
    sleep_sec = cfg_float("VOLUME_SLEEP_SEC", 1.0)
    tmin, tmax = cfg_int("TRANSFER_MIN", 10_000), cfg_int("TRANSFER_MAX", 200_000)
    dmin, dmax = cfg_int("DEPOSIT_MIN", 5_000), cfg_int("DEPOSIT_MAX", 100_000)
    wmin, wmax = cfg_int("WITHDRAW_MIN", 5_000), cfg_int("WITHDRAW_MAX", 80_000)

    ok = {"txn.transfer": 0, "txn.deposit": 0, "txn.withdraw": 0}
    fail = 0

    for i in range(rounds):
        corr = new_correlation_id()
        kind = random.choices(
            ["txn.transfer", "txn.deposit", "txn.withdraw"],
            weights=[50, 30, 20],
            k=1,
        )[0]
        if kind == "txn.transfer":
            a, b = random.sample(pool, 2)
            amount = random.randint(tmin, tmax)
            r = account_transfer(api, a, b, amount, correlation_id=corr)
            detail = f"{client_label(a)} → {client_label(b)}"
        elif kind == "txn.deposit":
            c = random.choice(pool)
            amount = random.randint(dmin, dmax)
            r = savings_deposit(api, c["savings_id"], amount, payment_type_id, correlation_id=corr)
            detail = f"DEPOSIT → {client_label(c)}"
        else:
            c = random.choice(pool)
            amount = random.randint(wmin, wmax)
            r = savings_withdraw(api, c["savings_id"], amount, payment_type_id, correlation_id=corr)
            detail = f"WITHDRAW ← {client_label(c)}"

        if r.get("ok"):
            ok[kind] += 1
            _log_line(ok=True, kind=kind, amount=amount, corr=corr, r=r, detail=detail)
        else:
            fail += 1
            _log_line(ok=False, kind=kind, amount=amount, corr=corr, r=r, detail=detail)

        if sleep_sec > 0 and i + 1 < rounds:
            time.sleep(sleep_sec)

    print(f"[volume] summary ok={ok} fail={fail}")
    return 0 if fail < rounds else 1


if __name__ == "__main__":
    raise SystemExit(main())
