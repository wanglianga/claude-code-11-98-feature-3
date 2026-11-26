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

import java.util.List;
import java.util.Map;

/**
 * 实物拆批接口。同一组能力给出常见路径别名（/api/splits、/api/quality/splits、
 * /api/lot-splits、/api/split-applications），请求体对常见字段名宽松兼容。
 */
@Tag(name = "10-实物拆批（申请/批准/扫码搬运/取消/退回）")
@RestController
public class SplitController {

    private final SplitService splitService;

    public SplitController(SplitService splitService) {
        this.splitService = splitService;
    }

    @Operation(summary = "质量员划定可拆成员并批准去向（/api/splits 默认即批准；/api/split-applications 默认仅申请）")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping({"/api/splits", "/api/quality/splits", "/api/lot-splits",
            "/api/material/splits", "/api/split-applications"})
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body,
                                      jakarta.servlet.http.HttpServletRequest req) {
        boolean applicationResource = req.getRequestURI().contains("split-applications");
        return splitService.create(body == null ? Map.of() : body, ActorContext.get(), !applicationResource);
    }

    @Operation(summary = "以批次为父批发起拆批：POST /api/lots/{lotNo}/split(s) 或 /api/quality/lots/{lotNo}/splits")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping({"/api/lots/{lotNo}/split", "/api/lots/{lotNo}/splits",
            "/api/quality/lots/{lotNo}/split", "/api/quality/lots/{lotNo}/splits"})
    public Map<String, Object> createForLot(@PathVariable String lotNo,
                                            @RequestBody(required = false) Map<String, Object> body,
                                            jakarta.servlet.http.HttpServletRequest req) {
        Map<String, Object> b = new java.util.LinkedHashMap<>(body == null ? Map.of() : body);
        b.putIfAbsent("parentLotNo", lotNo);
        boolean draft = req.getRequestURI().endsWith("/split-applications");
        return splitService.create(b, ActorContext.get(), !draft);
    }

    @Operation(summary = "拆批单列表（可按 status 过滤）")
    @GetMapping({"/api/splits", "/api/quality/splits", "/api/split-applications"})
    public List<Map<String, Object>> list(@RequestParam(required = false) String status) {
        return splitService.list(status);
    }

    @Operation(summary = "拆批单详情：计划/已确认成员、父子批成员关系与区间")
    @GetMapping({"/api/splits/{splitNo}", "/api/quality/splits/{splitNo}",
            "/api/split-applications/{splitNo}"})
    public Map<String, Object> detail(@PathVariable String splitNo) {
        return splitService.detail(splitNo);
    }

    @Operation(summary = "查询某批次作为父批或子批的全部拆批记录（父批保留拆分记录）")
    @GetMapping({"/api/lots/{lotNo}/splits", "/api/quality/lots/{lotNo}/splits"})
    public List<Map<String, Object>> forLot(@PathVariable String lotNo) {
        return splitService.listForLot(lotNo);
    }

    @Operation(summary = "批准拆批申请（幂等：已批准返回 duplicate=true）")
    @RequireRoles({"QUALITY", "ADMIN"})
    @PostMapping({"/api/splits/{splitNo}/approve", "/api/quality/splits/{splitNo}/approve",
            "/api/split-applications/{splitNo}/approve", "/api/splits/{splitNo}/approval"})
    public Map<String, Object> approve(@PathVariable String splitNo,
                                       @RequestBody(required = false) Map<String, Object> body) {
        return splitService.approve(splitNo, body, ActorContext.get());
    }

    @Operation(summary = "工装员扫码确认实际搬运（单片 waferNo/seq，或批量；重复扫码幂等不重复计片）")
    @RequireRoles({"EQUIPMENT", "ADMIN"})
    @PostMapping({"/api/splits/{splitNo}/scan", "/api/splits/{splitNo}/scans",
            "/api/splits/{splitNo}/confirm", "/api/splits/{splitNo}/confirm-move",
            "/api/splits/{splitNo}/move", "/api/splits/{splitNo}/scan-confirm",
            "/api/splits/{splitNo}/wafer-scan", "/api/quality/splits/{splitNo}/scan",
            "/api/material/splits/{splitNo}/scan",
            "/api/split-applications/{splitNo}/scan"})
    public Map<String, Object> scan(@PathVariable String splitNo,
                                    @RequestBody(required = false) Map<String, Object> body) {
        return splitService.scan(splitNo, body == null ? Map.of() : body, ActorContext.get());
    }

    @Operation(summary = "取消拆批申请：仅允许零片已搬运；搬运一半返回 409 并冻结载具、保留已确认成员")
    @RequireRoles({"QUALITY", "SCHEDULER", "ADMIN"})
    @PostMapping({"/api/splits/{splitNo}/cancel", "/api/quality/splits/{splitNo}/cancel",
            "/api/split-applications/{splitNo}/cancel"})
    public Map<String, Object> cancel(@PathVariable String splitNo,
                                      @RequestBody(required = false) Map<String, Object> body) {
        return splitService.cancel(splitNo, body == null ? Map.of() : body, ActorContext.get());
    }

    @Operation(summary = "从“搬运中取消”的冻结态恢复：解冻相关载具，可继续扫码搬完")
    @RequireRoles({"QUALITY", "EQUIPMENT", "ADMIN"})
    @PostMapping({"/api/splits/{splitNo}/recover", "/api/splits/{splitNo}/resume",
            "/api/quality/splits/{splitNo}/recover"})
    public Map<String, Object> recover(@PathVariable String splitNo,
                                       @RequestBody(required = false) Map<String, Object> body) {
        return splitService.recover(splitNo, body == null ? Map.of() : body, ActorContext.get());
    }

    @Operation(summary = "检测退回单片：来源载具与返还载具都实物确认后才把归属重挂回父批")
    @RequireRoles({"EQUIPMENT", "QUALITY", "ADMIN"})
    @PostMapping({"/api/splits/{splitNo}/return-wafer", "/api/splits/{splitNo}/return",
            "/api/splits/{splitNo}/wafer-return", "/api/splits/{splitNo}/return-scan"})
    public Map<String, Object> returnWafer(@PathVariable String splitNo,
                                           @RequestBody(required = false) Map<String, Object> body) {
        return splitService.returnWafer(splitNo, body == null ? Map.of() : body, ActorContext.get());
    }

    @Operation(summary = "整批等待 vs 拆批续产对照（0 片/1 载具 对 18 片/2 载具）")
    @GetMapping({"/api/lots/{lotNo}/split-options", "/api/splits/analysis/{lotNo}",
            "/api/quality/lots/{lotNo}/split-options"})
    public Map<String, Object> analysisGet(@PathVariable String lotNo,
                                           @RequestParam(required = false) Integer normalCount,
                                           @RequestParam(required = false) String targetCarrierNo) {
        Map<String, Object> q = new java.util.LinkedHashMap<>();
        if (normalCount != null) {
            q.put("normalCount", normalCount);
        }
        if (targetCarrierNo != null) {
            q.put("targetCarrierNo", targetCarrierNo);
        }
        return splitService.analyze(lotNo, q);
    }

    @Operation(summary = "拆批对照分析（POST，可传 normalSeqs 等）")
    @RequireRoles({"QUALITY", "SCHEDULER", "ADMIN"})
    @PostMapping({"/api/splits/analysis/{lotNo}", "/api/lots/{lotNo}/split-options"})
    public Map<String, Object> analysisPost(@PathVariable String lotNo,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return splitService.analyze(lotNo, body == null ? Map.of() : body);
    }
}
