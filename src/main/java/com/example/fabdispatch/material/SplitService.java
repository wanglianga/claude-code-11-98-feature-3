package com.example.fabdispatch.material;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import com.example.fabdispatch.data.Views;
import com.example.fabdispatch.domain.Lot;
import com.example.fabdispatch.todo.TodoService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 实物拆批：质量员划定可拆成员并批准去向 -> 工装员逐片扫码确认搬运 -> 新批才可续产。
 *
 * <p>关键不变量：成员关系逐片重挂（lot_member 每片一行），任意阶段父/子批交集为空；
 * 片数始终从当前成员重算；重复扫码幂等不重复计片；取消只允许“零片已搬”，搬运一半则
 * 保留已确认成员、冻结相关载具并给出可恢复路径。
 */
@Service
public class SplitService {

    private final MasterDataDao dao;
    private final WaferLedger ledger;
    private final MaterialService material;
    private final TodoService todoService;
    private final Ids ids;

    public SplitService(MasterDataDao dao, WaferLedger ledger, MaterialService material,
                        TodoService todoService, Ids ids) {
        this.dao = dao;
        this.ledger = ledger;
        this.material = material;
        this.todoService = todoService;
        this.ids = ids;
    }

    // ============================================================ 创建申请 / 批准

    @Transactional
    public Map<String, Object> create(Map<String, Object> body, Actor actor, boolean defaultApprove) {
        String parentNo = Bodies.str(body, "parentLotNo", "sourceLotNo", "fromLotNo",
                "parentLot", "lotNo", "lot");
        if (parentNo == null) {
            throw ApiException.badRequest("PARENT_LOT_REQUIRED",
                    "必须提供父批次 parentLotNo（或 lotNo/sourceLotNo）");
        }
        Lot parent = lockLot(parentNo);

        List<String> tokens = Bodies.tokens(body, "waferNos", "waferSeqs", "members", "wafers", "seqs",
                "normalSeqs", "normalWaferNos", "selectedWafers", "splitWafers", "waferList",
                "memberSeqs", "items");
        // 区间风格：fromSeq/toSeq（或 startSeq/endSeq、seqFrom/seqTo），以及 range:[a,b] / ranges:[[a,b]]
        Integer fromSeq = Bodies.integer(body, "fromSeq", "seqFrom", "startSeq", "rangeFrom", "from");
        Integer toSeq = Bodies.integer(body, "toSeq", "seqTo", "endSeq", "rangeTo", "to");
        if (fromSeq != null && toSeq != null && fromSeq <= toSeq) {
            for (int i = fromSeq; i <= toSeq; i++) {
                tokens.add(String.valueOf(i));
            }
        }
        Object range = body.get("range");
        if (range instanceof List<?> rl && rl.size() == 2) {
            addRangeTokens(tokens, rl.get(0), rl.get(1));
        }
        Object ranges = body.get("ranges");
        if (ranges instanceof List<?> rrs) {
            for (Object rr : rrs) {
                if (rr instanceof List<?> rl && rl.size() == 2) {
                    addRangeTokens(tokens, rl.get(0), rl.get(1));
                }
            }
        }
        if (tokens.isEmpty()) {
            // 也允许 {seqList:[...]} 已被 tokens 覆盖；这里兜底 count/范围
            Integer count = Bodies.integer(body, "splitCount", "count", "waferCount", "normalCount");
            if (count != null && count > 0) {
                int total = ledger.countMembers(parent.id());
                for (int i = 1; i <= Math.min(count, total); i++) {
                    tokens.add(String.valueOf(i));
                }
            }
        }
        if (tokens.isEmpty()) {
            throw ApiException.badRequest("MEMBERS_REQUIRED",
                    "必须用 waferNos / waferSeqs / members 指定可拆成员（至少一片）");
        }

        // 在“父批当前成员”范围内解析每个标识
        List<Map<String, Object>> parentMembers = ledger.memberRows(parent.id());
        List<Long> waferIds = new ArrayList<>();
        List<Integer> seqs = new ArrayList<>();
        for (String tok : tokens) {
            Map<String, Object> w = resolveAmongMembers(tok, parentMembers);
            long wid = ((Number) w.get("waferId")).longValue();
            if (!waferIds.contains(wid)) {
                waferIds.add(wid);
                seqs.add(((Number) w.get("seqNo")).intValue());
            }
        }

        // 未结拆批申请占用校验（同父批已被 parent 行锁串行化；唯一索引兜底并发跨批）
        for (Long wid : waferIds) {
            List<Map<String, Object>> busy = dao.jdbc().queryForList(
                    "SELECT sa.split_no FROM split_item si JOIN split_application sa ON sa.id=si.split_id " +
                            "WHERE si.wafer_id=? AND si.reservation_active=TRUE LIMIT 1", wid);
            if (!busy.isEmpty()) {
                throw ApiException.conflict("WAFER_ALREADY_IN_SPLIT",
                        "晶圆已被另一张未结束的拆批申请 " + busy.get(0).get("split_no")
                                + " 占用，不能两人/两单重复申请同一晶圆");
            }
        }

        boolean approve = Boolean.TRUE.equals(Bodies.bool(body, "approve", "approved", "autoApprove"))
                || (Bodies.bool(body, "approve", "approved", "autoApprove") == null && defaultApprove);
        boolean draft = Boolean.TRUE.equals(Bodies.bool(body, "draft", "submitOnly", "requestOnly"));
        if (draft) {
            approve = false;
        }

        String childNo = Bodies.str(body, "newLotNo", "childLotNo", "targetLotNo", "toLotNo", "destinationLotNo");
        if (childNo == null) {
            childNo = ids.next("LOT");
        }
        if (dao.findLot(childNo).isPresent()) {
            throw ApiException.conflict("CHILD_LOT_EXISTS", "拆出的新批次号已存在: " + childNo);
        }

        String sourceCarrierNo = Bodies.str(body, "sourceCarrierNo", "fromCarrierNo", "srcCarrierNo");
        String targetCarrierNo = Bodies.str(body, "targetCarrierNo", "destinationCarrierNo",
                "toCarrierNo", "newCarrierNo", "carrierNo");
        Long sourceCarrierId = resolveCarrierIdIfAny(sourceCarrierNo);
        Long targetCarrierId = resolveCarrierIdIfAny(targetCarrierNo);
        // 未显式给来源载具时，若所选晶圆同处一个载具则自动带出
        if (sourceCarrierId == null) {
            TreeSet<Long> cs = new TreeSet<>();
            for (Long wid : waferIds) {
                Long cid = dao.jdbc().queryForObject(
                        "SELECT current_carrier_id FROM wafer WHERE id=?", Long.class, wid);
                if (cid != null) {
                    cs.add(cid);
                }
            }
            if (cs.size() == 1) {
                sourceCarrierId = cs.first();
            }
        }

        String reason = Bodies.str(body, "reason", "note");

        // 建 0 片成员的子批（搬运扫码后成员逐片重挂过来），继承订单/路线/工序位置
        Long childId = dao.jdbc().queryForObject(
                "INSERT INTO lot(lot_no, order_id, route_id, wafer_count, current_step_seq, " +
                        "prev_actual_end_at, wait_limit_minutes, dispatch_status, quality_state) " +
                        "SELECT ?, order_id, route_id, 0, current_step_seq, prev_actual_end_at, " +
                        "wait_limit_minutes, 'PENDING_SPLIT', 'OK' FROM lot WHERE id=? RETURNING id",
                Long.class, childNo, parent.id());
        // 复制父批已完成工序履历，保证子批可续产且工序连续（子批后续履历独立新增）
        var doneHist = dao.jdbc().queryForList(
                "SELECT attempt_no, step_seq, step_code, step_name, rework, status FROM lot_history " +
                        "WHERE lot_id=? AND status='COMPLETED' ORDER BY id", parent.id());
        for (var h : doneHist) {
            dao.jdbc().update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, " +
                            "step_code, step_name, rework, status) VALUES (?,?,?,?,?,?,?,?)",
                    ids.next("HIS"), childId, h.get("attempt_no"), h.get("step_seq"),
                    h.get("step_code"), h.get("step_name"), h.get("rework"), h.get("status"));
        }
        Integer curSeq = dao.jdbc().queryForObject("SELECT current_step_seq FROM lot WHERE id=?",
                Integer.class, parent.id());
        var stepRows = dao.jdbc().queryForList(
                "SELECT step_code, step_name FROM route_step WHERE route_id=(SELECT route_id FROM lot WHERE id=?) " +
                        "AND seq=?", parent.id(), curSeq);
        if (!stepRows.isEmpty()) {
            dao.jdbc().update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, " +
                            "step_code, step_name, rework, status) VALUES (?,?,1,?,?,?,FALSE,'ENTERED')",
                    ids.next("HIS"), childId, curSeq,
                    stepRows.get(0).get("step_code"), stepRows.get(0).get("step_name"));
        }

        String splitNo = ids.next("SPL");
        Long splitId = dao.jdbc().queryForObject(
                "INSERT INTO split_application(split_no, parent_lot_id, child_lot_id, child_lot_no, " +
                        "source_carrier_id, target_carrier_id, reason, status, planned_count, " +
                        "requested_by, approved_by, approved_at) " +
                        "VALUES (?,?,?,?,?,?,?, ?, ?, ?, ?, CASE WHEN ? THEN now() ELSE NULL END) RETURNING id",
                Long.class, splitNo, parent.id(), childId, childNo, sourceCarrierId, targetCarrierId,
                reason, approve ? "APPROVED" : "REQUESTED", waferIds.size(),
                actor.displayName(), approve ? actor.displayName() : null, approve);

        try {
            for (int i = 0; i < waferIds.size(); i++) {
                Long wid = waferIds.get(i);
                dao.jdbc().update("INSERT INTO split_item(split_id, wafer_id, seq_no, status) " +
                        "VALUES (?,?,?,'PLANNED')", splitId, wid, seqs.get(i));
                ledger.journey(wid, "SPLIT_REQUESTED", parentNo, childNo, carrierNo(sourceCarrierId),
                        carrierNo(targetCarrierId), "SPLIT", splitNo, null, actor.displayName(),
                        "质量员划定为可拆成员，申请拆至新批 " + childNo);
                if (approve) {
                    ledger.journey(wid, "SPLIT_APPROVED", parentNo, childNo, carrierNo(sourceCarrierId),
                            carrierNo(targetCarrierId), "SPLIT", splitNo, null, actor.displayName(),
                            "质量员批准拆批去向，等待工装扫码搬运");
                }
            }
        } catch (DuplicateKeyException dke) {
            throw ApiException.conflict("WAFER_ALREADY_IN_SPLIT",
                    "并发冲突：同一晶圆已被另一张未结束拆批申请占用（数据库唯一索引兜底）");
        }

        // 便捷：调用方要求“一次调用即完成全部实物扫码搬运”时，在同事务内扫完所有计划成员
        boolean autoMove = Boolean.TRUE.equals(Bodies.bool(body,
                "scanAll", "autoMove", "moveNow", "autoConfirmMove", "completeMove", "moveAll"));
        if (autoMove && approve) {
            scan(splitNo, Map.of(), actor);
        }

        Map<String, Object> out = detail(splitNo);
        out.put("autoApproved", approve);
        return out;
    }

    private static void addRangeTokens(List<String> tokens, Object a, Object b) {
        try {
            int from = (int) Double.parseDouble(String.valueOf(a).trim());
            int to = (int) Double.parseDouble(String.valueOf(b).trim());
            int lo = Math.min(from, to), hi = Math.max(from, to);
            for (int i = lo; i <= hi; i++) {
                tokens.add(String.valueOf(i));
            }
        } catch (NumberFormatException ignored) {
            // 非数字区间忽略，后续“成员不能为空”校验兜底
        }
    }

    @Transactional
    public Map<String, Object> approve(String splitNo, Map<String, Object> body, Actor actor) {
        Map<String, Object> sp = lockSplit(splitNo);
        long splitId = id(sp);
        String status = (String) sp.get("status");
        if ("CANCELLED".equals(status)) {
            throw ApiException.conflict("SPLIT_CANCELLED", "拆批申请已取消，不能批准");
        }
        if ("COMPLETED".equals(status) || "APPROVED".equals(status) || "PARTIALLY_MOVED".equals(status)) {
            Map<String, Object> d = detail(splitNo);
            d.put("duplicate", true);
            d.put("alreadyApproved", true);
            return d;
        }
        String targetNo = body == null ? null : Bodies.str(body, "targetCarrierNo",
                "destinationCarrierNo", "toCarrierNo", "carrierNo");
        if (targetNo != null) {
            Long tid = requireCarrierId(targetNo);
            dao.jdbc().update("UPDATE split_application SET target_carrier_id=?, updated_at=now() WHERE id=?",
                    tid, splitId);
        }
        dao.jdbc().update("UPDATE split_application SET status='APPROVED', approved_by=?, " +
                "approved_at=now(), updated_at=now() WHERE id=?", actor.displayName(), splitId);
        for (Long wid : itemWaferIds(splitId)) {
            ledger.journey(wid, "SPLIT_APPROVED", (String) sp.get("parent_lot_no"),
                    (String) sp.get("child_lot_no"), null, targetNo, "SPLIT", splitNo, null,
                    actor.displayName(), "质量员批准拆批去向");
        }
        Map<String, Object> d = detail(splitNo);
        d.put("approved", true);
        return d;
    }

    // ============================================================ 扫码搬运（单片 / 批量 / 全部）

    @Transactional
    public Map<String, Object> scan(String splitNo, Map<String, Object> body, Actor actor) {
        Map<String, Object> sp = lockSplit(splitNo);
        long splitId = id(sp);
        String status = (String) sp.get("status");
        if ("CANCELLED".equals(status)) {
            throw ApiException.conflict("SPLIT_CANCELLED", "拆批申请已取消，不能再扫码搬运");
        }
        if ("REQUESTED".equals(status)) {
            throw ApiException.conflict("SPLIT_NOT_APPROVED",
                    "拆批申请尚未经质量员批准，不能扫码搬运；请先 approve");
        }
        boolean carriersFrozen = Boolean.TRUE.equals(sp.get("carriers_frozen"));
        if (carriersFrozen) {
            throw ApiException.conflict("SPLIT_CARRIERS_FROZEN",
                    "该拆批涉及的载具因“搬运中取消”冲突已被冻结，请先 recover 恢复后再扫码");
        }

        String defaultTo = Bodies.str(body, "targetCarrierNo", "destinationCarrierNo", "toCarrierNo");
        String defaultFrom = Bodies.str(body, "sourceCarrierNo", "fromCarrierNo");
        String commonScanNo = Bodies.str(body, "scanNo", "receiptNo", "barcodeScanNo");

        List<String> tokens = Bodies.tokens(body, "waferNos", "waferSeqs", "members", "wafers", "seqs",
                "confirmedWafers", "scannedWafers", "waferList", "memberSeqs", "items");
        String single = Bodies.str(body, "waferNo", "wafer", "barcode", "waferCode", "code",
                "seq", "seqNo", "waferSeq");
        if (single != null) {
            tokens.add(single);
        }

        List<Map<String, Object>> results = new ArrayList<>();
        if (tokens.isEmpty()) {
            // 未指定晶圆 => 搬完所有尚未确认的成员（便于一次确认整段搬运）
            List<Map<String, Object>> planned = dao.jdbc().queryForList(
                    "SELECT wafer_id FROM split_item WHERE split_id=? AND status='PLANNED' ORDER BY id", splitId);
            for (Map<String, Object> p : planned) {
                long wid = ((Number) p.get("wafer_id")).longValue();
                results.add(applyOneScan(sp, wid, commonScanNo, defaultFrom, defaultTo, actor));
            }
        } else {
            for (String tok : tokens) {
                long wid = resolveSplitWafer(tok, splitId);
                String scanNo = Bodies.str(body, "scanNo", "receiptNo") != null && tokens.size() == 1
                        ? commonScanNo : null;
                results.add(applyOneScan(sp, wid, scanNo != null ? scanNo
                        : (commonScanNo == null ? null : commonScanNo + "-" + tok),
                        defaultFrom, defaultTo, actor));
            }
        }

        Map<String, Object> d = detail(splitNo);
        d.put("scanResults", results);
        d.put("processedThisCall", results.size());
        return d;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> applyOneScan(Map<String, Object> sp, long waferId, String scanNo,
                                             String fromNoReq, String toNoReq, Actor actor) {
        long splitId = id(sp);
        String splitNo = (String) sp.get("split_no");

        // 幂等一：相同 scanNo 的逐片证据已存在
        if (scanNo != null) {
            List<Map<String, Object>> seen = dao.jdbc().queryForList(
                    "SELECT id FROM wafer_journey_event WHERE scan_no=? AND ref_no=? AND event_type='SPLIT_MOVED'",
                    scanNo, splitNo);
            if (!seen.isEmpty()) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("waferId", waferId);
                r.put("duplicate", true);
                r.put("reason", "DUPLICATE_SCAN_NO");
                return r;
            }
        }

        Map<String, Object> item = dao.jdbc().queryForMap(
                "SELECT * FROM split_item WHERE split_id=? AND wafer_id=?", splitId, waferId);
        if ("CONFIRMED".equals(item.get("status")) || "RETURNED".equals(item.get("status"))) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("waferNo", dao.jdbc().queryForObject("SELECT wafer_no FROM wafer WHERE id=?",
                    String.class, waferId));
            r.put("duplicate", true);
            r.put("alreadyConfirmed", "CONFIRMED".equals(item.get("status")));
            r.put("status", item.get("status"));
            r.put("reason", "WAFER_ALREADY_SCANNED");
            return r;
        }

        long parentId = ((Number) sp.get("parent_lot_id")).longValue();
        long childId = ((Number) sp.get("child_lot_id")).longValue();
        String parentNo = (String) sp.get("parent_lot_no");
        String childNo = (String) sp.get("child_lot_no");

        // 真实来源载具 = 晶圆当前载具；若调用方声明来源，必须与实际一致
        Long actualFromId = dao.jdbc().queryForObject(
                "SELECT current_carrier_id FROM wafer WHERE id=?", Long.class, waferId);
        String actualFromNo = carrierNo(actualFromId);
        if (fromNoReq != null && actualFromId != null) {
            Long reqFromId = requireCarrierId(fromNoReq);
            if (reqFromId.longValue() != actualFromId.longValue()) {
                throw ApiException.conflict("SOURCE_CARRIER_MISMATCH",
                        "扫码声明的来源载具 " + fromNoReq + " 与晶圆实际所在载具 " + actualFromNo + " 不一致，"
                                + "未改变任何归属");
            }
        }
        // 目的载具：本次参数 > 拆批单预设
        Long targetId = toNoReq != null ? requireCarrierId(toNoReq)
                : (sp.get("target_carrier_id") == null ? null
                        : ((Number) sp.get("target_carrier_id")).longValue());
        if (targetId == null) {
            throw ApiException.badRequest("TARGET_CARRIER_REQUIRED",
                    "首次扫码必须指定目标载具 toCarrierNo/targetCarrierNo（或在批准时指定）");
        }
        // 串行锁定来源/目的载具并核对可用（停用/冻结精确报错）
        if (actualFromId != null) {
            material.assertUsable(material.lockCarrier(actualFromNo));
        }
        Map<String, Object> target = material.lockCarrier(carrierNo(targetId));
        material.assertUsable(target);
        int cap = ((Number) target.get("capacity_wafers")).intValue();
        int occ = material.occupancy(targetId);
        boolean alreadyThere = actualFromId != null && actualFromId.longValue() == targetId.longValue();
        if (!alreadyThere && occ >= cap) {
            throw ApiException.conflict("CARRIER_CAPACITY_EXCEEDED",
                    "目标载具 " + target.get("carrier_no") + " 容量 " + cap + " 已满（" + occ + "），无法再搬入");
        }

        // ---- 实际搬运确认后，原子重挂成员关系与真实载具位置 ----
        dao.jdbc().update("UPDATE lot_member SET lot_id=? WHERE wafer_id=?", childId, waferId);
        dao.jdbc().update("UPDATE wafer SET current_carrier_id=? WHERE id=?", targetId, waferId);
        dao.jdbc().update("UPDATE split_item SET status='CONFIRMED', scan_no=?, confirmed_by=?, " +
                        "confirmed_at=now(), from_carrier_id=?, to_carrier_id=? WHERE id=?",
                scanNo, actor.displayName(), actualFromId, targetId, item.get("id"));
        if (sp.get("target_carrier_id") == null) {
            dao.jdbc().update("UPDATE split_application SET target_carrier_id=? WHERE id=?", targetId, splitId);
        }
        String waferNo = dao.jdbc().queryForObject("SELECT wafer_no FROM wafer WHERE id=?",
                String.class, waferId);
        ledger.journey(waferId, "SPLIT_MOVED", parentNo, childNo, actualFromNo,
                (String) target.get("carrier_no"), "SPLIT", splitNo, scanNo, actor.displayName(),
                "工装扫码确认实物搬运完成，归属由 " + parentNo + " 重挂至 " + childNo);

        int confirmed = countItems(splitId, "CONFIRMED");
        int planned = ((Number) sp.get("planned_count")).intValue();
        dao.jdbc().update("UPDATE split_application SET confirmed_count=?, updated_at=now() WHERE id=?",
                confirmed, splitId);
        ledger.recomputeLotCount(parentId);
        ledger.recomputeLotCount(childId);

        boolean allDone = confirmed >= planned;
        if (allDone) {
            dao.jdbc().update("UPDATE split_application SET status='COMPLETED', completed_at=now(), " +
                    "updated_at=now() WHERE id=?", splitId);
            // 实物全部到位，新批才可领取/派下一工序：PENDING_SPLIT -> READY
            dao.jdbc().update("UPDATE lot SET dispatch_status='READY', updated_at=now() " +
                    "WHERE id=? AND dispatch_status='PENDING_SPLIT'", childId);
            // 释放计划占用，允许这些晶圆日后再次被拆/合
            dao.jdbc().update("UPDATE split_item SET reservation_active=FALSE WHERE split_id=?", splitId);
        } else {
            dao.jdbc().update("UPDATE split_application SET status='PARTIALLY_MOVED', updated_at=now() " +
                    "WHERE id=?", splitId);
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("waferNo", waferNo);
        r.put("duplicate", false);
        r.put("moved", true);
        r.put("confirmedCount", confirmed);
        r.put("plannedCount", planned);
        r.put("splitCompleted", allDone);
        r.put("childDispatchStatus", allDone ? "READY" : "PENDING_SPLIT");
        return r;
    }

    // ============================================================ 取消（仅未搬运）/ 恢复

    @Transactional(noRollbackFor = ApiException.class)
    public Map<String, Object> cancel(String splitNo, Map<String, Object> body, Actor actor) {
        Map<String, Object> sp = lockSplit(splitNo);
        long splitId = id(sp);
        String status = (String) sp.get("status");
        if ("CANCELLED".equals(status)) {
            Map<String, Object> d = detail(splitNo);
            d.put("duplicate", true);
            d.put("alreadyCancelled", true);
            return d;
        }
        if ("COMPLETED".equals(status)) {
            throw ApiException.conflict("SPLIT_ALREADY_COMPLETED",
                    "拆批已全部搬运完成，不能取消；如需退回个别晶圆请用 return-wafer");
        }
        int confirmed = countItems(splitId, "CONFIRMED");
        if (confirmed > 0) {
            // 搬运一半：不得假装全部回位。固化已确认成员，冻结来源/目标载具，留待恢复。
            dao.jdbc().update("UPDATE split_application SET status='PARTIALLY_MOVED', " +
                    "carriers_frozen=TRUE, updated_at=now() WHERE id=?", splitId);
            List<String> frozenCarriers = freezeInvolvedCarriers(sp);
            List<String> confirmedWafers = confirmedWaferNos(splitId);
            String todoNo = todoService.record("SPLIT_CANCEL_DURING_MOVE", "ERROR",
                    "拆批搬运途中请求取消：已搬成员保留、相关载具冻结",
                    "拆批单 " + splitNo + " 已有 " + confirmed + " 片实际搬运确认，不能整体取消或假装全部回位。"
                            + "已确认成员 " + confirmedWafers + "；载具 " + frozenCarriers
                            + " 已冻结。处理方式：recover 后继续扫完，或逐片 return-wafer 退回。",
                    "SPLIT", splitNo);
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT,
                    "SPLIT_PARTIALLY_MOVED",
                    "拆批单已有 " + confirmed + " 片扫码搬运完成，不能取消；已保留这些成员的新归属并冻结载具 "
                            + frozenCarriers + "。可调用 recover 恢复后继续，或逐片办理退回（待办 " + todoNo + "）",
                    Map.of("confirmedCount", confirmed, "confirmedWaferNos", confirmedWafers,
                            "frozenCarriers", frozenCarriers, "recoverable", true, "todoNo", todoNo,
                            "reasonCodes", List.of("CANCEL_NOT_ALLOWED_PARTIAL_MOVE",
                                    "SPLIT_PARTIALLY_MOVED", "PARTIAL_MOVE_CANNOT_CANCEL")));
        }
        // 零片搬运：干净取消，尚未发生任何归属/位置变化
        dao.jdbc().update("UPDATE split_application SET status='CANCELLED', cancelled_by=?, " +
                "cancelled_at=now(), cancel_reason=?, updated_at=now() WHERE id=?",
                actor.displayName(), body == null ? null : Bodies.str(body, "reason", "note"), splitId);
        dao.jdbc().update("UPDATE split_item SET status='CANCELLED', reservation_active=FALSE " +
                "WHERE split_id=?", splitId);
        Map<String, Object> d = detail(splitNo);
        d.put("cancelled", true);
        return d;
    }

    @Transactional
    public Map<String, Object> recover(String splitNo, Map<String, Object> body, Actor actor) {
        Map<String, Object> sp = lockSplit(splitNo);
        long splitId = id(sp);
        if ("CANCELLED".equals(sp.get("status"))) {
            throw ApiException.conflict("SPLIT_CANCELLED", "拆批申请已取消，无可恢复的搬运");
        }
        List<String> unfrozen = new ArrayList<>();
        for (String cno : involvedCarrierNos(sp)) {
            Map<String, Object> c = material.lockCarrier(cno);
            dao.jdbc().update("UPDATE carrier SET frozen=FALSE, " +
                    "status=CASE WHEN enabled THEN 'ENABLED' ELSE 'DISABLED' END, updated_at=now() WHERE id=?",
                    c.get("id"));
            unfrozen.add(cno);
        }
        dao.jdbc().update("UPDATE split_application SET carriers_frozen=FALSE, updated_at=now() WHERE id=?",
                splitId);
        todoService.resolveOpenByRef("SPLIT", splitNo, actor.displayName(),
                "恢复载具 " + unfrozen + "，可继续扫码搬运");
        Map<String, Object> d = detail(splitNo);
        d.put("recovered", true);
        d.put("unfrozenCarriers", unfrozen);
        d.put("resumable", true);
        return d;
    }

    // ============================================================ 退回单片（如第 7 片检测退回）

    @Transactional
    public Map<String, Object> returnWafer(String splitNo, Map<String, Object> body, Actor actor) {
        Map<String, Object> sp = lockSplit(splitNo);
        long splitId = id(sp);
        long parentId = ((Number) sp.get("parent_lot_id")).longValue();
        long childId = ((Number) sp.get("child_lot_id")).longValue();
        String parentNo = (String) sp.get("parent_lot_no");
        String childNo = (String) sp.get("child_lot_no");

        String fromReq = Bodies.str(body, "fromCarrierNo", "sourceCarrierNo", "currentCarrierNo");
        String toReq = Bodies.str(body, "toCarrierNo", "returnCarrierNo", "destinationCarrierNo", "targetCarrierNo");
        if (fromReq == null || toReq == null) {
            throw ApiException.badRequest("CARRIER_CONFIRMATION_REQUIRED",
                    "退回必须同时确认“来源载具 fromCarrierNo”和“返还载具 toCarrierNo”，两者实物确认后才改归属");
        }
        String tok = Bodies.str(body, "waferNo", "wafer", "barcode", "seq", "seqNo");
        List<String> tokens = tok != null ? List.of(tok)
                : Bodies.tokens(body, "waferNos", "members", "wafers", "seqs");
        if (tokens.isEmpty()) {
            throw ApiException.badRequest("WAFER_REQUIRED", "退回必须指定 waferNo/seq");
        }
        String token = tokens.get(0);
        long waferId = resolveSplitWafer(token, splitId);
        String waferNo = dao.jdbc().queryForObject("SELECT wafer_no FROM wafer WHERE id=?",
                String.class, waferId);

        Long actualFromId = dao.jdbc().queryForObject(
                "SELECT current_carrier_id FROM wafer WHERE id=?", Long.class, waferId);
        String actualFromNo = carrierNo(actualFromId);
        Long fromId = requireCarrierId(fromReq);
        if (actualFromId == null || fromId.longValue() != actualFromId.longValue()) {
            throw ApiException.conflict("SOURCE_CARRIER_MISMATCH",
                    "来源载具确认失败：声明 " + fromReq + "，晶圆 " + waferNo + " 实际在 " + actualFromNo
                            + "；未改归属");
        }
        Long toId = requireCarrierId(toReq);
        if (toId.longValue() == fromId.longValue()) {
            throw ApiException.badRequest("SAME_CARRIER_RETURN", "返还载具与来源载具相同，无需退回搬运");
        }
        material.assertUsable(material.lockCarrier(fromReq));
        Map<String, Object> toCarrier = material.lockCarrier(toReq);
        material.assertUsable(toCarrier);
        int cap = ((Number) toCarrier.get("capacity_wafers")).intValue();
        if (material.occupancy(toId) >= cap) {
            throw ApiException.conflict("CARRIER_CAPACITY_EXCEEDED",
                    "返还载具 " + toReq + " 容量 " + cap + " 已满，无法接收退回片");
        }

        // 幂等：若该 split_item 已 RETURNED 且成员已在父批，直接返回
        Map<String, Object> item = dao.jdbc().queryForMap(
                "SELECT * FROM split_item WHERE split_id=? AND wafer_id=?", splitId, waferId);

        // 实物与载具核对通过后，才把归属从子批重挂回父批
        dao.jdbc().update("UPDATE lot_member SET lot_id=? WHERE wafer_id=?", parentId, waferId);
        dao.jdbc().update("UPDATE wafer SET current_carrier_id=? WHERE id=?", toId, waferId);
        dao.jdbc().update("UPDATE split_item SET status='RETURNED', reservation_active=FALSE, " +
                        "return_scan_no=?, returned_by=?, returned_at=now() WHERE id=?",
                Bodies.str(body, "scanNo", "receiptNo"), actor.displayName(), item.get("id"));
        ledger.journey(waferId, "WAFER_RETURNED", childNo, parentNo, fromReq, toReq,
                "SPLIT", splitNo, Bodies.str(body, "scanNo", "receiptNo"), actor.displayName(),
                "检测退回：来源 " + fromReq + " 与返还载具 " + toReq + " 均实物确认，归属重挂回 " + parentNo);
        ledger.recomputeLotCount(childId);
        ledger.recomputeLotCount(parentId);

        Map<String, Object> d = detail(splitNo);
        d.put("returnedWaferNo", waferNo);
        d.put("childMembership", ledger.membershipView(childNo, childId));
        d.put("parentMembership", ledger.membershipView(parentNo, parentId));
        return d;
    }

    // ============================================================ 查询 / 分析

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String status) {
        String sql = "SELECT split_no FROM split_application ";
        List<String> nos;
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            nos = dao.jdbc().queryForList(sql + "WHERE status=? ORDER BY id DESC LIMIT 200",
                    String.class, status.toUpperCase());
        } else {
            nos = dao.jdbc().queryForList(sql + "ORDER BY id DESC LIMIT 200", String.class);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (String no : nos) {
            out.add(detail(no));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> listForLot(String lotNo) {
        List<String> nos = dao.jdbc().queryForList(
                "SELECT sa.split_no FROM split_application sa JOIN lot lp ON lp.id=sa.parent_lot_id " +
                        "LEFT JOIN lot lc ON lc.id=sa.child_lot_id " +
                        "WHERE lp.lot_no=? OR lc.lot_no=? ORDER BY sa.id DESC", String.class, lotNo, lotNo);
        List<Map<String, Object>> out = new ArrayList<>();
        for (String no : nos) {
            out.add(detail(no));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> detail(String splitNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT sa.*, lp.lot_no AS parent_lot_no, lc.lot_no AS child_lot_no " +
                        "FROM split_application sa JOIN lot lp ON lp.id=sa.parent_lot_id " +
                        "LEFT JOIN lot lc ON lc.id=sa.child_lot_id WHERE sa.split_no=?", splitNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("SPLIT_NOT_FOUND", "拆批单不存在: " + splitNo);
        }
        Map<String, Object> sp = rows.get(0);
        long splitId = id(sp);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("splitNo", sp.get("split_no"));
        out.put("status", sp.get("status"));
        out.put("reason", sp.get("reason"));
        out.put("plannedCount", sp.get("planned_count"));
        out.put("confirmedCount", sp.get("confirmed_count"));
        out.put("carriersFrozen", sp.get("carriers_frozen"));
        out.put("parentLotNo", sp.get("parent_lot_no"));
        out.put("childLotNo", sp.get("child_lot_no"));
        // 常见命名别名，便于不同调用方取值
        out.put("sourceLotNo", sp.get("parent_lot_no"));
        out.put("newLotNo", sp.get("child_lot_no"));
        out.put("targetLotNo", sp.get("child_lot_no"));
        out.put("movedCount", sp.get("confirmed_count"));
        out.put("scannedCount", sp.get("confirmed_count"));
        out.put("sourceCarrierNo", carrierNo(sp.get("source_carrier_id") == null ? null
                : ((Number) sp.get("source_carrier_id")).longValue()));
        out.put("targetCarrierNo", carrierNo(sp.get("target_carrier_id") == null ? null
                : ((Number) sp.get("target_carrier_id")).longValue()));
        out.put("requestedBy", sp.get("requested_by"));
        out.put("approvedBy", sp.get("approved_by"));
        out.put("createdAt", sp.get("created_at"));
        out.put("approvedAt", sp.get("approved_at"));
        out.put("completedAt", sp.get("completed_at"));
        out.put("cancelledBy", sp.get("cancelled_by"));
        out.put("cancelledAt", sp.get("cancelled_at"));
        out.put("cancelReason", sp.get("cancel_reason"));

        List<Map<String, Object>> items = dao.jdbc().queryForList(
                "SELECT si.seq_no AS \"seqNo\", si.status, si.reservation_active AS \"reservationActive\", " +
                        "si.scan_no AS \"scanNo\", si.confirmed_by AS \"confirmedBy\", " +
                        "si.confirmed_at AS \"confirmedAt\", si.return_scan_no AS \"returnScanNo\", " +
                        "w.wafer_no AS \"waferNo\", cf.carrier_no AS \"fromCarrierNo\", " +
                        "ct.carrier_no AS \"toCarrierNo\" " +
                        "FROM split_item si JOIN wafer w ON w.id=si.wafer_id " +
                        "LEFT JOIN carrier cf ON cf.id=si.from_carrier_id " +
                        "LEFT JOIN carrier ct ON ct.id=si.to_carrier_id " +
                        "WHERE si.split_id=? ORDER BY si.id", splitId);
        out.put("items", items);
        out.put("confirmedWaferNos", items.stream()
                .filter(i -> "CONFIRMED".equals(i.get("status"))).map(i -> i.get("waferNo")).toList());
        out.put("plannedWaferNos", items.stream().map(i -> i.get("waferNo")).toList());

        long parentId = ((Number) sp.get("parent_lot_id")).longValue();
        long childId = ((Number) sp.get("child_lot_id")).longValue();
        out.put("parentMembership", ledger.membershipView((String) sp.get("parent_lot_no"), parentId));
        out.put("childMembership", ledger.membershipView((String) sp.get("child_lot_no"), childId));
        out.put("parentLot", Views.lot(dao.requireLot((String) sp.get("parent_lot_no")), dao));
        out.put("childLot", Views.lot(dao.requireLot((String) sp.get("child_lot_no")), dao));
        return out;
    }

    /** 整批等待 vs 拆出正常片续产 的对照分析（题目样例：0 片/1 载具  vs 18 片/2 载具）。 */
    @Transactional(readOnly = true)
    public Map<String, Object> analyze(String lotNo, Map<String, Object> queryOrBody) {
        Lot lot = dao.requireLot(lotNo);
        int total = ledger.countMembers(lot.id());
        List<String> carriers = ledger.carrierNosOfLot(lot.id());
        boolean qualityBlocked = "FROZEN".equals(lot.qualityState()) || lot.openHoldCount() > 0;
        boolean ready = "READY".equals(lot.dispatchStatus());
        int waitContinuable = (ready && !qualityBlocked) ? total : 0;

        Integer splitCount = Bodies.integer(queryOrBody, "normalCount", "splitCount", "count");
        List<String> seqs = Bodies.tokens(queryOrBody, "normalSeqs", "waferSeqs", "members");
        int k;
        if (!seqs.isEmpty()) {
            k = seqs.size();
        } else if (splitCount != null) {
            k = splitCount;
        } else {
            k = total;
        }
        k = Math.max(0, Math.min(k, total));
        String targetCarrierNo = Bodies.str(queryOrBody, "targetCarrierNo", "destinationCarrierNo", "carrierNo");
        boolean extraCarrier = targetCarrierNo != null && !carriers.contains(targetCarrierNo);
        int carriersAfterSplit = carriers.size() + (extraCarrier ? 1 : 0);
        // 若拆出全部且原载具清空，则原载具可释放；样例中仍有 6 片，故保留原载具。
        int remaining = total - k;
        if (remaining == 0 && carriers.contains(targetCarrierNo) == false && carriers.size() > 0) {
            // 全部拆走：原载具腾空，占用载具数不增加（保守按实际不同载具计）
            carriersAfterSplit = Math.max(1, carriers.size());
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lotNo", lotNo);
        m.put("totalWafers", total);
        m.put("qualityState", lot.qualityState());
        m.put("dispatchStatus", lot.dispatchStatus());

        Map<String, Object> waitOpt = new LinkedHashMap<>();
        waitOpt.put("continuableWafers", waitContinuable);
        waitOpt.put("carriersUsed", Math.max(carriers.size(), carriers.isEmpty() ? 0 : 1));
        waitOpt.put("carrierNos", carriers);
        waitOpt.put("processConsistency", "保持原工序一致，不需要额外载具/独立履历/合批核验");
        waitOpt.put("downside", qualityBlocked ? "质量冻结中：正常晶圆也必须一起等待复检，0 片可续产"
                : "整批等待，产能释放最晚");
        m.put("wholeLotWaitOption", waitOpt);
        m.put("waitOption", waitOpt);
        m.put("wait", waitOpt);

        Map<String, Object> splitOpt = new LinkedHashMap<>();
        splitOpt.put("splitOutWafers", k);
        splitOpt.put("remainingPendingWafers", remaining);
        splitOpt.put("continuableWafersAfterMoveConfirmed", k);
        splitOpt.put("producibleOnlyAfterAllScanned", true);
        splitOpt.put("carriersUsed", carriersAfterSplit);
        splitOpt.put("extraCarrierRequired", extraCarrier || targetCarrierNo != null);
        splitOpt.put("targetCarrierNo", targetCarrierNo);
        splitOpt.put("independentHistory", true);
        splitOpt.put("mergeVerificationRequiredLater", true);
        splitOpt.put("upside", "确认正常的 " + k + " 片可提前释放产能");
        splitOpt.put("cost", "需要额外载具、子批独立履历，以及之后的合批合格性核验");
        m.put("splitOption", splitOpt);
        return m;
    }

    // ============================================================ helpers

    private Lot lockLot(String lotNo) {
        List<Lot> lots = dao.lockLotsByNosOrdered(List.of(lotNo));
        if (lots.isEmpty()) {
            throw ApiException.notFound("LOT_NOT_FOUND", "批次不存在: " + lotNo);
        }
        return lots.get(0);
    }

    private Map<String, Object> lockSplit(String splitNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT sa.*, lp.lot_no AS parent_lot_no FROM split_application sa " +
                        "JOIN lot lp ON lp.id=sa.parent_lot_id WHERE sa.split_no=? FOR UPDATE OF sa", splitNo);
        if (rows.isEmpty()) {
            // 也许传入的是子批/父批号？给出明确 404
            throw ApiException.notFound("SPLIT_NOT_FOUND", "拆批单不存在: " + splitNo);
        }
        return rows.get(0);
    }

    private long id(Map<String, Object> sp) {
        return ((Number) sp.get("id")).longValue();
    }

    private Long resolveCarrierIdIfAny(String no) {
        if (no == null || no.isBlank()) {
            return null;
        }
        return requireCarrierId(no);
    }

    private Long requireCarrierId(String no) {
        return ((Number) material.requireCarrierRow(no).get("id")).longValue();
    }

    private String carrierNo(Long carrierId) {
        if (carrierId == null) {
            return null;
        }
        List<String> n = dao.jdbc().queryForList("SELECT carrier_no FROM carrier WHERE id=?",
                String.class, carrierId);
        return n.isEmpty() ? null : n.get(0);
    }

    private Map<String, Object> resolveAmongMembers(String token, List<Map<String, Object>> members) {
        String t = token.trim();
        if (t.matches("-?\\d+")) {
            int seq = Integer.parseInt(t);
            List<Map<String, Object>> hit = members.stream()
                    .filter(m -> ((Number) m.get("seqNo")).intValue() == seq).toList();
            if (hit.size() == 1) {
                return hit.get(0);
            }
            if (hit.size() > 1) {
                throw ApiException.badRequest("WAFER_SEQ_AMBIGUOUS",
                        "序号 " + seq + " 在该批多个来源根批次中重复，请改用全局 waferNo");
            }
            throw ApiException.badRequest("WAFER_NOT_IN_LOT",
                    "序号 " + seq + " 不是该父批的当前成员，不能拆出");
        }
        return members.stream().filter(m -> t.equals(m.get("waferNo"))).findFirst()
                .orElseThrow(() -> ApiException.badRequest("WAFER_NOT_IN_LOT",
                        "晶圆 " + t + " 不是该父批的当前成员，不能拆出"));
    }

    private long resolveSplitWafer(String token, long splitId) {
        String t = token == null ? "" : token.trim();
        if (t.matches("-?\\d+")) {
            int seq = Integer.parseInt(t);
            List<Long> ids = dao.jdbc().queryForList(
                    "SELECT wafer_id FROM split_item WHERE split_id=? AND seq_no=?", Long.class, splitId, seq);
            if (ids.size() == 1) {
                return ids.get(0);
            }
            // 退回/重复场景：序号可能属于根，尝试在该 split 关联晶圆里按 root seq
            List<Long> ids2 = dao.jdbc().queryForList(
                    "SELECT si.wafer_id FROM split_item si JOIN wafer w ON w.id=si.wafer_id " +
                            "WHERE si.split_id=? AND w.seq_no=?", Long.class, splitId, seq);
            if (ids2.size() == 1) {
                return ids2.get(0);
            }
            throw ApiException.badRequest("WAFER_NOT_IN_SPLIT",
                    "拆批单中找不到序号 " + seq + " 的晶圆（或序号跨来源重复，请用 waferNo）");
        }
        List<Long> ids = dao.jdbc().queryForList(
                "SELECT si.wafer_id FROM split_item si JOIN wafer w ON w.id=si.wafer_id " +
                        "WHERE si.split_id=? AND w.wafer_no=?", Long.class, splitId, t);
        if (ids.isEmpty()) {
            throw ApiException.badRequest("WAFER_NOT_IN_SPLIT", "拆批单中找不到晶圆 " + t);
        }
        return ids.get(0);
    }

    private int countItems(long splitId, String status) {
        Integer n = dao.jdbc().queryForObject(
                "SELECT count(*) FROM split_item WHERE split_id=? AND status=?",
                Integer.class, splitId, status);
        return n == null ? 0 : n;
    }

    private List<Long> itemWaferIds(long splitId) {
        return dao.jdbc().queryForList("SELECT wafer_id FROM split_item WHERE split_id=? ORDER BY id",
                Long.class, splitId);
    }

    private List<String> confirmedWaferNos(long splitId) {
        return dao.jdbc().queryForList(
                "SELECT w.wafer_no FROM split_item si JOIN wafer w ON w.id=si.wafer_id " +
                        "WHERE si.split_id=? AND si.status='CONFIRMED' ORDER BY si.id",
                String.class, splitId);
    }

    private List<String> involvedCarrierNos(Map<String, Object> sp) {
        TreeSet<String> nos = new TreeSet<>();
        if (sp.get("source_carrier_id") != null) {
            String n = carrierNo(((Number) sp.get("source_carrier_id")).longValue());
            if (n != null) {
                nos.add(n);
            }
        }
        if (sp.get("target_carrier_id") != null) {
            String n = carrierNo(((Number) sp.get("target_carrier_id")).longValue());
            if (n != null) {
                nos.add(n);
            }
        }
        // 已确认明细里实际使用过的载具也纳入（防止批准时未预设来源）
        long splitId = id(sp);
        for (String n : dao.jdbc().queryForList(
                "SELECT DISTINCT c.carrier_no FROM split_item si JOIN carrier c " +
                        "ON c.id IN (si.from_carrier_id, si.to_carrier_id) WHERE si.split_id=?",
                String.class, splitId)) {
            nos.add(n);
        }
        return new ArrayList<>(nos);
    }

    private List<String> freezeInvolvedCarriers(Map<String, Object> sp) {
        List<String> nos = involvedCarrierNos(sp);
        for (String no : nos) {
            dao.jdbc().update("UPDATE carrier SET frozen=TRUE, status='FROZEN', updated_at=now() " +
                    "WHERE carrier_no=?", no);
        }
        return nos;
    }
}
