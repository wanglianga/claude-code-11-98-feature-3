package com.example.fabdispatch.material;

import com.example.fabdispatch.common.Ids;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 晶圆身份 / 显式成员关系 / 逐片履历的唯一写入与汇总入口。
 *
 * <p>成员表示采用“显式关系”：{@code lot_member} 中每片晶圆恰好一行，拆/退/合都在事务内
 * 重挂该行的 lot_id；{@code lot.wafer_count} 永远由当前成员行数重算。区间段只是派生压缩视图。
 */
@Component
public class WaferLedger {

    private final JdbcTemplate jdbc;
    private final Ids ids;

    public WaferLedger(JdbcTemplate jdbc, Ids ids) {
        this.jdbc = jdbc;
        this.ids = ids;
    }

    public JdbcTemplate jdbc() {
        return jdbc;
    }

    // ============================================================ 建档 / 补齐

    /**
     * 为一个全新的、尚无成员的批次建立 count 片晶圆身份与显式成员关系。
     * 根批次就是它自己，稳定序号 1..count。已存在成员时不重复建档（幂等）。
     */
    public int provisionForNewLot(long lotId, int count, List<String> explicitWaferNos) {
        Integer existing = jdbc.queryForObject(
                "SELECT count(*) FROM lot_member WHERE lot_id=?", Integer.class, lotId);
        if (existing != null && existing > 0) {
            return existing;
        }
        String lotNo = jdbc.queryForObject("SELECT lot_no FROM lot WHERE id=?", String.class, lotId);
        String product = lotProduct(lotId);
        int made = 0;
        for (int i = 1; i <= count; i++) {
            String waferNo;
            if (explicitWaferNos != null && i - 1 < explicitWaferNos.size()
                    && explicitWaferNos.get(i - 1) != null && !explicitWaferNos.get(i - 1).isBlank()) {
                waferNo = explicitWaferNos.get(i - 1).trim();
            } else {
                waferNo = "WF-" + lotNo + "-" + String.format("%03d", i);
            }
            Long waferId = insertWafer(waferNo, lotId, lotNo, i, product, null);
            jdbc.update("INSERT INTO lot_member(lot_id, wafer_id, member_seq) VALUES (?,?,?)",
                    lotId, waferId, i);
            journey(waferId, "CREATED", null, lotNo, null, null,
                    "LOT", lotNo, null, "SYSTEM", "晶圆建档并归属批次");
            made++;
        }
        recomputeLotCount(lotId);
        return made;
    }

    /** 对历史遗留“只有 wafer_count、没有显式成员”的批次做一次性补齐。 */
    public int backfillLot(long lotId) {
        Integer members = jdbc.queryForObject(
                "SELECT count(*) FROM lot_member WHERE lot_id=?", Integer.class, lotId);
        if (members != null && members > 0) {
            return 0;
        }
        Integer wc = jdbc.queryForObject("SELECT wafer_count FROM lot WHERE id=?", Integer.class, lotId);
        int count = wc == null ? 0 : Math.max(wc, 0);
        if (count == 0) {
            return 0;
        }
        return provisionForNewLot(lotId, count, null);
    }

    private Long insertWafer(String waferNo, long rootLotId, String rootLotNo, int seq,
                             String product, Long carrierId) {
        return jdbc.queryForObject(
                "INSERT INTO wafer(wafer_no, root_lot_id, root_lot_no, seq_no, product_code, " +
                        "current_carrier_id) VALUES (?,?,?,?,?,?) RETURNING id",
                Long.class, waferNo, rootLotId, rootLotNo, seq, product, carrierId);
    }

    private String lotProduct(long lotId) {
        List<String> p = jdbc.queryForList(
                "SELECT o.product_code FROM lot l LEFT JOIN production_order o ON o.id=l.order_id " +
                        "WHERE l.id=?", String.class, lotId);
        return p.isEmpty() ? null : p.get(0);
    }

    // ============================================================ 计数（以当前成员为准）

    public int countMembers(long lotId) {
        Integer c = jdbc.queryForObject(
                "SELECT count(*) FROM lot_member WHERE lot_id=?", Integer.class, lotId);
        return c == null ? 0 : c;
    }

    /** 用当前显式成员数重算并回写 lot.wafer_count —— 批次片数的唯一权威来源。 */
    public int recomputeLotCount(long lotId) {
        int c = countMembers(lotId);
        jdbc.update("UPDATE lot SET wafer_count=?, updated_at=now() WHERE id=?", c, lotId);
        return c;
    }

    // ============================================================ 成员 / 区间视图

    public List<Map<String, Object>> memberRows(long lotId) {
        return jdbc.queryForList(
                "SELECT w.id AS \"waferId\", w.wafer_no AS \"waferNo\", w.seq_no AS \"seqNo\", " +
                        "w.root_lot_no AS \"rootLotNo\", w.root_lot_id AS \"rootLotId\", " +
                        "w.quality_state AS \"qualityState\", w.status, " +
                        "c.carrier_no AS \"carrierNo\", lm.member_seq AS \"memberSeq\" " +
                        "FROM lot_member lm JOIN wafer w ON w.id=lm.wafer_id " +
                        "LEFT JOIN carrier c ON c.id=w.current_carrier_id " +
                        "WHERE lm.lot_id=? ORDER BY w.root_lot_id, w.seq_no, w.id", lotId);
    }

    public List<String> waferNos(long lotId) {
        return jdbc.queryForList(
                "SELECT w.wafer_no FROM lot_member lm JOIN wafer w ON w.id=lm.wafer_id " +
                        "WHERE lm.lot_id=? ORDER BY w.root_lot_id, w.seq_no, w.id",
                String.class, lotId);
    }

    public List<Integer> waferSeqs(long lotId) {
        return jdbc.queryForList(
                "SELECT w.seq_no FROM lot_member lm JOIN wafer w ON w.id=lm.wafer_id " +
                        "WHERE lm.lot_id=? ORDER BY w.root_lot_id, w.seq_no, w.id",
                Integer.class, lotId);
    }

    /**
     * 把当前成员按“根批次 + 连续稳定序号”压缩成互不交叠的区间段。
     * 关键：分段键包含 root_lot_no，跨来源批即使序号相邻/相同也绝不并入同一段。
     */
    public List<Map<String, Object>> segments(long lotId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT w.root_lot_no AS root, w.seq_no AS seq " +
                        "FROM lot_member lm JOIN wafer w ON w.id=lm.wafer_id " +
                        "WHERE lm.lot_id=? ORDER BY w.root_lot_id, w.seq_no", lotId);
        List<Map<String, Object>> segs = new ArrayList<>();
        String root = null;
        int from = 0, prev = 0;
        for (Map<String, Object> r : rows) {
            String rt = String.valueOf(r.get("root"));
            int seq = ((Number) r.get("seq")).intValue();
            if (root == null || !root.equals(rt) || seq != prev + 1) {
                if (root != null) {
                    segs.add(seg(root, from, prev));
                }
                root = rt;
                from = seq;
            }
            prev = seq;
        }
        if (root != null) {
            segs.add(seg(root, from, prev));
        }
        return segs;
    }

    private Map<String, Object> seg(String root, int from, int to) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("rootLotNo", root);
        m.put("fromSeq", from);
        m.put("toSeq", to);
        m.put("length", to - from + 1);
        m.put("range", List.of(from, to));
        return m;
    }

    /** 单一根批次样例下的纯 [from,to] 区间列表，便于直接核对 [1,18]/[19,24]/[1,6]+[8,18]。 */
    public List<List<Integer>> ranges(long lotId) {
        List<List<Integer>> out = new ArrayList<>();
        for (Map<String, Object> s : segments(lotId)) {
            @SuppressWarnings("unchecked")
            List<Integer> range = (List<Integer>) s.get("range");
            out.add(range);
        }
        return out;
    }

    public List<String> carrierNosOfLot(long lotId) {
        return jdbc.queryForList(
                "SELECT DISTINCT c.carrier_no FROM lot_member lm " +
                        "JOIN wafer w ON w.id=lm.wafer_id " +
                        "JOIN carrier c ON c.id=w.current_carrier_id " +
                        "WHERE lm.lot_id=? ORDER BY 1", String.class, lotId);
    }

    public Map<String, Object> membershipView(String lotNo, long lotId) {
        List<Map<String, Object>> members = memberRows(lotId);
        List<Map<String, Object>> segs = segments(lotId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("lotNo", lotNo);
        m.put("memberCount", members.size());
        // 显式关系表示：当前该批拥有的 lot_member 行数（= 片数）
        m.put("membershipRelationCount", members.size());
        m.put("waferCount", members.size());
        m.put("waferNos", members.stream().map(x -> x.get("waferNo")).toList());
        m.put("waferSeqs", members.stream().map(x -> x.get("seqNo")).toList());
        m.put("carrierNos", carrierNosOfLot(lotId));
        m.put("segments", segs);
        m.put("memberSegments", segs);
        m.put("ranges", ranges(lotId));
        m.put("segmentCount", segs.size());
        return m;
    }

    // ============================================================ 晶圆查询 / 路径

    public Map<String, Object> requireWafer(String waferNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT w.*, c.carrier_no AS \"carrierNo\" FROM wafer w " +
                        "LEFT JOIN carrier c ON c.id=w.current_carrier_id WHERE w.wafer_no=?", waferNo);
        if (rows.isEmpty()) {
            throw com.example.fabdispatch.common.ApiException.notFound(
                    "WAFER_NOT_FOUND", "晶圆不存在: " + waferNo);
        }
        return rows.get(0);
    }

    /** 数字序号在指定根批次上下文内解析为晶圆；非数字按全局唯一 wafer_no 解析。 */
    public Map<String, Object> resolveToken(String token, Long rootLotId) {
        if (token == null || token.isBlank()) {
            throw com.example.fabdispatch.common.ApiException.badRequest(
                    "WAFER_REQUIRED", "必须提供晶圆编号 waferNo 或稳定序号 seq");
        }
        String t = token.trim();
        if (t.matches("-?\\d+")) {
            int seq = Integer.parseInt(t);
            List<Map<String, Object>> rows;
            if (rootLotId != null) {
                rows = jdbc.queryForList("SELECT * FROM wafer WHERE root_lot_id=? AND seq_no=?",
                        rootLotId, seq);
            } else {
                rows = jdbc.queryForList("SELECT * FROM wafer WHERE seq_no=? ORDER BY id", seq);
            }
            if (rows.isEmpty()) {
                throw com.example.fabdispatch.common.ApiException.notFound(
                        "WAFER_SEQ_NOT_FOUND", "根批次内不存在序号 " + seq + " 的晶圆");
            }
            if (rows.size() > 1) {
                throw com.example.fabdispatch.common.ApiException.badRequest(
                        "WAFER_SEQ_AMBIGUOUS", "序号 " + seq + " 跨多个来源批重复，请改用全局 waferNo");
            }
            return rows.get(0);
        }
        return requireWafer(t);
    }

    public List<Map<String, Object>> path(long waferId) {
        return jdbc.queryForList(
                "SELECT event_no AS \"eventNo\", event_type AS \"eventType\", " +
                        "from_lot_no AS \"fromLotNo\", to_lot_no AS \"toLotNo\", " +
                        "from_carrier_no AS \"fromCarrierNo\", to_carrier_no AS \"toCarrierNo\", " +
                        "ref_type AS \"refType\", ref_no AS \"refNo\", scan_no AS \"scanNo\", " +
                        "actor_name AS \"actorName\", note, created_at AS \"createdAt\" " +
                        "FROM wafer_journey_event WHERE wafer_id=? ORDER BY id", waferId);
    }

    // ============================================================ 逐片履历 / 订单去重

    public String journey(long waferId, String type, String fromLot, String toLot,
                          String fromCarrier, String toCarrier, String refType, String refNo,
                          String scanNo, String actor, String note) {
        String eventNo = ids.next("WJE");
        jdbc.update("INSERT INTO wafer_journey_event(event_no, wafer_id, event_type, from_lot_no, " +
                        "to_lot_no, from_carrier_no, to_carrier_no, ref_type, ref_no, scan_no, " +
                        "actor_name, note) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)",
                eventNo, waferId, type, fromLot, toLot, fromCarrier, toCarrier,
                refType, refNo, scanNo, actor, note);
        return eventNo;
    }

    /** 某批完成一道工序：为当前每位成员追加逐片工序证据。 */
    public void recordStepCompletionForMembers(long lotId, int stepSeq, String receiptNo,
                                               OffsetDateTime when) {
        Long orderId = jdbc.queryForObject("SELECT order_id FROM lot WHERE id=?", Long.class, lotId);
        List<Long> waferIds = jdbc.queryForList(
                "SELECT wafer_id FROM lot_member WHERE lot_id=? ORDER BY wafer_id", Long.class, lotId);
        for (Long wid : waferIds) {
            jdbc.update("INSERT INTO wafer_step_completion(wafer_id, order_id, step_seq, lot_id, " +
                            "receipt_no, completed_at) VALUES (?,?,?,?,?,?)",
                    wid, orderId, stepSeq, lotId, receiptNo,
                    java.sql.Timestamp.from((when == null ? OffsetDateTime.now() : when).toInstant()));
        }
    }

    /** 批次走完路线（COMPLETED）：当前每位成员记一次订单完工，(order,wafer) 唯一去重。 */
    public int markOrderCompletedForLot(long lotId, String lotNo, OffsetDateTime when) {
        Long orderId = jdbc.queryForObject("SELECT order_id FROM lot WHERE id=?", Long.class, lotId);
        if (orderId == null) {
            return 0;
        }
        List<Long> waferIds = jdbc.queryForList(
                "SELECT wafer_id FROM lot_member WHERE lot_id=? ORDER BY wafer_id", Long.class, lotId);
        int n = 0;
        var ts = java.sql.Timestamp.from((when == null ? OffsetDateTime.now() : when).toInstant());
        for (Long wid : waferIds) {
            int inserted = jdbc.update(
                    "INSERT INTO order_wafer_completion(order_id, wafer_id, lot_no, completed_at) " +
                            "VALUES (?,?,?,?) ON CONFLICT (order_id, wafer_id) DO NOTHING",
                    orderId, wid, lotNo, ts);
            if (inserted > 0) {
                n++;
                jdbc.update("UPDATE wafer SET completed_order_id=? WHERE id=? " +
                        "AND completed_order_id IS NULL", orderId, wid);
            }
        }
        return n;
    }

    public int completedWaferCount(long orderId) {
        Integer c = jdbc.queryForObject(
                "SELECT count(*) FROM order_wafer_completion WHERE order_id=?", Integer.class, orderId);
        return c == null ? 0 : c;
    }

    /** 订单物理晶圆总数：经“当前成员 -> 当前批次 -> 订单”去重计数（祖先批已无成员，不计）。 */
    public int distinctOrderWafers(long orderId) {
        Integer c = jdbc.queryForObject(
                "SELECT count(DISTINCT lm.wafer_id) FROM lot_member lm " +
                        "JOIN lot l ON l.id=lm.lot_id WHERE l.order_id=?", Integer.class, orderId);
        return c == null ? 0 : c;
    }
}
