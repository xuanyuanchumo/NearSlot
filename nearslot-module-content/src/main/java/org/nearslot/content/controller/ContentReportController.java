package org.nearslot.content.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.nearslot.common.Result;
import org.nearslot.common.context.UserHolder;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.content.service.ContentReportService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 内容举报（BL-CONTENT-03 / FR-7 / FR-12）。
 *
 * 鉴权：
 * - 提交/我的举报：登录用户；
 * - 管理端列表/处理：PLATFORM（角色判定与核销 VoucherController 同语义）。
 */
@Tag(name = "内容举报", description = "UGC 举报工单（BL-CONTENT-03）")
@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class ContentReportController {

    private final ContentReportService reportService;

    public record ReportRequest(String targetType, Long targetId, String reason, String detail) {}

    @Operation(summary = "提交举报", description = "幂等：重复举报返回 false")
    @PostMapping
    public Result<Boolean> report(@RequestBody ReportRequest req) {
        if (req.targetType() == null || req.targetId() == null || req.reason() == null) {
            throw new BaseException(BaseCode.BAD_REQUEST, "举报参数不完整");
        }
        return Result.ok(reportService.report(UserHolder.get(), req.targetType(),
            req.targetId(), req.reason(), req.detail()));
    }

    @Operation(summary = "我的举报记录")
    @GetMapping("/mine")
    public Result<List<Map<String, Object>>> mine() {
        return Result.ok(reportService.listMine(UserHolder.get()));
    }

    @Operation(summary = "待处理工单", description = "PLATFORM 专属")
    @GetMapping("/pending")
    public Result<List<Map<String, Object>>> pending() {
        if (!"PLATFORM".equals(UserHolder.role())) {
            throw new BaseException(BaseCode.FORBIDDEN, "仅平台角色可查看待处理工单");
        }
        return Result.ok(reportService.listPending());
    }

    @Operation(summary = "处理工单", description = "PLATFORM 专属；action=RESOLVED/DISMISSED")
    @PostMapping("/{id}/resolve")
    public Result<Void> resolve(@PathVariable("id") Long id,
                                @RequestParam("action") String action) {
        if (!"PLATFORM".equals(UserHolder.role())) {
            throw new BaseException(BaseCode.FORBIDDEN, "仅平台角色可处理工单");
        }
        reportService.resolve(UserHolder.get(), id, action);
        return Result.ok(null);
    }
}
