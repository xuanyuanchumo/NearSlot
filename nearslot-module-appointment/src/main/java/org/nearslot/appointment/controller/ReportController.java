package org.nearslot.appointment.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.nearslot.common.Result;
import org.nearslot.common.context.UserHolder;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.appointment.service.ReportService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 商家经营报表（BL-OPS-01 / FR-14）。
 *
 * 鉴权与店铺过滤语义（与核销 VoucherController 同一取舍）：
 * - MERCHANT：只看自己 shopId 的数据；
 * - PLATFORM：看全量（allShops=true）；
 * - CONSUMER：40301 无权限。
 */
@Tag(name = "经营报表", description = "商家端数据视图（BL-OPS-01）")
@RestController
@RequestMapping("/api/v1/admin/reports")
@RequiredArgsConstructor
public class ReportController {

    private final ReportService reportService;

    @Operation(summary = "经营概览", description = "今日/本周订单与收入 + 状态分布")
    @GetMapping("/summary")
    public Result<Map<String, Object>> summary() {
        requireMerchantOrPlatform();
        return Result.ok(reportService.summary(UserHolder.shopId(), isPlatform()));
    }

    @Operation(summary = "订单趋势", description = "近 N 日按日聚合订单数与收入（默认 7 天，最多 30）")
    @GetMapping("/daily-trend")
    public Result<List<Map<String, Object>>> dailyTrend(
            @RequestParam(value = "days", required = false, defaultValue = "7") int days) {
        requireMerchantOrPlatform();
        return Result.ok(reportService.dailyTrend(UserHolder.shopId(), isPlatform(), days));
    }

    private void requireMerchantOrPlatform() {
        String role = UserHolder.role();
        if (!"MERCHANT".equals(role) && !"PLATFORM".equals(role)) {
            throw new BaseException(BaseCode.FORBIDDEN, "经营报表仅商家/平台可见");
        }
    }

    private boolean isPlatform() {
        return "PLATFORM".equals(UserHolder.role());
    }
}
