package org.nearslot.content.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.nearslot.common.Result;
import org.nearslot.common.context.UserHolder;
import org.nearslot.content.service.NotifyService;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 站内通知（BL-OPS-02 / FR-13）。全部需登录（接收人=当前用户）。
 */
@Tag(name = "通知中心", description = "站内消息（BL-OPS-02）")
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotifyService notifyService;

    @Operation(summary = "通知列表", description = "本人通知，按时间倒序")
    @GetMapping
    public Result<List<Map<String, Object>>> list(
            @RequestParam(value = "page", required = false, defaultValue = "1") long page,
            @RequestParam(value = "size", required = false, defaultValue = "20") long size) {
        return Result.ok(notifyService.listMine(UserHolder.get(), page, size));
    }

    @Operation(summary = "未读数", description = "红点角标数据源")
    @GetMapping("/unread-count")
    public Result<Long> unreadCount() {
        return Result.ok(notifyService.unreadCount(UserHolder.get()));
    }

    @Operation(summary = "标记已读", description = "单条；仅本人")
    @PostMapping("/{id}/read")
    public Result<Void> markRead(@PathVariable("id") Long id) {
        notifyService.markRead(UserHolder.get(), id);
        return Result.ok(null);
    }

    @Operation(summary = "全部已读")
    @PostMapping("/read-all")
    public Result<Void> markAllRead() {
        notifyService.markAllRead(UserHolder.get());
        return Result.ok(null);
    }
}
