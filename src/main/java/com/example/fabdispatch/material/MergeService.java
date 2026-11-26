package com.example.fabdispatch.material;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.domain.Lot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 合批办理。合格性（全部满足才可合）：
 * 所有成员无质量冻结；产品相同；当前/下一工序相同；该工序允许配方一致；
 * 各批均为可合状态（READY 且无在炉绑定）；目的载具启用且容量足够。
 * 已经走到不同工序的亲缘批（即使同一祖先）也会被工序差异拦下。
 */
@Service
public class MergeService {

    private final MasterDataDao dao;
    private final WaferLedger ledger;
    private final MaterialService material;
    private final Ids ids;

    public MergeService(MasterDataDao dao, WaferLedger ledger, MaterialService material, Ids ids) {
        this.dao = dao;
        this.ledger = ledger;
        this.material = material;
        this.ids = ids;
    }

    private record Plan(
            List<String> lotNos,
            List<Lot> lots,
            List<String> reasonCodes,
            int totalWafers,
            String productCode,
            Integer stepSeq,
            String recipeCode,
            String destLotNo,
            boolean destIsNew,
            String carrierNo,
            Map<String, Object> checks) {
        boolean eligible() {
            return reasonCodes.isEmpty();
        }
    }

    // ============================================================ 合格性预览

    @Transactional(readOnly = true)
    public Map<String, Object> preview(Map<String, Object> body) {
        List<String> lotNos = readLotNos(body);
        String destLotNo = Bodies.str(body, "destinationLotNo", "destLotNo", "targetLotNo",
                "newLotNo", "mergedLotNo");
        String carrierNo = Bodies.str(body, "destinationCarrierNo", "targetCarrierNo",
                "toCarrierNo", "carrierNo");
        Plan plan = evaluate(lotNos, destLotNo, carrierNo);
        return toPreviewMap(plan);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> eligibilityQuery(List<String> lotNos, String carrierNo) {
        return toPreviewMap(evaluate(lotNos, null, carrierNo));
    }

    private Map<String, Object> toPreviewMap(Plan p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eligible", p.eligible());
        m.put("canMerge", p.eligible());
        m.put("reasonCodes", p.reasonCodes());
        m.put("reasons", p.reasonCodes());
        m.put("lotNos", p.lotNos());
        m.put("totalWafers", p.totalWafers());
        m.put("waferCount", p.totalWafers());
        m.put("productCode", p.productCode());
        m.put("currentStepSeq", p.stepSeq());
        m.put("requiredRecipeCode", p.recipeCode());
        m.put("destinationLotNo", p.destLotNo());
        m.put("destinationCarrierNo", p.carrierNo());
        m.put("checks", p.checks());
        return m;
    }

    private List<String> readLotNos(Map<String, Object> body) {
        List<String> nos = new ArrayList<>();
        if (body != null) {
            nos.addAll(Bodies.tokens(body, "lotNos", "sourceLotNos", "lots", "parentLotNos",
                    "sourceLots", "lotNumbers", "mergeLotNos", "lotList", "mergeLots"));
            String one = Bodies.str(body, "lotNo", "sourceLotNo", "lotNumbersCsv");
            if (one != null) {
                for (String s : one.split(",")) {
                    if (!s.isBlank()) {
                        nos.add(s.trim());
                    }
                }
            }
        }
        return nos.stream().distinct().toList();
    }

    private Plan evaluate(List<String> lotNos, String destLotNo, String carrierNo) {
        List<String> reasons = new ArrayList<>();
        Map<String, Object> checks = new LinkedHashMap<>();
        if (lotNos == null || lotNos.size() < 2) {
            reasons.add("MERGE_NEED_AT_LEAST_TWO");
        }

        List<Lot> lots = new ArrayList<>();
        for (String no : lotNos == null ? List.<String>of() : lotNos) {
            lots.add(dao.findLot(no).orElse(null));
        }
        if (lots.contains(null)) {
            List<String> missing = new ArrayList<>();
            for (int i = 0; i < lotNos.size(); i++) {
                if (lots.get(i) == null) {
                    missing.add(lotNos.get(i));
                    reasons.add("MERGE_LOT_NOT_FOUND");
                }
            }
            checks.put("missingLots", missing);
        }
        lots = lots.stream().filter(java.util.Objects::nonNull).toList();

        int total = 0;
        String product = null;
        Integer stepSeq = null;
        String recipe = null;
        boolean qualityOk = true;
        boolean statusOk = true;
        boolean productOk = true;
        boolean stepOk = true;
        boolean recipeOk = true;
        List<Map<String, Object>> lotChecks = new ArrayList<>();

        for (Lot lot : lots) {
            int mc = ledger.countMembers(lot.id());
            total += mc;
            Map<String, Object> lc = new LinkedHashMap<>();
            lc.put("lotNo", lot.lotNo());
            lc.put("memberCount", mc);
            lc.put("dispatchStatus", lot.dispatchStatus());
            lc.put("qualityState", lot.qualityState());
            lc.put("currentStepSeq", lot.currentStepSeq());

            // 状态 / 在炉绑定
            boolean lotStatusOk = "READY".equals(lot.dispatchStatus());
            Long binding = dao.jdbc().queryForObject(
                    "SELECT count(*) FROM furnace_run_lot WHERE lot_id=? AND binding_active=TRUE",
                    Long.class, lot.id());
            boolean activeBinding = binding != null && binding > 0;
            if (!lotStatusOk || activeBinding
                    || List.of("MERGED", "COMPLETED", "SCRAPPED").contains(lot.dispatchStatus())) {
                statusOk = false;
                reasons.add("MERGE_LOT_NOT_READY");
                lc.put("statusBlocker", activeBinding ? "LOT_ACTIVE_FURNACE_BINDING" : lot.dispatchStatus());
            }

            // 质量：批冻结 / OPEN 质量单 / 片级冻结
            Long openHolds = dao.jdbc().queryForObject(
                    "SELECT count(*) FROM quality_hold WHERE lot_id=? AND status='OPEN'",
                    Long.class, lot.id());
            Long frozenWafers = dao.jdbc().queryForObject(
                    "SELECT count(*) FROM lot_member lm JOIN wafer w ON w.id=lm.wafer_id " +
                            "WHERE lm.lot_id=? AND (w.quality_state='FROZEN' OR w.status='FROZEN')",
                    Long.class, lot.id());
            boolean qok = !"FROZEN".equals(lot.qualityState())
                    && (openHolds == null || openHolds == 0)
                    && (frozenWafers == null || frozenWafers == 0);
            if (!qok) {
                qualityOk = false;
                reasons.add("MERGE_QUALITY_FROZEN");
            }
            lc.put("openHolds", openHolds);
            lc.put("frozenWafers", frozenWafers);
            lc.put("qualityClear", qok);

            // 产品
            Map<String, Object> oi = dao.lotOrderInfo(lot.id());
            String pc = oi == null || oi.isEmpty() ? null : (String) oi.get("productCode");
            lc.put("productCode", pc);
            if (pc != null) {
                if (product == null) {
                    product = pc;
                } else if (!product.equals(pc)) {
                    productOk = false;
                    reasons.add("MERGE_PRODUCT_MISMATCH");
                }
            }

            // 工序
            int seq = lot.currentStepSeq();
            if (stepSeq == null) {
                stepSeq = seq;
            } else if (stepSeq != seq) {
                stepOk = false;
                reasons.add("MERGE_STEP_MISMATCH");
                reasons.add("MERGE_PROCESS_DIVERGED");
            }

            // 当前工序允许配方
            String rc = null;
            if (lot.routeId() != null) {
                var st = dao.findStep(lot.routeId(), seq).orElse(null);
                if (st != null) {
                    rc = st.requiredRecipeCode();
                }
            }
            lc.put("requiredRecipeCode", rc);
            if (rc != null) {
                if (recipe == null) {
                    recipe = rc;
                } else if (!recipe.equals(rc)) {
                    recipeOk = false;
                    reasons.add("MERGE_RECIPE_MISMATCH");
                    reasons.add("MERGE_ALLOWED_RECIPE_MISMATCH");
                }
            }
            lotChecks.add(lc);
        }

        // 目的批解析（仅信息，不写库）
        String resolvedDest = destLotNo;
        boolean destNew = false;
        if (lots.size() >= 2) {
            if (destLotNo == null || destLotNo.isBlank()) {
                Lot survivor = lots.stream()
                        .max((a, b) -> Integer.compare(ledger.countMembers(a.id()), ledger.countMembers(b.id())))
                        .orElse(lots.get(0));
                resolvedDest = survivor.lotNo();
            } else if (dao.findLot(destLotNo).isEmpty()) {
                destNew = true;
            }
        }

        // 载具容量
        boolean carrierOk = true;
        Integer capacity = null;
        Integer projectedOccupancy = null;
        if (carrierNo != null && !carrierNo.isBlank()) {
            List<Map<String, Object>> cr = dao.jdbc().queryForList(
                    "SELECT * FROM carrier WHERE carrier_no=?", carrierNo);
            if (cr.isEmpty()) {
                carrierOk = false;
                reasons.add("CARRIER_NOT_FOUND");
            } else {
                Map<String, Object> c = cr.get(0);
                capacity = ((Number) c.get("capacity_wafers")).intValue();
                boolean enabled = Boolean.TRUE.equals(c.get("enabled"));
                boolean frozen = Boolean.TRUE.equals(c.get("frozen"));
                if (!enabled || frozen || !"ENABLED".equals(c.get("status"))) {
                    carrierOk = false;
                    reasons.add("MERGE_CARRIER_UNAVAILABLE");
                }
                long carrierId = ((Number) c.get("id")).longValue();
                int occ = material.occupancy(carrierId);
                // 合批晶圆中已经在该载具的片数（避免重复计算）
                int already = 0;
                for (Lot l : lots) {
                    Integer x = dao.jdbc().queryForObject(
                            "SELECT count(*) FROM lot_member lm JOIN wafer w ON w.id=lm.wafer_id " +
                                    "WHERE lm.lot_id=? AND w.current_carrier_id=?",
                            Integer.class, l.id(), carrierId);
                    already += x == null ? 0 : x;
                }
                projectedOccupancy = occ - already + total;
                if (projectedOccupancy > capacity) {
                    carrierOk = false;
                    reasons.add("MERGE_CARRIER_CAPACITY_EXCEEDED");
                    reasons.add("DEST_CARRIER_CAPACITY_EXCEEDED");
                }
            }
        } else {
            reasons.add("DEST_CARRIER_REQUIRED");
        }

        checks.put("lots", lotChecks);
        checks.put("allQualityClear", qualityOk);
        checks.put("allStatusReady", statusOk);
        checks.put("sameProduct", productOk);
        checks.put("sameStep", stepOk);
        checks.put("sameAllowedRecipe", recipeOk);
        checks.put("carrierCapacityEnough", carrierOk);
        checks.put("carrierCapacity", capacity);
        checks.put("projectedCarrierOccupancy", projectedOccupancy);
        // 去重原因码，保持稳定顺序
        List<String> dedup = reasons.stream().distinct().toList();
        return new Plan(lotNos == null ? List.of() : lotNos.stream().distinct().toList(), lots,
                dedup, total, product, stepSeq, recipe, resolvedDest, destNew, carrierNo, checks);
    }

    // ============================================================ 创建并执行 / 两阶段确认

    @Transactional
    public Map<String, Object> create(Map<String, Object> body, Actor actor) {
        List<String> lotNos = readLotNos(body);
        String destLotNo = Bodies.str(body, "destinationLotNo", "destLotNo", "targetLotNo",
                "newLotNo", "mergedLotNo");
        String carrierNo = Bodies.str(body, "destinationCarrierNo", "targetCarrierNo",
                "toCarrierNo", "carrierNo");
        boolean previewOnly = Boolean.TRUE.equals(Bodies.bool(body, "preview", "dryRun", "checkOnly"));
        if (previewOnly) {
            return preview(body);
        }
        boolean pending = Boolean.TRUE.equals(Bodies.bool(body, "pending", "draft", "createOnly"));
        Boolean ex = Bodies.bool(body, "execute", "confirm", "autoConfirm", "approve");
        boolean execute = !pending && (ex == null || ex);

        Plan plan = evaluate(lotNos, destLotNo, carrierNo);
        String mergeNo = ids.next("MRG");
        Long destIdForRecord = null;
        if (plan.destLotNo() != null && dao.findLot(plan.destLotNo()).isPresent()) {
            destIdForRecord = dao.findLot(plan.destLotNo()).get().id();
        }
        Long carrierId = null;
        if (carrierNo != null && dao.jdbc().queryForList(
                "SELECT 1 FROM carrier WHERE carrier_no=?", carrierNo).size() == 1) {
            carrierId = ((Number) material.requireCarrierRow(carrierNo).get("id")).longValue();
        }
        Long mergeId = dao.jdbc().queryForObject(
                "INSERT INTO merge_record(merge_no, destination_lot_id, destination_lot_no, " +
                        "destination_carrier_id, source_lot_nos, status, wafer_count, eligibility_ok, " +
                        "eligibility_json, reason, created_by) VALUES (?,?,?,?,?, 'PENDING', ?, ?, ?, ?, ?) " +
                        "RETURNING id",
                Long.class, mergeNo, destIdForRecord, plan.destLotNo(), carrierId,
                String.join(",", plan.lotNos()), plan.totalWafers(), plan.eligible(),
                plan.reasonCodes().toString(), Bodies.str(body, "reason", "note"),
                actor == null ? "SYSTEM" : actor.displayName());
        for (Lot l : plan.lots()) {
            dao.jdbc().update("INSERT INTO merge_item(merge_id, source_lot_id, source_lot_no, wafer_count) " +
                            "VALUES (?,?,?,?)",
                    mergeId, l.id(), l.lotNo(), ledger.countMembers(l.id()));
        }

        if (execute) {
            if (!plan.eligible()) {
                throw ineligible(plan);
            }
            doMerge(mergeId, plan, actor);
        }
        return detail(mergeNo);
    }

    @Transactional
    public Map<String, Object> confirm(String mergeNo, Actor actor) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM merge_record WHERE merge_no=? FOR UPDATE", mergeNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MERGE_NOT_FOUND", "合批单不存在: " + mergeNo);
        }
        Map<String, Object> rec = rows.get(0);
        long mergeId = ((Number) rec.get("id")).longValue();
        if ("COMPLETED".equals(rec.get("status"))) {
            Map<String, Object> d = detail(mergeNo);
            d.put("duplicate", true);
            d.put("alreadyMerged", true);
            return d;
        }
        List<String> lotNos = dao.jdbc().queryForList(
                "SELECT source_lot_no FROM merge_item WHERE merge_id=? ORDER BY id",
                String.class, mergeId);
        String carrierNo = rec.get("destination_carrier_id") == null ? null
                : dao.jdbc().queryForObject("SELECT carrier_no FROM carrier WHERE id=?", String.class,
                        rec.get("destination_carrier_id"));
        String destNo = (String) rec.get("destination_lot_no");
        Plan plan = evaluate(lotNos, destNo, carrierNo);
        if (!plan.eligible()) {
            throw ineligible(plan);
        }
        doMerge(mergeId, plan, actor);
        return detail(mergeNo);
    }

    private ApiException ineligible(Plan p) {
        ApiException e = ApiException.conflict("MERGE_NOT_ELIGIBLE",
                "合批合格性不满足：" + String.join(", ", p.reasonCodes()));
        // details 透出全部原因码与核对项，便于调用方精确处理
        return new ApiException(org.springframework.http.HttpStatus.CONFLICT, "MERGE_NOT_ELIGIBLE",
                "合批合格性不满足：" + String.join(", ", p.reasonCodes()),
                Map.of("reasonCodes", p.reasonCodes(), "reasons", p.reasonCodes(), "checks", p.checks()));
    }

    /** 真正执行：所有成员重挂到目的批、载具改放目的载具、来源批置 MERGED。 */
    private void doMerge(long mergeId, Plan plan, Actor actor) {
        // 锁全部批次行（按 id 排序）与载具行，串行化并发合/拆
        List<Lot> locked = dao.lockLotsByNosOrdered(plan.lotNos());
        if (plan.destLotNo() != null && dao.findLot(plan.destLotNo()).isPresent()
                && !plan.lotNos().contains(plan.destLotNo())) {
            dao.lockLotsByNosOrdered(List.of(plan.destLotNo()));
        }

        Long carrierId = null;
        if (plan.carrierNo() != null) {
            Map<String, Object> carrier = material.lockCarrier(plan.carrierNo());
            material.assertUsable(carrier);
            carrierId = ((Number) carrier.get("id")).longValue();
        }

        // 确定/创建目的批
        long destId;
        String destNo;
        Lot existingDest = plan.destLotNo() == null ? null
                : dao.findLot(plan.destLotNo()).orElse(null);
        if (existingDest != null) {
            destId = existingDest.id();
            destNo = existingDest.lotNo();
        } else {
            // 新建目的批：继承首个来源批的订单/路线/工序位置
            Lot base = locked.get(0);
            destNo = plan.destLotNo() != null ? plan.destLotNo() : ids.next("LOT");
            destId = dao.jdbc().queryForObject(
                    "INSERT INTO lot(lot_no, order_id, route_id, wafer_count, current_step_seq, " +
                            "prev_actual_end_at, wait_limit_minutes, dispatch_status, quality_state) " +
                            "SELECT ?, order_id, route_id, 0, current_step_seq, prev_actual_end_at, " +
                            "wait_limit_minutes, 'READY', 'OK' FROM lot WHERE id=? RETURNING id",
                    Long.class, destNo, base.id());
            var stepRows = dao.jdbc().queryForList(
                    "SELECT step_code, step_name FROM route_step WHERE route_id=? AND seq=?",
                    base.routeId(), base.currentStepSeq());
            if (!stepRows.isEmpty()) {
                dao.jdbc().update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, " +
                                "step_code, step_name, rework, status) VALUES (?,?,1,?,?,?,FALSE,'ENTERED')",
                        ids.next("HIS"), destId, base.currentStepSeq(),
                        stepRows.get(0).get("step_code"), stepRows.get(0).get("step_name"));
            }
        }

        String actorName = actor == null ? "SYSTEM" : actor.displayName();

        // 若目的批是某个已存在的来源 survivor，先记录它“原有”的成员；它们不走重挂，但也要有合批证据。
        java.util.Set<Long> destOriginalWaferIds = new java.util.HashSet<>();
        if (existingDest != null) {
            for (Map<String, Object> w : ledger.memberRows(destId)) {
                destOriginalWaferIds.add(((Number) w.get("waferId")).longValue());
            }
        }

        for (Lot src : locked) {
            if (src.id() == destId) {
                continue;
            }
            List<Map<String, Object>> members = ledger.memberRows(src.id());
            for (Map<String, Object> w : members) {
                long wid = ((Number) w.get("waferId")).longValue();
                String fromCarrier = (String) w.get("carrierNo");
                dao.jdbc().update("UPDATE lot_member SET lot_id=? WHERE wafer_id=?", destId, wid);
                if (carrierId != null) {
                    dao.jdbc().update("UPDATE wafer SET current_carrier_id=? WHERE id=?", carrierId, wid);
                }
                ledger.journey(wid, "MERGED", src.lotNo(), destNo, fromCarrier, plan.carrierNo(),
                        "MERGE", planMergeNo(mergeId), null, actorName,
                        "合批办理：成员由 " + src.lotNo() + " 并入 " + destNo
                                + (plan.carrierNo() != null ? "，载具交接至 " + plan.carrierNo() : ""));
            }
            ledger.recomputeLotCount(src.id());
            dao.jdbc().update("UPDATE lot SET dispatch_status='MERGED', updated_at=now() WHERE id=?", src.id());
        }
        // 目的批原有成员：批不重挂，但同样参与合批，补一条 MERGED 证据，保证每片路径都能查到合批。
        for (Long wid : destOriginalWaferIds) {
            String fromCarrier = dao.jdbc().queryForObject(
                    "SELECT c.carrier_no FROM wafer w LEFT JOIN carrier c ON c.id=w.current_carrier_id " +
                            "WHERE w.id=?", String.class, wid);
            ledger.journey(wid, "MERGED", destNo, destNo, fromCarrier, plan.carrierNo(),
                    "MERGE", planMergeNo(mergeId), null, actorName,
                    "作为目的批 " + destNo + " 的在批成员参与合批"
                            + (plan.carrierNo() != null ? "，载具归位至 " + plan.carrierNo() : ""));
        }
        // 目的批自身成员（若为来源 survivor）也记录一次合批载具归位
        if (carrierId != null) {
            dao.jdbc().update("UPDATE wafer SET current_carrier_id=? WHERE id IN " +
                    "(SELECT wafer_id FROM lot_member WHERE lot_id=?) AND current_carrier_id IS DISTINCT FROM ?",
                    carrierId, destId, carrierId);
        }
        ledger.recomputeLotCount(destId);
        dao.jdbc().update("UPDATE lot SET dispatch_status='READY', quality_state='OK', " +
                "updated_at=now() WHERE id=? AND dispatch_status <> 'COMPLETED'", destId);

        dao.jdbc().update("UPDATE merge_record SET status='COMPLETED', eligibility_ok=TRUE, " +
                "destination_lot_id=?, destination_lot_no=?, confirmed_by=?, confirmed_at=now() WHERE id=?",
                destId, destNo, actorName, mergeId);
    }

    private String planMergeNo(long mergeId) {
        return dao.jdbc().queryForObject("SELECT merge_no FROM merge_record WHERE id=?",
                String.class, mergeId);
    }

    // ============================================================ 查询

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return dao.jdbc().queryForList(
                "SELECT merge_no AS \"mergeNo\", destination_lot_no AS \"destinationLotNo\", " +
                        "destination_carrier_id, source_lot_nos AS \"sourceLotNos\", status, " +
                        "wafer_count AS \"waferCount\", eligibility_ok AS \"eligible\", " +
                        "created_by AS \"createdBy\", created_at AS \"createdAt\", " +
                        "confirmed_by AS \"confirmedBy\", confirmed_at AS \"confirmedAt\" " +
                        "FROM merge_record ORDER BY id DESC LIMIT 200");
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(String mergeNo) {
        var rows = dao.jdbc().queryForList("SELECT * FROM merge_record WHERE merge_no=?", mergeNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("MERGE_NOT_FOUND", "合批单不存在: " + mergeNo);
        }
        var rec = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mergeNo", rec.get("merge_no"));
        m.put("status", rec.get("status"));
        m.put("eligible", rec.get("eligibility_ok"));
        m.put("sourceLotNos", rec.get("source_lot_nos"));
        // 解析成列表，并补充常见命名别名
        Object srcCsv = rec.get("source_lot_nos");
        List<String> srcList = srcCsv == null ? List.of()
                : java.util.Arrays.stream(String.valueOf(srcCsv).split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).toList();
        m.put("lotNos", srcList);
        m.put("sourceLots", srcList);
        m.put("destinationLotNo", rec.get("destination_lot_no"));
        m.put("mergedLotNo", rec.get("destination_lot_no"));
        m.put("targetLotNo", rec.get("destination_lot_no"));
        m.put("lotNo", rec.get("destination_lot_no"));
        Object cid = rec.get("destination_carrier_id");
        m.put("destinationCarrierNo", cid == null ? null
                : dao.jdbc().queryForObject("SELECT carrier_no FROM carrier WHERE id=?", String.class, cid));
        m.put("waferCount", rec.get("wafer_count"));
        m.put("reason", rec.get("reason"));
        m.put("createdBy", rec.get("created_by"));
        m.put("createdAt", rec.get("created_at"));
        m.put("confirmedBy", rec.get("confirmed_by"));
        m.put("confirmedAt", rec.get("confirmed_at"));
        Long destId = rec.get("destination_lot_id") == null ? null
                : ((Number) rec.get("destination_lot_id")).longValue();
        if (destId != null) {
            m.put("destinationMembership", ledger.membershipView((String) rec.get("destination_lot_no"), destId));
        }
        m.put("items", dao.jdbc().queryForList(
                "SELECT source_lot_no AS \"sourceLotNo\", wafer_count AS \"waferCount\" " +
                        "FROM merge_item WHERE merge_id=? ORDER BY id", ((Number) rec.get("id")).longValue()));
        return m;
    }
}
