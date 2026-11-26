package com.example.fabdispatch.seed;

import com.example.fabdispatch.auth.AuthService;
import com.example.fabdispatch.material.WaferLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 特性3 种子：补充第二位质量员与工装员账号；为历史批次补齐逐晶圆显式成员；
 * 建立题目样例 —— LOT-SPLIT-24（24 片 WF-SPLIT-01..24，序号 1..24）、
 * 原载具 CAR-SPLIT-SRC（装 24 片）与一个空载具 CAR-SPLIT-NEW-25（容量 25），整批冻结。
 * 全部幂等，可在旧库上重复启动。
 */
@Component
@Order(40)
public class MaterialSeeder implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(MaterialSeeder.class);

    private final JdbcTemplate jdbc;
    private final WaferLedger ledger;
    private final AuthService authService;

    public MaterialSeeder(JdbcTemplate jdbc, WaferLedger ledger, AuthService authService) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.authService = authService;
    }

    @Override
    public void run(String... args) {
        ensureUser("quality2", "quality123", "钱质量二", "QUALITY", "ACT-QA2");
        ensureUser("tooling", "tooling123", "孙工装扫码", "EQUIPMENT", "ACT-TOOL");

        // 历史批次补齐显式成员（旧库 / 旧种子批次）
        List<Long> lotIds = jdbc.queryForList("SELECT id FROM lot ORDER BY id", Long.class);
        int backfilled = 0;
        for (Long id : lotIds) {
            backfilled += ledger.backfillLot(id);
        }
        if (backfilled > 0) {
            log.info("为历史批次补齐显式晶圆成员 {} 片", backfilled);
        }

        ensureSplitSample();
    }

    private void ensureUser(String u, String pwd, String name, String role, String actorNo) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM app_user WHERE username=?", Integer.class, u);
        if (n != null && n > 0) {
            return;
        }
        jdbc.update("INSERT INTO app_user(username, password_hash, display_name, role, actor_no) " +
                        "VALUES (?,?,?,?,?) ON CONFLICT (username) DO NOTHING",
                u, authService.encode(pwd), name, role, actorNo);
    }

    private void ensureRecipes() {
        recipeIfAbsent("OX20", "标准氧化配方", 20);
        recipeIfAbsent("ANN30", "退火配方", 30);
    }

    private void recipeIfAbsent(String code, String name, int dur) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM recipe WHERE recipe_code=?", Integer.class, code);
        if (n != null && n > 0) {
            return;
        }
        jdbc.update("INSERT INTO recipe(recipe_code, name, duration_minutes) VALUES (?,?,?)", code, name, dur);
    }

    private Long ensureCarrier(String no, String name, int cap) {
        List<Long> ids = jdbc.queryForList("SELECT id FROM carrier WHERE carrier_no=?", Long.class, no);
        if (!ids.isEmpty()) {
            return ids.get(0);
        }
        return jdbc.queryForObject(
                "INSERT INTO carrier(carrier_no, name, capacity_wafers) VALUES (?,?,?) RETURNING id",
                Long.class, no, name, cap);
    }

    private void ensureSplitSample() {
        ensureRecipes();
        Long srcCarrier = ensureCarrier("CAR-SPLIT-SRC", "拆批原样具载具(25)", 25);
        ensureCarrier("CAR-SPLIT-NEW-25", "拆批备用空载具(容量25)", 25);

        Integer exists = jdbc.queryForObject("SELECT count(*) FROM lot WHERE lot_no='LOT-SPLIT-24'",
                Integer.class);
        if (exists != null && exists > 0) {
            return;
        }

        // 路线：seq10 OX20 -> seq20 ANN30（18 片走完 seq10 后与未动 6 片产生工序差，追平后可合）
        Long routeId = jdbc.queryForList("SELECT id FROM route WHERE route_no='RT-SPLIT-24'", Long.class)
                .stream().findFirst().orElseGet(() ->
                        jdbc.queryForObject(
                                "INSERT INTO route(route_no, product_code, name) VALUES " +
                                        "('RT-SPLIT-24','P-LOGIC-A','拆合批样例路线(氧化->退火)') RETURNING id",
                                Long.class));
        if (jdbc.queryForObject("SELECT count(*) FROM route_step WHERE route_id=?", Integer.class, routeId) == 0) {
            jdbc.update("INSERT INTO route_step(route_id, seq, step_code, step_name, required_recipe_code, " +
                    "wait_limit_minutes) VALUES (?,10,'SP-OX','氧化','OX20',1440)", routeId);
            jdbc.update("INSERT INTO route_step(route_id, seq, step_code, step_name, required_recipe_code, " +
                    "wait_limit_minutes) VALUES (?,20,'SP-AN','退火','ANN30',1440)", routeId);
        }

        Long orderId = jdbc.queryForObject(
                "INSERT INTO production_order(order_no, product_code, product_name, total_wafers) " +
                        "VALUES ('MO-SPLIT-24','P-LOGIC-A','拆批/载具/合批 24 片样例订单',24) RETURNING id",
                Long.class);

        OffsetDateTime ready = OffsetDateTime.parse("2026-11-27T09:00:00+08:00");
        Long lotId = jdbc.queryForObject(
                "INSERT INTO lot(lot_no, order_id, route_id, wafer_count, current_step_seq, " +
                        "prev_actual_end_at, wait_limit_minutes, dispatch_status, quality_state) " +
                        "VALUES ('LOT-SPLIT-24', ?, ?, 24, 10, ?, 1440, 'READY', 'FROZEN') RETURNING id",
                Long.class, orderId, routeId, ready);
        jdbc.update("UPDATE lot SET open_hold_count=1, qual_version=qual_version+1 WHERE id=?", lotId);

        // 24 片显式身份 WF-SPLIT-01..24，稳定序号 1..24
        List<String> waferNos = new ArrayList<>();
        for (int i = 1; i <= 24; i++) {
            waferNos.add(String.format("WF-SPLIT-%02d", i));
        }
        ledger.provisionForNewLot(lotId, 24, waferNos);
        jdbc.update("UPDATE wafer SET current_carrier_id=? WHERE root_lot_id=?", srcCarrier, lotId);

        var step = jdbc.queryForMap(
                "SELECT step_code, step_name FROM route_step WHERE route_id=? AND seq=10", routeId);
        jdbc.update("INSERT INTO lot_history(history_no, lot_id, attempt_no, step_seq, step_code, step_name, " +
                        "rework, status) VALUES (?, ?, 1, 10, ?, ?, FALSE, 'ENTERED')",
                "HIS-SPLIT-24-0001", lotId, step.get("step_code"), step.get("step_name"));

        String holdNo = "QH-SPLIT-24";
        jdbc.update("INSERT INTO quality_hold(hold_no, lot_id, hold_type, reason, status, created_by) " +
                        "VALUES (?, ?, 'PRE_START_FREEZE', ?, 'OPEN', '孙质量')",
                holdNo, lotId, "局部异常：18 片检测正常可拆，6 片待复检；整批先冻结等待质量决定");
        log.info("已建立特性3样例 LOT-SPLIT-24（24 片 / 原载具 CAR-SPLIT-SRC / 空载具 CAR-SPLIT-NEW-25）");
    }
}
