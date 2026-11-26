package com.example.fabdispatch.material;

import com.example.fabdispatch.common.ActorContext;
import com.example.fabdispatch.common.RequireRoles;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** 载具、晶圆身份/路径、批次成员关系与守恒核对接口。 */
@Tag(name = "12-载具/晶圆身份/成员关系与守恒")
@RestController
public class MaterialController {

    private final MaterialService material;
    private final WaferLedger ledger;
    private final com.example.fabdispatch.data.MasterDataDao dao;
    private final com.example.fabdispatch.query.QueryService queryService;

    public MaterialController(MaterialService material, WaferLedger ledger,
                              com.example.fabdispatch.data.MasterDataDao dao,
                              com.example.fabdispatch.query.QueryService queryService) {
        this.material = material;
        this.ledger = ledger;
        this.dao = dao;
        this.queryService = queryService;
    }

    // ---------------- 载具 ----------------

    @Operation(summary = "载具列表（含当前占用片数/可用位/晶圆清单）")
    @GetMapping({"/api/carriers", "/api/material/carriers", "/api/master/carriers"})
    public List<Map<String, Object>> carriers() {
        return material.carriers();
    }

    @Operation(summary = "新建载具（容量/编号可省略，默认容量 25、自动编号）")
    @RequireRoles({"ADMIN", "SCHEDULER", "EQUIPMENT"})
    @PostMapping({"/api/carriers", "/api/material/carriers", "/api/master/carriers"})
    public Map<String, Object> createCarrier(@RequestBody(required = false) Map<String, Object> body) {
        return material.createCarrier(body == null ? Map.of() : body, ActorContext.get());
    }

    @Operation(summary = "载具详情（占用/容量/晶圆）")
    @GetMapping({"/api/carriers/{carrierNo}", "/api/material/carriers/{carrierNo}",
            "/api/master/carriers/{carrierNo}"})
    public Map<String, Object> carrier(@PathVariable String carrierNo) {
        return material.carrierDetail(carrierNo);
    }

    @Operation(summary = "载具状态：body {action: enable|disable|freeze|unfreeze}")
    @RequireRoles({"ADMIN", "EQUIPMENT"})
    @PostMapping({"/api/carriers/{carrierNo}/status", "/api/material/carriers/{carrierNo}/status",
            "/api/master/carriers/{carrierNo}/status"})
    public Map<String, Object> carrierStatus(@PathVariable String carrierNo,
                                             @RequestBody(required = false) Map<String, Object> body) {
        String act = body == null ? null : (String) body.get("action");
        return material.changeStatus(carrierNo, act, ActorContext.get());
    }

    @Operation(summary = "载具启用/停用/冻结/解冻路径形式：.../disable|enable|freeze|unfreeze")
    @RequireRoles({"ADMIN", "EQUIPMENT"})
    @PostMapping({"/api/carriers/{carrierNo}/{action}", "/api/material/carriers/{carrierNo}/{action}",
            "/api/master/carriers/{carrierNo}/{action}"})
    public Map<String, Object> carrierActionPath(@PathVariable String carrierNo,
                                                 @PathVariable String action) {
        return material.changeStatus(carrierNo, action, ActorContext.get());
    }

    @Operation(summary = "载具初始上架：整批 lotNo 或指定 waferNos 放入该载具")
    @RequireRoles({"ADMIN", "EQUIPMENT"})
    @PostMapping({"/api/carriers/{carrierNo}/load", "/api/material/carriers/{carrierNo}/load",
            "/api/master/carriers/{carrierNo}/load"})
    public Map<String, Object> load(@PathVariable String carrierNo,
                                   @RequestBody(required = false) Map<String, Object> body) {
        return material.load(carrierNo, body == null ? Map.of() : body, ActorContext.get());
    }

    // ---------------- 晶圆 / 路径 ----------------

    @Operation(summary = "载具间实物交接扫码（只转移物理载具位置，不改变批次归属）")
    @RequireRoles({"ADMIN", "EQUIPMENT"})
    @PostMapping({"/api/carriers/transfer", "/api/material/transfer", "/api/wafers/transfer",
            "/api/carriers/handover"})
    public Map<String, Object> transfer(@RequestBody(required = false) Map<String, Object> body) {
        return material.transfer(body == null ? Map.of() : body, ActorContext.get());
    }

    @Operation(summary = "晶圆详情：当前唯一在用批次、唯一载具与完整路径")
    @GetMapping({"/api/wafers/{waferNo}", "/api/material/wafers/{waferNo}"})
    public Map<String, Object> wafer(@PathVariable String waferNo) {
        return material.waferDetail(waferNo);
    }

    @Operation(summary = "查询某片晶圆的逐片搬运/归属路径证据")
    @GetMapping({"/api/wafers/{waferNo}/path", "/api/wafers/{waferNo}/journey",
            "/api/material/wafers/{waferNo}/path"})
    public Map<String, Object> waferPath(@PathVariable String waferNo) {
        return material.waferPath(waferNo);
    }

    @Operation(summary = "批次内按稳定序号查晶圆路径，如 /api/lots/L/x/wafers/7/path")
    @GetMapping({"/api/lots/{lotNo}/wafers/{seq}/path", "/api/lots/{lotNo}/wafer-path/{seq}"})
    public Map<String, Object> lotWaferPath(@PathVariable String lotNo, @PathVariable String seq) {
        var lot = dao.requireLot(lotNo);
        var w = ledger.resolveToken(seq, lot.id());
        String waferNo = (String) w.get("wafer_no");
        return material.waferPath(waferNo);
    }

    // ---------------- 批次成员 / 区间 ----------------

    @Operation(summary = "批次当前显式成员、成员关系行数与压缩区间段")
    @GetMapping({"/api/lots/{lotNo}/members", "/api/lots/{lotNo}/wafers",
            "/api/material/lots/{lotNo}/members"})
    public Map<String, Object> members(@PathVariable String lotNo) {
        var lot = dao.requireLot(lotNo);
        return ledger.membershipView(lotNo, lot.id());
    }

    @Operation(summary = "批次成员压缩区间段（含段数）")
    @GetMapping({"/api/lots/{lotNo}/segments", "/api/lots/{lotNo}/member-segments"})
    public Map<String, Object> segments(@PathVariable String lotNo) {
        var lot = dao.requireLot(lotNo);
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        var segs = ledger.segments(lot.id());
        m.put("lotNo", lotNo);
        m.put("segments", segs);
        m.put("memberSegments", segs);
        m.put("ranges", ledger.ranges(lot.id()));
        m.put("segmentCount", segs.size());
        m.put("membershipRelationCount", ledger.countMembers(lot.id()));
        return m;
    }

    // ---------------- 守恒 / 交集 ----------------

    @Operation(summary = "全局成员守恒：晶圆数==成员关系行数，无多批/多载具，count 列无漂移")
    @GetMapping({"/api/material/conservation", "/api/wafers/conservation", "/api/conservation"})
    public Map<String, Object> conservation() {
        return material.conservation();
    }

    @Operation(summary = "指定批次两两成员交集（任意阶段都应为空），lotNos=L1,L2 或重复参数")
    @GetMapping({"/api/material/intersection"})
    public Map<String, Object> intersection(@RequestParam List<String> lotNos) {
        List<String> nos = lotNos.stream()
                .flatMap(s -> Arrays.stream(s.split(","))).map(String::trim)
                .filter(s -> !s.isEmpty()).distinct().toList();
        return material.intersection(nos);
    }

    @PostMapping({"/api/material/intersection"})
    public Map<String, Object> intersectionPost(@RequestBody Map<String, Object> body) {
        Object v = body == null ? null : body.get("lotNos");
        List<String> nos;
        if (v instanceof List<?> l) {
            nos = l.stream().map(String::valueOf).toList();
        } else if (v instanceof String s) {
            nos = Arrays.stream(s.split(",")).map(String::trim).toList();
        } else {
            nos = List.of();
        }
        return material.intersection(nos);
    }

    // ---------------- 订单完成量（按晶圆去重）别名 ----------------

    @Operation(summary = "订单完成量（按晶圆去重，祖先批不放大产量）")
    @GetMapping({"/api/orders/{orderNo}/wafer-completion", "/api/material/orders/{orderNo}/completion"})
    public Map<String, Object> orderCompletion(@PathVariable String orderNo) {
        return queryService.orderProgress(orderNo);
    }
}
