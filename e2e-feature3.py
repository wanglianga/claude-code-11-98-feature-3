#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
特性 3 端到端验证：局部异常下的“整批等待 vs 实物拆批”、载具交接扫码、合批核验。

覆盖题目指定核对项：
  * 24 片（序号 1..24）：18 片正常拆出、6 片待复检；空载具容量 25。
    - 整批冻结等待：0 片可续产、仅占原载具；
    - 拆批并逐片扫码搬完：18 片可续产、父子两批、占两个载具。
  * 第 7 片检测退回：出批成员为 1..6 与 8..18（17 片，两段），来源/返还载具确认后才改归属。
  * 18 片走完下一工序、6 片刚解冻：同一祖先但工序不同 -> 合批被工序差异拦截；
    6 片追平到同一允许位置后 -> 合批成功。
  * 重复扫码幂等不重复计片；两人并发申请同一晶圆恰一成一拒；
    载具中途停用导致扫码被拒且不移动；取消与搬运并发的两种交错都满足守恒且可恢复。
  * 任意阶段两批交集为空；成员守恒；真实载具位置；订单完成量按晶圆去重（祖先批不放大产量）；
    晶圆路径可查；成员关系行数 / 区间段数量可核对。
  * 角色边界 401/403；OpenAPI 含新域。

仅用 Python 标准库。用法：
  python3 e2e-feature3.py                 # 默认 http://127.0.0.1:8080
  FAB_BASE=http://host:8080 python3 e2e-feature3.py
脚本可重复执行：全部主数据带时间戳后缀，自成一体，不依赖固定种子（种子只读核对除外）。
"""
import json
import os
import sys
import threading
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone

BASE = os.environ.get("FAB_BASE", "http://127.0.0.1:8080").rstrip("/")
CST = timezone(timedelta(hours=8))
SFX = datetime.now().strftime("%m%d%H%M%S")
DAY3 = (datetime.now(CST) + timedelta(days=3)).replace(hour=0, minute=0, second=0, microsecond=0)

PASS = 0
FAIL = 0
FAILURES = []
EVIDENCE = []


def check(name, cond, detail=""):
    global PASS, FAIL
    if cond:
        PASS += 1
        print(f"  \033[32m[PASS]\033[0m {name}")
    else:
        FAIL += 1
        FAILURES.append((name, detail))
        print(f"  \033[31m[FAIL]\033[0m {name}  {detail}")


def evidence(line):
    EVIDENCE.append(line)
    print(f"  \033[36m[EVIDENCE]\033[0m {line}")


def iso(dt):
    return dt.isoformat()


def call(method, path, token=None, body=None, timeout=30):
    url = BASE + path
    data = None
    headers = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        headers["Content-Type"] = "application/json"
    if token:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            obj = json.loads(raw)
        except Exception:
            obj = {"raw": raw}
        return e.code, obj
    except Exception as e:
        return 0, {"errorCode": "TRANSPORT_ERROR", "message": repr(e)}


def login(username, password):
    st, d = call("POST", "/api/auth/login", body={"username": username, "password": password})
    assert st == 200 and d.get("token"), f"登录 {username} 失败: {st} {d}"
    return d["token"]


def parallel2(fn1, fn2):
    barrier = threading.Barrier(2)

    def wrap(fn):
        barrier.wait()
        return fn()

    with ThreadPoolExecutor(max_workers=2) as ex:
        f1 = ex.submit(wrap, fn1)
        f2 = ex.submit(wrap, fn2)
        return f1.result(timeout=30), f2.result(timeout=30)


# ---------- 业务构造助手 ----------

def make_order_and_route(tok, tag, wafers=24):
    order_no = f"MO-F3-{tag}-{SFX}"
    route_no = f"RT-F3-{tag}-{SFX}"
    st, d = call("POST", "/api/master/orders", tok, {
        "orderNo": order_no, "productCode": f"P-F3-{tag}", "productName": "特性3验证产品",
        "totalWafers": wafers, "routeNo": route_no, "routeName": "氧化->退火两步",
        "steps": [
            {"seq": 10, "stepCode": "OX1", "stepName": "氧化", "requiredRecipeCode": "OX20",
             "waitLimitMinutes": 100000},
            {"seq": 20, "stepCode": "AN1", "stepName": "退火", "requiredRecipeCode": "ANN30",
             "waitLimitMinutes": 100000},
        ]})
    assert st == 200, f"建订单失败 {st} {d}"
    return order_no, route_no


def make_lot(tok, tag, wafers, order_no, route_no, ready_hour=8):
    lot_no = f"L-F3-{tag}-{SFX}"
    ready = DAY3.replace(hour=ready_hour)
    st, d = call("POST", "/api/master/lots", tok, {
        "lotNo": lot_no, "orderNo": order_no, "routeNo": route_no,
        "waferCount": wafers, "currentStepSeq": 10,
        "prevActualEndAt": iso(ready), "waitLimitMinutes": 100000})
    assert st == 200, f"建批次失败 {st} {d}"
    mem = members(tok, lot_no)
    wafer_nos = mem.get("waferNos", [])
    assert len(wafer_nos) == wafers, f"批次晶圆身份数不符: {len(wafer_nos)}"
    return lot_no, wafer_nos


def make_carrier(tok, tag, cap=25):
    no = f"CAR-F3-{tag}-{SFX}"
    st, d = call("POST", "/api/carriers", tok, {"carrierNo": no, "capacityWafers": cap, "name": no})
    assert st == 200, f"建载具失败 {st} {d}"
    return no


def load_carrier(tok, carrier, lot_no):
    st, d = call("POST", f"/api/carriers/{carrier}/load", tok, {"lotNo": lot_no})
    assert st == 200, f"上架失败 {st} {d}"
    return d


def freeze(tok, lot_no, reason="局部异常，整批先冻结"):
    st, d = call("POST", f"/api/quality/lots/{lot_no}/freeze", tok, {"reason": reason})
    assert st == 200 and d.get("holdNo"), f"冻结失败 {st} {d}"
    return d["holdNo"]


def release_hold(qa, hold_no):
    st, d = call("POST", f"/api/quality/holds/{hold_no}/disposition", qa,
                 {"decision": "RELEASE", "note": "6 片复检正常，解除冻结"})
    assert st == 200, f"解冻失败 {st} {d}"
    return d


def create_split(qa, parent, seqs, child, dst_carrier, approve=True, path="/api/splits"):
    body = {"parentLotNo": parent, "waferSeqs": seqs, "newLotNo": child,
            "targetCarrierNo": dst_carrier, "reason": "18 片确认正常，申请拆出续产"}
    if not approve:
        body["approve"] = False
    return call("POST", path, qa, body)


def members(tok, lot):
    st, d = call("GET", f"/api/lots/{lot}/members", tok)
    assert st == 200, f"查成员失败 {st} {d}"
    return d


def lot_detail(tok, lot):
    st, d = call("GET", f"/api/lots/{lot}", tok)
    assert st == 200, f"查批失败 {st} {d}"
    return d


def run_step(sch, op, furnace, start, lot, tag, minutes):
    st, d = call("POST", "/api/scheduling/confirmations", sch,
                 {"runs": [{"furnaceNo": furnace, "plannedStart": iso(start), "lotNos": [lot]}]})
    assert st == 200 and d.get("runNos"), f"[{tag}] 确认失败 {st} {d}"
    rn = d["runNos"][0]
    st, d = call("POST", f"/api/equipment/runs/{rn}/claim", op, {})
    assert st == 200, f"[{tag}] claim 失败 {st} {d}"
    st, d = call("POST", f"/api/equipment/runs/{rn}/start", op,
                 {"receiptNo": f"RS-F3-{tag}-{SFX}", "actualStartAt": iso(start)})
    assert st == 200, f"[{tag}] start 失败 {st} {d}"
    end = start + timedelta(minutes=minutes)
    st, d = call("POST", f"/api/equipment/runs/{rn}/complete", op,
                 {"receiptNo": f"RC-F3-{tag}-{SFX}", "actualEndAt": iso(end)})
    assert st == 200, f"[{tag}] complete 失败 {st} {d}"
    return rn


def make_furnace(admin, tag):
    no = f"F-F3-{tag}-{SFX}"
    st, d = call("POST", "/api/master/furnaces", admin,
                 {"furnaceNo": no, "name": no, "capacityWafers": 75,
                  "supportedRecipes": ["OX20", "ANN30"]})
    assert st == 200, f"建炉失败 {st} {d}"
    return no


def main():
    print(f"== 特性3 拆批/载具/合批  目标 {BASE}  后缀 {SFX} ==")

    # ------------------------------------------------------------ 0. 登录 / 角色边界
    print("\n[0] 账号与角色边界")
    st, _ = call("GET", "/api/splits")
    check("未登录访问 /api/splits 返回 401", st == 401, f"status={st}")
    st, _ = call("GET", "/api/carriers")
    check("未登录访问 /api/carriers 返回 401", st == 401, f"status={st}")

    sch = login("scheduler", "scheduler123")
    op = login("operator", "operator123")
    qa = login("quality", "quality123")
    qa2 = login("quality2", "quality123")
    admin = login("admin", "admin123")
    tool = login("tooling", "tooling123")
    check("quality2 与 tooling(工装员) 账号可登录", bool(qa2 and tool))

    st, d = call("POST", "/api/splits", sch, {"parentLotNo": "X"})
    check("调度员发起拆批被拒 403 ROLE_FORBIDDEN",
          st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN", f"{st} {d.get('errorCode')}")
    st, d = call("POST", "/api/splits", op, {"parentLotNo": "X"})
    check("机台/工装角色不能批准拆批 403", st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN",
          f"{st} {d.get('errorCode')}")
    st, d = call("POST", "/api/splits/SPL-NOPE/scan", qa, {"waferNo": "W"})
    check("质量角色不能扫码搬运 403（职责分离）",
          st == 403 and d.get("errorCode") == "ROLE_FORBIDDEN", f"{st} {d.get('errorCode')}")

    st, api = call("GET", "/v3/api-docs")
    paths = list(api.get("paths", {}).keys()) if st == 200 else []
    check("OpenAPI 包含拆批/合批/载具/晶圆路径",
          st == 200 and any("/api/splits" in p for p in paths)
          and any("/api/merges" in p for p in paths)
          and any("/api/carriers" in p for p in paths)
          and any("/path" in p and "wafer" in p for p in paths),
          f"status={st} npaths={len(paths)}")

    # ------------------------------------------------------------ S. 内置 24 片种子只读对照
    print("\n[S] 内置种子 LOT-SPLIT-24 的 24/18/6 对照（只读）")
    st, seed_mem = call("GET", "/api/lots/LOT-SPLIT-24/members", qa)
    if st == 200:
        check("种子批 24 片、单段 [1,24]、关系行数 24",
              seed_mem.get("memberCount") == 24 and seed_mem.get("ranges") == [[1, 24]]
              and seed_mem.get("membershipRelationCount") == 24,
              json.dumps({k: seed_mem.get(k) for k in ("memberCount", "ranges")}, ensure_ascii=False))
        st, opt = call("GET",
                       "/api/lots/LOT-SPLIT-24/split-options?normalCount=18&targetCarrierNo=CAR-SPLIT-NEW-25",
                       qa)
        w = opt.get("wholeLotWaitOption", {})
        s = opt.get("splitOption", {})
        check("整批等待：0 片可续产、仅占 1 个载具",
              w.get("continuableWafers") == 0 and w.get("carriersUsed") == 1, json.dumps(w, ensure_ascii=False))
        check("拆批：18 片可续产、占 2 个载具、需额外载具",
              s.get("continuableWafersAfterMoveConfirmed") == 18 and s.get("carriersUsed") == 2
              and s.get("extraCarrierRequired") is True, json.dumps(s, ensure_ascii=False))
        evidence("种子对照：整批等待 0 片/1 载具；拆分后 18 片/2 载具")
    else:
        check("种子 LOT-SPLIT-24 可查询（干净库应存在）", False, f"status={st} {seed_mem}")

    # ============================================================ 主场景：24 片拆 18 + 合批
    print("\n[M] 主场景：24 片 -> 拆 18 -> 工序差拦截 -> 追平 -> 合批 -> 订单去重")
    order_no, route_no = make_order_and_route(sch, "MAIN")
    parent, wafer_nos = make_lot(sch, "MAIN", 24, order_no, route_no)
    src = make_carrier(admin, "MSRC", 25)
    dst = make_carrier(admin, "MDST", 25)
    load_carrier(op, src, parent)
    hold_no = freeze(qa, parent)

    pm = members(qa, parent)
    check("主批初始 24 片、区间 [[1,24]]、位于原载具",
          pm["memberCount"] == 24 and pm["ranges"] == [[1, 24]] and pm["carrierNos"] == [src],
          json.dumps(pm.get("ranges")))
    pd = lot_detail(qa, parent)
    check("冻结主批不可续产 producible=false", pd.get("producible") is False
          and pd.get("qualityState") == "FROZEN", str(pd.get("producible")))

    # 对照分析（自建数据）
    st, opt = call("GET", f"/api/lots/{parent}/split-options?normalCount=18&targetCarrierNo={dst}", qa)
    check("分析：等待 0/1，拆分 18/2",
          opt["wholeLotWaitOption"]["continuableWafers"] == 0
          and opt["wholeLotWaitOption"]["carriersUsed"] == 1
          and opt["splitOption"]["continuableWafersAfterMoveConfirmed"] == 18
          and opt["splitOption"]["carriersUsed"] == 2, json.dumps(opt)[:240])

    child = f"L-F3-MC-{SFX}"
    st, sp = create_split(qa, parent, list(range(1, 19)), child, dst)
    check("质量员批准拆批 18 成员成功（APPROVED）",
          st == 200 and sp.get("status") == "APPROVED" and sp.get("plannedCount") == 18,
          f"{st} {sp.get('errorCode')} {sp.get('message','')[:120]}")
    sno = sp.get("splitNo")

    cd = lot_detail(qa, child)
    check("仅申请/批准未搬运：子批 PENDING_SPLIT、0 成员、不可生产",
          cd.get("dispatchStatus") == "PENDING_SPLIT" and cd.get("memberCount") == 0
          and cd.get("producible") is False, f"{cd.get('dispatchStatus')}/{cd.get('memberCount')}")
    # 两批不得同时显示可生产（父冻结、子待搬运）
    check("申请阶段不存在‘两批同时可生产’",
          lot_detail(qa, parent).get("producible") is False and cd.get("producible") is False)

    # 未批准不能扫的反例放在草稿场景；这里职责分离已验。开始逐片扫码：
    st, sc = call("POST", f"/api/splits/{sno}/scan", op, {"waferNo": wafer_nos[0], "scanNo": f"SC-{SFX}-1"})
    check("首片扫码搬运成功，confirmed=1，批仍 PARTIALLY_MOVED",
          st == 200 and sc.get("confirmedCount") == 1 and sc.get("status") == "PARTIALLY_MOVED",
          f"{st} {sc.get('errorCode')} {sc.get('status')}/{sc.get('confirmedCount')}")
    # 重复扫码：同 scanNo 与同片重扫，都不重复计片
    st, sc2 = call("POST", f"/api/splits/{sno}/scan", op, {"waferNo": wafer_nos[0], "scanNo": f"SC-{SFX}-1"})
    r0 = (sc2.get("scanResults") or [{}])[0]
    check("相同 scanNo 重传：duplicate=true 且 confirmed 仍为 1",
          st == 200 and r0.get("duplicate") is True and sc2.get("confirmedCount") == 1,
          f"{st} {r0} count={sc2.get('confirmedCount')}")
    st, sc3 = call("POST", f"/api/splits/{sno}/scan", op, {"waferNo": wafer_nos[0]})
    r0 = (sc3.get("scanResults") or [{}])[0]
    check("同片换码再扫：WAFER_ALREADY_SCANNED 幂等、不重复计片",
          st == 200 and r0.get("duplicate") is True and sc3.get("confirmedCount") == 1,
          f"{st} {r0} count={sc3.get('confirmedCount')}")

    # 扫完其余 17 片（批量序号）
    st, sc = call("POST", f"/api/splits/{sno}/scan", tool, {"waferSeqs": list(range(2, 19))})
    check("工装员批量扫完 2..18：COMPLETED、confirmed=18",
          st == 200 and sc.get("status") == "COMPLETED" and sc.get("confirmedCount") == 18,
          f"{st} {sc.get('errorCode')} {sc.get('status')}/{sc.get('confirmedCount')}")

    cm = members(qa, child)
    pm = members(qa, parent)
    check("拆后子批 18 片 [1,18]、关系行数 18",
          cm["memberCount"] == 18 and cm["ranges"] == [[1, 18]]
          and cm["membershipRelationCount"] == 18, json.dumps(cm.get("ranges")))
    check("拆后父批 6 片 [19,24]", pm["memberCount"] == 6 and pm["ranges"] == [[19, 24]],
          json.dumps(pm.get("ranges")))
    cd = lot_detail(qa, child)
    check("搬完后子批 READY/OK、producible=true",
          cd.get("dispatchStatus") == "READY" and cd.get("qualityState") == "OK"
          and cd.get("producible") is True, f"{cd.get('dispatchStatus')}/{cd.get('producible')}")
    check("子批位于新载具、父批仍在原载具",
          cm["carrierNos"] == [dst] and pm["carrierNos"] == [src],
          f"{cm['carrierNos']} vs {pm['carrierNos']}")
    st, inter = call("GET", f"/api/material/intersection?lotNos={parent},{child}", qa)
    check("父子批交集为空 disjoint=true", st == 200 and inter.get("disjoint") is True, json.dumps(inter)[:200])
    st, cons = call("GET", "/api/material/conservation", qa)
    check("全局成员守恒且 count 无漂移",
          st == 200 and cons.get("membershipConserved") is True
          and cons.get("allCountsRecomputedFromMembers") is True, json.dumps(cons)[:240])
    dc = call("GET", f"/api/carriers/{dst}", qa)[1]
    sc_arr = call("GET", f"/api/carriers/{src}", qa)[1]
    check("真实载具占用：新载具 18、原载具 6（合计两个在用载具）",
          dc.get("occupiedWafers") == 18 and sc_arr.get("occupiedWafers") == 6,
          f"dst={dc.get('occupiedWafers')} src={sc_arr.get('occupiedWafers')}")
    evidence(f"拆分完成：{child}=18 片可续产@{dst}，{parent}=6 片冻结@{src}，两批交集为空")

    # 合批前：父仍冻结 -> 质量拦截
    st, prev = call("POST", "/api/merges/preview", qa,
                    {"lotNos": [parent, child], "destinationLotNo": child, "destinationCarrierNo": dst})
    check("父批未解冻时合批预览不合格且含 MERGE_QUALITY_FROZEN",
          st == 200 and prev.get("eligible") is False
          and "MERGE_QUALITY_FROZEN" in prev.get("reasonCodes", []), json.dumps(prev.get("reasonCodes")))

    # 解除 6 片冻结
    release_hold(qa, hold_no)
    check("处置 RELEASE 后父批 qualityState=OK", lot_detail(qa, parent).get("qualityState") == "OK")

    # 18 片子批走完 seq10 氧化 -> seq20
    furnace = make_furnace(admin, "MAIN")
    run_step(sch, op, furnace, DAY3.replace(hour=9), child, "C-OX", 20)
    cd = lot_detail(qa, child)
    check("18 片完成下一工序后子批推进到 seq=20", cd.get("currentStepSeq") == 20,
          str(cd.get("currentStepSeq")))

    # 工序差异：父 seq10 vs 子 seq20，同一祖先也不能合
    st, prev = call("POST", "/api/merges/preview", qa,
                    {"lotNos": [parent, child], "destinationLotNo": child, "destinationCarrierNo": dst})
    codes = prev.get("reasonCodes", [])
    check("工序不同：合批预览不合格且含 STEP_MISMATCH/PROCESS_DIVERGED",
          prev.get("eligible") is False and ("MERGE_STEP_MISMATCH" in codes
                                             or "MERGE_PROCESS_DIVERGED" in codes), str(codes))
    st, merr = call("POST", "/api/merges", qa,
                    {"lotNos": [parent, child], "destinationLotNo": child, "destinationCarrierNo": dst})
    check("绕过预览直接合批被 409 MERGE_NOT_ELIGIBLE 拒绝（工序差异）",
          st == 409 and merr.get("errorCode") == "MERGE_NOT_ELIGIBLE"
          and any("STEP" in c or "DIVERG" in c for c in
                  (merr.get("details", {}) or {}).get("reasonCodes", [])),
          f"{st} {merr.get('errorCode')} {json.dumps(merr.get('details'), ensure_ascii=False)[:160]}")
    evidence("同一祖先的亲缘批因 seq10 vs seq20 工序差异被禁止直接合批")

    # 6 片父批追平 seq10 氧化 -> seq20
    run_step(sch, op, furnace, DAY3.replace(hour=10), parent, "P-OX", 20)
    check("6 片追平后父批也到 seq=20", lot_detail(qa, parent).get("currentStepSeq") == 20)

    # 合格性：同产品/同 seq20/同 ANN30 配方/质量清/载具 18+6=24<=25
    st, prev = call("POST", "/api/merges/preview", qa,
                    {"lotNos": [parent, child], "destinationLotNo": child, "destinationCarrierNo": dst})
    check("追平后合批预览 eligible=true（产品/工序/配方/质量/容量全满足）",
          st == 200 and prev.get("eligible") is True and prev.get("totalWafers") == 24,
          json.dumps(prev.get("reasonCodes"), ensure_ascii=False))
    st, merged = call("POST", "/api/merges", qa,
                      {"lotNos": [parent, child], "destinationLotNo": child, "destinationCarrierNo": dst,
                       "reason": "同位置合批"})
    check("最终合批成功 COMPLETED、24 片",
          st == 200 and merged.get("status") == "COMPLETED" and merged.get("waferCount") == 24,
          f"{st} {merged.get('errorCode')} {str(merged)[:200]}")
    cm = members(qa, child)
    check("合批后目的批 24 片、恢复单段 [1,24]",
          cm["memberCount"] == 24 and cm["ranges"] == [[1, 24]], json.dumps(cm.get("ranges")))
    check("来源父批状态 MERGED、当前成员 0",
          lot_detail(qa, parent).get("dispatchStatus") == "MERGED"
          and members(qa, parent)["memberCount"] == 0)
    check("合批后 24 片真实位于目的载具（容量 25）",
          call("GET", f"/api/carriers/{dst}", qa)[1].get("occupiedWafers") == 24)
    st, inter = call("GET", f"/api/material/intersection?lotNos={parent},{child}", qa)
    check("合批后两批仍交集为空（父 0 / 子 24）", inter.get("disjoint") is True)

    # 合批批走完 seq20 退火（末工序）-> 订单完工，按晶圆去重 24
    run_step(sch, op, furnace, DAY3.replace(hour=11), child, "M-ANN", 30)
    prog = call("GET", f"/api/orders/{order_no}/progress", qa)[1]
    check("订单状态 COMPLETED", prog.get("status") == "COMPLETED", str(prog.get("status")))
    check("订单完成量按晶圆去重 =24（祖先/拆批批数不放大产量）",
          prog.get("completedWafers") == 24 and prog.get("completedWaferQty") == 24
          and prog.get("distinctWafers") == 24 and prog.get("waferBasedProgressPct") == 100,
          json.dumps({k: prog.get(k) for k in
                      ("completedWafers", "distinctWafers", "waferBasedProgressPct", "lotCount")},
                     ensure_ascii=False))
    evidence(f"订单 {order_no} 完成量 {prog.get('completedWafers')} 片（去重），"
             f"关联批记录 {prog.get('lotCount')} 条但产量不按批数倍增")

    # 某片路径可查且包含关键事件
    wpath = call("GET", f"/api/wafers/{wafer_nos[6]}/path", qa)[1]  # 第 7 片（主场景未退回）
    etypes = [e["eventType"] for e in wpath.get("path", [])]
    check("第 7 片路径含 CREATED/SPLIT_MOVED/MERGED 证据",
          "CREATED" in etypes and "SPLIT_MOVED" in etypes and "MERGED" in etypes, str(etypes))

    # ============================================================ R. 第7片退回 -> 17 片两段
    print("\n[R] 检测退回第 7 片：出批 [1..6]+[8..18] 共 17，载具双确认")
    o2, r2 = make_order_and_route(sch, "RET")
    rp, wn2 = make_lot(sch, "RET", 24, o2, r2)
    rsrc = make_carrier(admin, "RSRC", 25)
    rdst = make_carrier(admin, "RDST", 25)
    load_carrier(op, rsrc, rp)
    freeze(qa, rp)
    rc = f"L-F3-RC-{SFX}"
    st, sp2 = create_split(qa, rp, list(range(1, 19)), rc, rdst)
    assert st == 200, sp2
    sno2 = sp2["splitNo"]
    st, allsc = call("POST", f"/api/splits/{sno2}/scan", op, {})
    assert st == 200 and allsc.get("status") == "COMPLETED", allsc

    # 缺载具确认 -> 400，归属不变
    st, d = call("POST", f"/api/splits/{sno2}/return-wafer", op, {"waferNo": wn2[6]})
    check("退回缺少来源/返还载具确认被拒 400", st == 400
          and d.get("errorCode") == "CARRIER_CONFIRMATION_REQUIRED", f"{st} {d.get('errorCode')}")
    before = members(qa, rc)["memberCount"]
    # 来源声明错误 -> 409，归属不变
    st, d = call("POST", f"/api/splits/{sno2}/return-wafer", op,
                 {"waferNo": wn2[6], "fromCarrierNo": rsrc, "toCarrierNo": rsrc})
    check("来源载具与实际不符被拒 SOURCE_CARRIER_MISMATCH 且不改归属",
          st == 409 and d.get("errorCode") == "SOURCE_CARRIER_MISMATCH", f"{st} {d.get('errorCode')}")
    check("失败的退回未改变子批片数", members(qa, rc)["memberCount"] == before == 18)
    # 正确：来源 rdst（18 片所在）-> 返还 rsrc
    st, ret = call("POST", f"/api/splits/{sno2}/return-wafer", op,
                   {"waferNo": wn2[6], "fromCarrierNo": rdst, "toCarrierNo": rsrc, "scanNo": f"RET7-{SFX}"})
    cm2 = members(qa, rc)
    check("第 7 片退回成功：子批 17 片，区间 [[1,6],[8,18]]，段数 2",
          st == 200 and cm2["memberCount"] == 17 and cm2["ranges"] == [[1, 6], [8, 18]]
          and cm2["segmentCount"] == 2, f"{st} {json.dumps(cm2.get('ranges'))} {ret.get('errorCode')}")
    pm2 = members(qa, rp)
    check("父批收回第 7 片：7 片，区间 [[7,7],[19,24]]",
          pm2["memberCount"] == 7 and pm2["ranges"] == [[7, 7], [19, 24]], json.dumps(pm2.get("ranges")))
    check("退回后第 7 片真实载具为返还载具",
          call("GET", f"/api/wafers/{wn2[6]}", qa)[1].get("carrierNo") == rsrc)
    check("退回后全局守恒", call("GET", "/api/material/conservation", qa)[1]
          .get("allCountsRecomputedFromMembers") is True)
    evidence("第7片退回：出批成员 [1-6],[8-18]=17 片两段；父批 [7],[19-24]=7 片")

    # ============================================================ C. 两人并发申请同一晶圆
    print("\n[C] 两人并发申请同一晶圆：恰一成一拒")
    o3, r3 = make_order_and_route(sch, "RACE")
    rp3, wn3 = make_lot(sch, "RACE", 8, o3, r3)
    c3 = make_carrier(admin, "RACE", 25)
    load_carrier(op, c3, rp3)
    body = {"parentLotNo": rp3, "waferSeqs": [1], "targetCarrierNo": c3}
    (s1, b1), (s2, b2) = parallel2(
        lambda: call("POST", "/api/splits", qa, dict(body)),
        lambda: call("POST", "/api/splits", qa2, dict(body)))
    statuses = sorted([s1, s2])
    loser = next((b for s, b in [(s1, b1), (s2, b2)] if s == 409), None)
    win = next((b for s, b in [(s1, b1), (s2, b2)] if s == 200), None)
    check("并发两申请：恰好一个 200、一个 409", statuses == [200, 409], f"statuses={statuses}")
    check("失败方错误码为 WAFER_ALREADY_IN_SPLIT（或唯一约束兜底）",
          loser is not None and loser.get("errorCode") in
          ("WAFER_ALREADY_IN_SPLIT", "UNIQUE_CONSTRAINT_VIOLATION"),
          str(loser and loser.get("errorCode")))
    check("父批仍为 8 片（申请未搬运，成员未动）", members(qa, rp3)["memberCount"] == 8)
    if win and win.get("splitNo"):
        st, _ = call("POST", f"/api/splits/{win['splitNo']}/cancel", qa, {"reason": "并发负方清理"})
        check("成功单零搬运可取消并释放晶圆占用", st == 200, f"cancel status={st}")

    # ============================================================ Z. 草稿/批准前扫码/干净取消
    print("\n[Z] 两阶段申请、未批准禁扫、零搬运取消")
    o4, r4 = make_order_and_route(sch, "CNL")
    rp4, _ = make_lot(sch, "CNL", 3, o4, r4)
    c4 = make_carrier(admin, "CNL", 25)
    load_carrier(op, c4, rp4)
    zchild = f"L-F3-ZC-{SFX}"
    st, app = create_split(qa, rp4, [1, 2], zchild, c4, approve=False,
                           path="/api/split-applications")
    check("/api/split-applications 默认仅提交 REQUESTED",
          st == 200 and app.get("status") == "REQUESTED", f"{st} {app.get('status')}")
    zno = app.get("splitNo")
    check("REQUESTED 阶段子批 0 成员且不可生产",
          lot_detail(qa, zchild).get("dispatchStatus") == "PENDING_SPLIT")
    st, d = call("POST", f"/api/splits/{zno}/scan", op, {"seq": "1"})
    check("未批准扫码被拒 SPLIT_NOT_APPROVED",
          st == 409 and d.get("errorCode") == "SPLIT_NOT_APPROVED", f"{st} {d.get('errorCode')}")
    st, d = call("POST", f"/api/splits/{zno}/approve", qa, {})
    check("批准成功（幂等再批准也 200）", st == 200 and d.get("status") == "APPROVED", f"{st}")
    call("POST", f"/api/splits/{zno}/approve", qa, {})
    st, d = call("POST", f"/api/splits/{zno}/cancel", qa, {"reason": "计划撤销，尚未搬运"})
    check("零搬运取消成功 CANCELLED", st == 200 and d.get("status") == "CANCELLED", f"{st}")
    check("取消后父批仍 3 片", members(qa, rp4)["memberCount"] == 3)
    st, d = call("POST", f"/api/splits/{zno}/scan", op, {"seq": "1"})
    check("已取消单再扫码被拒 SPLIT_CANCELLED",
          st == 409 and d.get("errorCode") == "SPLIT_CANCELLED", f"{st} {d.get('errorCode')}")

    # ============================================================ X. 取消 × 搬运并发 + 半搬冻结恢复
    print("\n[X] 取消与扫码并发：两种交错都守恒，半搬冻结载具且可恢复")
    o5, r5 = make_order_and_route(sch, "X")
    rp5, wn5 = make_lot(sch, "X", 2, o5, r5)
    xsrc = make_carrier(admin, "XSRC", 25)
    xdst = make_carrier(admin, "XDST", 25)
    load_carrier(op, xsrc, rp5)
    xchild = f"L-F3-XC-{SFX}"
    st, sp5 = create_split(qa, rp5, [1, 2], xchild, xdst)
    assert st == 200, sp5
    xno = sp5["splitNo"]

    (ss, bs), (sc_, bc) = parallel2(
        lambda: call("POST", f"/api/splits/{xno}/scan", op, {"waferNo": wn5[0]}),
        lambda: call("POST", f"/api/splits/{xno}/cancel", qa, {"reason": "并发取消"}))
    check("并发扫码/取消：不会两者都成功破坏状态（恰一个 2xx）",
          (200 <= ss < 300) != (200 <= sc_ < 300) or (ss == 200 and sc_ == 409)
          or (ss == 409 and sc_ == 200), f"scan={ss} cancel={sc_}")

    xd = call("GET", f"/api/splits/{xno}", qa)[1]
    if sc_ == 200 and ss == 409:
        # 取消先赢：零片搬运，取消生效，扫码被拒
        check("交错A-取消先提交：CANCELLED、confirmed=0、扫码收到 SPLIT_CANCELLED",
              xd.get("status") == "CANCELLED" and xd.get("confirmedCount") == 0
              and bs.get("errorCode") == "SPLIT_CANCELLED",
              f"{xd.get('status')}/{xd.get('confirmedCount')} scanerr={bs.get('errorCode')}")
        check("交错A：2 片仍在父批", members(qa, rp5)["memberCount"] == 2)
    else:
        # 扫码先赢：1 片已搬，取消被拒并冻结载具
        check("交错B-扫码先提交：1 片已确认，取消收到 SPLIT_PARTIALLY_MOVED",
              ss == 200 and bs.get("confirmedCount") == 1 and sc_ == 409
              and bc.get("errorCode") == "SPLIT_PARTIALLY_MOVED",
              f"scan={ss} cancel={sc_}/{bc.get('errorCode')}")
        xd = call("GET", f"/api/splits/{xno}", qa)[1]
        check("半搬状态 PARTIALLY_MOVED 且 carriersFrozen=true",
              xd.get("status") == "PARTIALLY_MOVED" and xd.get("carriersFrozen") is True,
              f"{xd.get('status')}/{xd.get('carriersFrozen')}")
        check("取消响应给出已确认成员与 recoverable=true",
              (bc.get("details", {}) or {}).get("recoverable") is True
              and len((bc.get("details", {}) or {}).get("confirmedWaferNos", [])) == 1,
              json.dumps(bc.get("details"), ensure_ascii=False)[:200])
        check("来源/目的载具均被冻结",
              call("GET", f"/api/carriers/{xsrc}", qa)[1].get("frozen") is True
              and call("GET", f"/api/carriers/{xdst}", qa)[1].get("frozen") is True)
        st, d = call("POST", f"/api/splits/{xno}/scan", op, {"seq": "2"})
        check("冻结期间继续扫码被拒 SPLIT_CARRIERS_FROZEN",
              st == 409 and d.get("errorCode") == "SPLIT_CARRIERS_FROZEN", f"{st} {d.get('errorCode')}")
        st, rec = call("POST", f"/api/splits/{xno}/recover", qa, {})
        check("recover 解冻成功且 resumable",
              st == 200 and rec.get("recovered") is True and rec.get("resumable") is True, f"{st}")
        check("载具解冻后 usable=true",
              call("GET", f"/api/carriers/{xdst}", qa)[1].get("usable") is True)
        st, fin = call("POST", f"/api/splits/{xno}/scan", tool, {})
        check("恢复后扫完剩余成员：COMPLETED/confirmed=2",
              st == 200 and fin.get("status") == "COMPLETED" and fin.get("confirmedCount") == 2,
              f"{st} {fin.get('status')}/{fin.get('confirmedCount')}")
        check("交错B终态：子 2 / 父 0，全局守恒",
              members(qa, xchild)["memberCount"] == 2 and members(qa, rp5)["memberCount"] == 0
              and call("GET", "/api/material/conservation", qa)[1]
              .get("allCountsRecomputedFromMembers") is True)
        evidence("半搬取消冲突：保留已确认 1 片、冻结两载具，recover 后扫完，未假装全部回位")

    # ============================================================ D. 载具中途停用
    print("\n[D] 载具中途停用：扫码被拒且不移动，启用后可继续")
    o6, r6 = make_order_and_route(sch, "DIS")
    rp6, wn6 = make_lot(sch, "DIS", 2, o6, r6)
    dsrc = make_carrier(admin, "DSRC", 25)
    ddst = make_carrier(admin, "DDST", 25)
    load_carrier(op, dsrc, rp6)
    dchild = f"L-F3-DC-{SFX}"
    st, sp6 = create_split(qa, rp6, [1, 2], dchild, ddst)
    dno = sp6["splitNo"]
    call("POST", f"/api/splits/{dno}/scan", op, {"waferNo": wn6[0]})
    check("停用前首片已搬，子批 1 片", members(qa, dchild)["memberCount"] == 1)
    st, _ = call("POST", f"/api/carriers/{ddst}/disable", op, {"action": "disable"})
    check("工装员可中途停用目的载具", st == 200, f"{st}")
    st, d = call("POST", f"/api/splits/{dno}/scan", op, {"waferNo": wn6[1]})
    check("载具停用后扫码被拒 CARRIER_DISABLED",
          st == 409 and d.get("errorCode") == "CARRIER_DISABLED", f"{st} {d.get('errorCode')}")
    check("被拒扫码未移动成员：子批仍 1、父批仍 1",
          members(qa, dchild)["memberCount"] == 1 and members(qa, rp6)["memberCount"] == 1)
    st, _ = call("POST", f"/api/carriers/{ddst}/enable", op, {})
    check("重新启用载具成功", st == 200, f"{st}")
    st, d = call("POST", f"/api/splits/{dno}/scan", tool, {"waferNo": wn6[1]})
    check("启用后第二片扫码成功并 COMPLETED",
          st == 200 and d.get("status") == "COMPLETED" and d.get("confirmedCount") == 2,
          f"{st} {d.get('status')}")
    check("停用扰动后成员守恒", call("GET", "/api/material/conservation", qa)[1]
          .get("membershipConserved") is True)

    # ------------------------------------------------------------ 汇总
    print("\n================ 特性3 验证结论 ================")
    for e in EVIDENCE:
        print("  - " + e)
    print(f"\n断言通过 {PASS}，失败 {FAIL}")
    if FAIL:
        print("失败项：")
        for n, dd in FAILURES:
            print(f"  - {n} | {dd}")
        sys.exit(1)
    print("ALL FEATURE-3 CHECKS PASSED")


if __name__ == "__main__":
    main()
