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

/** 合批：合格性预览 + 办理/确认。给出 /api/merges、/api/lot-merges、/api/quality/merges 等别名。 */
@Tag(name = "11-合批办理（合格性核验/执行/确认）")
@RestController
public class MergeController {

    private final MergeService mergeService;

    public MergeController(MergeService mergeService) {
        this.mergeService = mergeService;
    }

    @Operation(summary = "合批合格性预览（不写库）：质量冻结/产品/工序/配方/载具容量")
    @PostMapping({"/api/merges/preview", "/api/merges/eligibility",
            "/api/lot-merges/preview", "/api/quality/merges/preview", "/api/lots/merge-preview",
            "/api/lots/merge/preview", "/api/quality/lots/merge/preview"})
    public Map<String, Object> preview(@RequestBody(required = false) Map<String, Object> body) {
        return mergeService.preview(body == null ? Map.of() : body);
    }

    @Operation(summary = "GET 方式合批合格性：lotNos=L1,L2 或重复参数，carrierNo=...")
    @GetMapping({"/api/merges/eligibility", "/api/merges/preview", "/api/lots/merge-eligibility"})
    public Map<String, Object> eligibilityGet(@RequestParam(required = false) List<String> lotNos,
                                              @RequestParam(required = false) String lotNo,
                                              @RequestParam(required = false) String carrierNo,
                                              @RequestParam(required = false) String destinationCarrierNo) {
        List<String> nos = lotNos;
        if ((nos == null || nos.isEmpty()) && lotNo != null) {
            nos = Arrays.stream(lotNo.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        }
        return mergeService.eligibilityQuery(nos, carrierNo != null ? carrierNo : destinationCarrierNo);
    }

    @Operation(summary = "办理合批：默认合格即执行；pending=true 仅建 PENDING 单，再调 confirm")
    @RequireRoles({"QUALITY", "SCHEDULER", "ADMIN"})
    @PostMapping({"/api/merges", "/api/lot-merges", "/api/quality/merges",
            "/api/lots/merge", "/api/material/merges", "/api/quality/lots/merge",
            "/api/quality/lots/merges", "/api/lots/merges"})
    public Map<String, Object> create(@RequestBody(required = false) Map<String, Object> body) {
        return mergeService.create(body == null ? Map.of() : body, ActorContext.get());
    }

    @Operation(summary = "合批单列表")
    @GetMapping({"/api/merges", "/api/lot-merges", "/api/quality/merges"})
    public List<Map<String, Object>> list() {
        return mergeService.list();
    }

    @Operation(summary = "合批单详情（含目的批成员关系）")
    @GetMapping({"/api/merges/{mergeNo}", "/api/lot-merges/{mergeNo}", "/api/quality/merges/{mergeNo}"})
    public Map<String, Object> detail(@PathVariable String mergeNo) {
        return mergeService.detail(mergeNo);
    }

    @Operation(summary = "确认/执行一张 PENDING 合批单（COMPLETED 后重入返回 duplicate=true）")
    @RequireRoles({"QUALITY", "SCHEDULER", "ADMIN"})
    @PostMapping({"/api/merges/{mergeNo}/confirm", "/api/merges/{mergeNo}/execute",
            "/api/merges/{mergeNo}/approve", "/api/merges/{mergeNo}/complete",
            "/api/lot-merges/{mergeNo}/confirm"})
    public Map<String, Object> confirm(@PathVariable String mergeNo,
                                       @RequestBody(required = false) Map<String, Object> body) {
        return mergeService.confirm(mergeNo, ActorContext.get());
    }
}
