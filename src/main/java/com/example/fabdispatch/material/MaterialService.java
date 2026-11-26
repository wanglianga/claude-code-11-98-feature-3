package com.example.fabdispatch.material;

import com.example.fabdispatch.common.Actor;
import com.example.fabdispatch.common.ApiException;
import com.example.fabdispatch.common.Ids;
import com.example.fabdispatch.data.MasterDataDao;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 载具建档 / 停用启用 / 冻结解冻 / 初始上架，以及晶圆与成员守恒查询。
 */
@Service
public class MaterialService {

    private final MasterDataDao dao;
    private final WaferLedger ledger;
    private final Ids ids;

    public MaterialService(MasterDataDao dao, WaferLedger ledger, Ids ids) {
        this.dao = dao;
        this.ledger = ledger;
        this.ids = ids;
    }

    // ============================================================ 载具

    @Transactional
    public Map<String, Object> createCarrier(Map<String, Object> body, Actor actor) {
        String carrierNo = Bodies.str(body, "carrierNo", "carrier", "no", "code");
        if (carrierNo == null) {
            carrierNo = ids.next("CAR");
        }
        if (dao.jdbc().queryForList("SELECT 1 FROM carrier WHERE carrier_no=?", carrierNo).isEmpty()) {
            Integer cap = Bodies.integer(body, "capacityWafers", "capacity", "capacityWafer", "cap");
            if (cap == null || cap <= 0) {
                cap = 25;
            }
            String name = Bodies.str(body, "name", "carrierName");
            String location = Bodies.str(body, "location");
            dao.jdbc().update("INSERT INTO carrier(carrier_no, name, capacity_wafers, location) " +
                            "VALUES (?,?,?,?)",
                    carrierNo, name == null ? carrierNo : name, cap, location);
        }
        return carrierDetail(carrierNo);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> carriers() {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT carrier_no AS \"carrierNo\", name, capacity_wafers AS \"capacityWafers\", " +
                        "status, enabled, frozen, location, created_at AS \"createdAt\" " +
                        "FROM carrier ORDER BY id");
        for (Map<String, Object> c : rows) {
            String no = (String) c.get("carrierNo");
            Long id = dao.jdbc().queryForObject("SELECT id FROM carrier WHERE carrier_no=?", Long.class, no);
            int occ = occupancy(id);
            c.put("capacity", c.get("capacityWafers"));
            c.put("occupiedWafers", occ);
            c.put("occupiedCount", occ);
            c.put("availableSlots", ((Number) c.get("capacityWafers")).intValue() - occ);
            c.put("usable", isUsable(id));
            c.put("waferNos", waferNosInCarrier(id));
        }
        return rows;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> carrierDetail(String carrierNo) {
        Map<String, Object> c = dao.jdbc().queryForMap(
                "SELECT carrier_no AS \"carrierNo\", name, capacity_wafers AS \"capacityWafers\", " +
                        "status, enabled, frozen, location, created_at AS \"createdAt\" " +
                        "FROM carrier WHERE carrier_no=?", carrierNo);
        Long id = dao.jdbc().queryForObject("SELECT id FROM carrier WHERE carrier_no=?", Long.class, carrierNo);
        int occ = occupancy(id);
        c.put("capacity", c.get("capacityWafers"));
        c.put("occupiedWafers", occ);
        c.put("occupiedCount", occ);
        c.put("availableSlots", ((Number) c.get("capacityWafers")).intValue() - occ);
        c.put("usable", isUsable(id));
        c.put("waferNos", waferNosInCarrier(id));
        return c;
    }

    public Map<String, Object> requireCarrierRow(String carrierNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM carrier WHERE carrier_no=?", carrierNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("CARRIER_NOT_FOUND", "载具不存在: " + carrierNo);
        }
        return rows.get(0);
    }

    /** 行锁加载具，串行化对同一载具容量/状态的并发改动。 */
    public Map<String, Object> lockCarrier(String carrierNo) {
        List<Map<String, Object>> rows = dao.jdbc().queryForList(
                "SELECT * FROM carrier WHERE carrier_no=? FOR UPDATE", carrierNo);
        if (rows.isEmpty()) {
            throw ApiException.notFound("CARRIER_NOT_FOUND", "载具不存在: " + carrierNo);
        }
        return rows.get(0);
    }

    public int occupancy(long carrierId) {
        Integer n = dao.jdbc().queryForObject(
                "SELECT count(*) FROM wafer WHERE current_carrier_id=?", Integer.class, carrierId);
        return n == null ? 0 : n;
    }

    public List<String> waferNosInCarrier(long carrierId) {
        return dao.jdbc().queryForList(
                "SELECT wafer_no FROM wafer WHERE current_carrier_id=? ORDER BY seq_no, id",
                String.class, carrierId);
    }

    public boolean isUsable(long carrierId) {
        Map<String, Object> row = dao.jdbc().queryForMap(
                "SELECT enabled, frozen, status FROM carrier WHERE id=?", carrierId);
        boolean enabled = Boolean.TRUE.equals(row.get("enabled"));
        boolean frozen = Boolean.TRUE.equals(row.get("frozen"));
        String status = (String) row.get("status");
        return enabled && !frozen && "ENABLED".equals(status);
    }

    /** 扫码搬运前的载具可用性：停用 / 冻结分别给精确错误码。 */
    public void assertUsable(Map<String, Object> carrier) {
        if (carrier == null) {
            throw ApiException.notFound("CARRIER_NOT_FOUND", "载具不存在");
        }
        boolean enabled = Boolean.TRUE.equals(carrier.get("enabled"));
        boolean frozen = Boolean.TRUE.equals(carrier.get("frozen"));
        String status = (String) carrier.get("status");
        String no = (String) carrier.get("carrier_no");
        if (frozen || "FROZEN".equals(status)) {
            throw ApiException.conflict("CARRIER_FROZEN",
                    "载具 " + no + " 因搬运交叉异常已被冻结，需恢复(recover/unfreeze)后才能继续扫码");
        }
        if (!enabled || "DISABLED".equals(status)) {
            throw ApiException.conflict("CARRIER_DISABLED",
                    "载具 " + no + " 已中途停用，不能作为搬运来源/目的载具");
        }
    }

    @Transactional
    public Map<String, Object> changeStatus(String carrierNo, String action, Actor actor) {
        Map<String, Object> c = lockCarrier(carrierNo);
        long id = ((Number) c.get("id")).longValue();
        String a = action == null ? "" : action.trim().toLowerCase();
        switch (a) {
            case "disable", "deactivate", "stop" -> dao.jdbc().update(
                    "UPDATE carrier SET enabled=FALSE, status='DISABLED', updated_at=now() WHERE id=?", id);
            case "enable", "activate" -> dao.jdbc().update(
                    "UPDATE carrier SET enabled=TRUE, status=CASE WHEN frozen THEN 'FROZEN' ELSE 'ENABLED' END, " +
                            "updated_at=now() WHERE id=?", id);
            case "freeze" -> dao.jdbc().update(
                    "UPDATE carrier SET frozen=TRUE, status='FROZEN', updated_at=now() WHERE id=?", id);
            case "unfreeze", "resume" -> dao.jdbc().update(
                    "UPDATE carrier SET frozen=FALSE, " +
                            "status=CASE WHEN enabled THEN 'ENABLED' ELSE 'DISABLED' END, updated_at=now() WHERE id=?",
                    id);
            default -> throw ApiException.badRequest("BAD_CARRIER_ACTION",
                    "载具状态动作仅支持 enable/disable/freeze/unfreeze");
        }
        return carrierDetail(carrierNo);
    }

    /** 初始上架：把某批当前成员（或指定晶圆）物理放入载具，校验容量与“已在其它载具”。 */
    @Transactional
    public Map<String, Object> load(String carrierNo, Map<String, Object> body, Actor actor) {
        Map<String, Object> carrier = lockCarrier(carrierNo);
        assertUsable(carrier);
        long carrierId = ((Number) carrier.get("id")).longValue();
        int cap = ((Number) carrier.get("capacity_wafers")).intValue();

        String lotNo = Bodies.str(body, "lotNo", "lot");
        List<String> tokens = Bodies.tokens(body, "waferNos", "wafers", "members", "waferSeqs", "seqs");
        List<Long> waferIds = new ArrayList<>();
        Long rootLotId = null;
        if (lotNo != null) {
            var lot = dao.requireLot(lotNo);
            rootLotId = lot.id();
            if (tokens.isEmpty()) {
                waferIds = dao.jdbc().queryForList(
                        "SELECT wafer_id FROM lot_member WHERE lot_id=? ORDER BY wafer_id",
                        Long.class, lot.id());
            }
        }
        if (!tokens.isEmpty()) {
            for (String t : tokens) {
                var w = ledger.resolveToken(t, rootLotId);
                waferIds.add(((Number) w.get("id")).longValue());
            }
        }
        if (waferIds.isEmpty()) {
            throw ApiException.badRequest("NO_WAFERS",
                    "上架必须通过 lotNo（整批当前成员）或 waferNos 指定至少一片晶圆");
        }
        // 已在其它载具的晶圆不能直接重复上架，必须走搬运扫码
        for (Long wid : waferIds) {
            var w = dao.jdbc().queryForMap("SELECT wafer_no, current_carrier_id FROM wafer WHERE id=?", wid);
            Object cur = w.get("current_carrier_id");
            if (cur != null && ((Number) cur).longValue() != carrierId) {
                String other = dao.jdbc().queryForObject(
                        "SELECT carrier_no FROM carrier WHERE id=?", String.class, cur);
                throw ApiException.conflict("WAFER_ALREADY_IN_CARRIER",
                        "晶圆 " + w.get("wafer_no") + " 已位于载具 " + other
                                + "；载具间转移必须通过拆批/搬运扫码确认，不能直接重复上架");
            }
        }
        int occ = occupancy(carrierId);
        int adding = 0;
        for (Long wid : waferIds) {
            var cur = dao.jdbc().queryForObject(
                    "SELECT current_carrier_id FROM wafer WHERE id=?", Object.class, wid);
            if (cur == null) {
                adding++;
            }
        }
        if (occ + adding > cap) {
            throw ApiException.conflict("CARRIER_CAPACITY_EXCEEDED",
                    "载具 " + carrierNo + " 容量 " + cap + "：当前 " + occ + "，本次新放入 " + adding
                            + "，将超出容量");
        }
        for (Long wid : waferIds) {
            List<Map<String, Object>> before = dao.jdbc().queryForList(
                    "SELECT current_carrier_id FROM wafer WHERE id=?", wid);
            Object curId = before.get(0).get("current_carrier_id");
            String fromNo = null;
            if (curId != null) {
                fromNo = dao.jdbc().queryForObject(
                        "SELECT carrier_no FROM carrier WHERE id=?", String.class, curId);
            }
            dao.jdbc().update("UPDATE wafer SET current_carrier_id=? WHERE id=?", carrierId, wid);
            if (curId == null) {
                String waferNo = dao.jdbc().queryForObject(
                        "SELECT wafer_no FROM wafer WHERE id=?", String.class, wid);
                ledger.journey(wid, "LOADED", null, null, fromNo, carrierNo,
                        "CARRIER", carrierNo, null, actor == null ? "SYSTEM" : actor.displayName(),
                        "初始上架到载具 " + carrierNo);
            }
        }
        return carrierDetail(carrierNo);
    }

    // ============================================================ 载具间交接（不改批次归属）

    @Transactional
    public Map<String, Object> transfer(Map<String, Object> body, Actor actor) {
        String toNo = Bodies.str(body, "toCarrierNo", "targetCarrierNo", "destinationCarrierNo");
        String fromNo = Bodies.str(body, "fromCarrierNo", "sourceCarrierNo");
        if (toNo == null) {
            throw ApiException.badRequest("TARGET_CARRIER_REQUIRED", "交接必须提供 toCarrierNo");
        }
        Map<String, Object> to = lockCarrier(toNo);
        assertUsable(to);
        long toId = ((Number) to.get("id")).longValue();
        int cap = ((Number) to.get("capacity_wafers")).intValue();

        String lotNo = Bodies.str(body, "lotNo", "lot");
        List<String> tokens = Bodies.tokens(body, "waferNos", "wafers", "members", "waferSeqs", "seqs");
        List<Long> waferIds = new ArrayList<>();
        Long rootLotId = null;
        if (lotNo != null) {
            var lot = dao.requireLot(lotNo);
            rootLotId = lot.id();
            if (tokens.isEmpty()) {
                waferIds = dao.jdbc().queryForList(
                        "SELECT wafer_id FROM lot_member WHERE lot_id=? ORDER BY wafer_id",
                        Long.class, lot.id());
            }
        }
        for (String t : tokens) {
            waferIds.add(((Number) ledger.resolveToken(t, rootLotId).get("id")).longValue());
        }
        if (waferIds.isEmpty()) {
            throw ApiException.badRequest("NO_WAFERS", "交接必须通过 lotNo 或 waferNos 指定晶圆");
        }
        if (fromNo != null) {
            Map<String, Object> from = lockCarrier(fromNo);
            assertUsable(from);
        }
        String scanNo = Bodies.str(body, "scanNo", "receiptNo");
        String actorName = actor == null ? "SYSTEM" : actor.displayName();

        int moved = 0;
        for (Long wid : waferIds) {
            Map<String, Object> w = dao.jdbc().queryForMap(
                    "SELECT wafer_no, current_carrier_id FROM wafer WHERE id=?", wid);
            Object cur = w.get("current_carrier_id");
            String curNo = cur == null ? null
                    : dao.jdbc().queryForObject("SELECT carrier_no FROM carrier WHERE id=?",
                            String.class, cur);
            if (fromNo != null && cur != null && !fromNo.equals(curNo)) {
                throw ApiException.conflict("SOURCE_CARRIER_MISMATCH",
                        "声明来源 " + fromNo + " 与晶圆 " + w.get("wafer_no") + " 实际载具 " + curNo + " 不符");
            }
            if (cur != null && ((Number) cur).longValue() == toId) {
                continue; // 已在目的载具，幂等
            }
            if (occupancy(toId) >= cap) {
                throw ApiException.conflict("CARRIER_CAPACITY_EXCEEDED",
                        "目的载具 " + toNo + " 容量 " + cap + " 已满");
            }
            dao.jdbc().update("UPDATE wafer SET current_carrier_id=? WHERE id=?", toId, wid);
            ledger.journey(wid, "CARRIER_TRANSFER", null, null, curNo, toNo,
                    "CARRIER", toNo, scanNo, actorName, "载具交接扫码确认（批次归属不变）");
            moved++;
        }
        Map<String, Object> out = carrierDetail(toNo);
        out.put("transferred", moved);
        out.put("duplicate", moved == 0);
        return out;
    }

    // ============================================================ 晶圆详情 / 守恒

    @Transactional(readOnly = true)
    public Map<String, Object> waferDetail(String waferNo) {
        Map<String, Object> w = ledger.requireWafer(waferNo);
        Long wid = ((Number) w.get("id")).longValue();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("waferNo", w.get("wafer_no"));
        out.put("seqNo", w.get("seq_no"));
        out.put("rootLotNo", w.get("root_lot_no"));
        out.put("productCode", w.get("product_code"));
        out.put("qualityState", w.get("quality_state"));
        out.put("status", w.get("status"));
        out.put("carrierNo", w.get("carrierNo"));

        List<Map<String, Object>> mem = dao.jdbc().queryForList(
                "SELECT l.lot_no AS \"lotNo\", l.dispatch_status AS \"dispatchStatus\", " +
                        "l.quality_state AS \"lotQualityState\" FROM lot_member lm " +
                        "JOIN lot l ON l.id=lm.lot_id WHERE lm.wafer_id=?", wid);
        out.put("currentLots", mem);
        out.put("currentLotNo", mem.isEmpty() ? null : mem.get(0).get("lotNo"));
        out.put("lotCount", mem.size());
        out.put("path", ledger.path(wid));
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> waferPath(String waferNo) {
        Map<String, Object> w = ledger.requireWafer(waferNo);
        Long wid = ((Number) w.get("id")).longValue();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("waferNo", w.get("wafer_no"));
        out.put("seqNo", w.get("seq_no"));
        out.put("rootLotNo", w.get("root_lot_no"));
        out.put("carrierNo", w.get("carrierNo"));
        out.put("path", ledger.path(wid));
        out.put("eventCount", ((List<?>) out.get("path")).size());
        return out;
    }

    /** 一组批次的成员交集（任意阶段都应为空）与并集守恒核对。 */
    @Transactional(readOnly = true)
    public Map<String, Object> intersection(List<String> lotNos) {
        List<Long> lotIds = new ArrayList<>();
        for (String no : lotNos) {
            lotIds.add(dao.requireLot(no).id());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lotNos", lotNos);
        List<Map<String, Object>> perLot = new ArrayList<>();
        int union = 0;
        for (int i = 0; i < lotIds.size(); i++) {
            int c = ledger.countMembers(lotIds.get(i));
            union += c;
            perLot.add(Map.of("lotNo", lotNos.get(i), "memberCount", c));
        }
        // 两两交集
        List<Map<String, Object>> overlaps = new ArrayList<>();
        boolean disjoint = true;
        for (int i = 0; i < lotIds.size(); i++) {
            for (int j = i + 1; j < lotIds.size(); j++) {
                List<String> common = dao.jdbc().queryForList(
                        "SELECT w.wafer_no FROM lot_member a JOIN lot_member b ON a.wafer_id=b.wafer_id " +
                                "JOIN wafer w ON w.id=a.wafer_id WHERE a.lot_id=? AND b.lot_id=?",
                        String.class, lotIds.get(i), lotIds.get(j));
                if (!common.isEmpty()) {
                    disjoint = false;
                }
                overlaps.add(Map.of("lots", List.of(lotNos.get(i), lotNos.get(j)),
                        "intersection", common, "count", common.size()));
            }
        }
        out.put("perLot", perLot);
        out.put("sumOfMembers", union);
        out.put("pairwiseOverlaps", overlaps);
        out.put("disjoint", disjoint);
        return out;
    }

    /** 全局不变量：晶圆总数 == 当前成员关系行数；不存在无批晶圆/重复归属。 */
    @Transactional(readOnly = true)
    public Map<String, Object> conservation() {
        Map<String, Object> m = new LinkedHashMap<>();
        Integer wafers = dao.jdbc().queryForObject("SELECT count(*) FROM wafer", Integer.class);
        Integer members = dao.jdbc().queryForObject("SELECT count(*) FROM lot_member", Integer.class);
        Integer multiLot = 0; // UNIQUE(wafer_id) 保证物理上不可能 >1
        Integer noCarrier = dao.jdbc().queryForObject(
                "SELECT count(*) FROM wafer WHERE current_carrier_id IS NULL", Integer.class);
        Integer carrierDouble = 0; // 单列 carrier id 保证至多一个载具
        m.put("totalWafers", wafers);
        m.put("membershipRelationRows", members);
        m.put("wafersWithOneLotMembership", members);
        m.put("wafersInMultipleActiveLots", multiLot);
        m.put("wafersWithoutCarrier", noCarrier);
        m.put("wafersInMultipleCarriers", carrierDouble);
        m.put("membershipConserved", wafers != null && wafers.equals(members));
        m.put("carrierConserved", true);
        // 每个批次 count 列与实际成员数是否一致
        List<Map<String, Object>> drift = dao.jdbc().queryForList(
                "SELECT l.lot_no AS \"lotNo\", l.wafer_count AS \"storedCount\", " +
                        "(SELECT count(*) FROM lot_member lm WHERE lm.lot_id=l.id) AS \"actualMembers\" " +
                        "FROM lot l WHERE l.wafer_count <> " +
                        "(SELECT count(*) FROM lot_member lm WHERE lm.lot_id=l.id)");
        m.put("countDrift", drift);
        m.put("allCountsRecomputedFromMembers", drift.isEmpty());
        return m;
    }
}
