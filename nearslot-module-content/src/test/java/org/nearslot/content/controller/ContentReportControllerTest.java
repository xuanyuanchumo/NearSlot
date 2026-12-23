package org.nearslot.content.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.nearslot.common.context.UserHolder;
import org.nearslot.common.enums.BaseCode;
import org.nearslot.common.exception.BaseException;
import org.nearslot.content.service.ContentReportService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 内容举报控制器单测（BL-CONTENT-03）：参数校验 + PLATFORM 角色闸 + 透传。 */
class ContentReportControllerTest {

    private ContentReportService service;
    private ContentReportController controller;

    @BeforeEach
    void setUp() {
        service = mock(ContentReportService.class);
        controller = new ContentReportController(service);
        UserHolder.set(1001L);
        UserHolder.setRole("CONSUMER");
    }

    @AfterEach
    void tearDown() {
        UserHolder.clear();
    }

    @Test
    @DisplayName("report: 参数不完整 -> 40001，不进入服务层")
    void reportRejectsIncompleteParams() {
        assertEquals(BaseCode.BAD_REQUEST, assertThrows(BaseException.class,
            () -> controller.report(new ContentReportController.ReportRequest(null, 1L, "spam", "x"))).getCode());
        assertEquals(BaseCode.BAD_REQUEST, assertThrows(BaseException.class,
            () -> controller.report(new ContentReportController.ReportRequest("blog", null, "spam", "x"))).getCode());
        assertEquals(BaseCode.BAD_REQUEST, assertThrows(BaseException.class,
            () -> controller.report(new ContentReportController.ReportRequest("blog", 1L, null, "x"))).getCode());
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("report/mine: 正常提交与查询透传当前用户")
    void reportAndMineForwardCurrentUser() {
        when(service.report(1001L, "blog", 5001L, "spam", "垃圾")).thenReturn(true);
        when(service.listMine(1001L)).thenReturn(List.of(Map.of("id", "1")));

        assertTrue(controller.report(new ContentReportController.ReportRequest("blog", 5001L, "spam", "垃圾")).getData());
        assertEquals(1, controller.mine().getData().size());
        verify(service).report(1001L, "blog", 5001L, "spam", "垃圾");
    }

    @Test
    @DisplayName("pending/resolve: 非 PLATFORM -> 40301，不泄露工单")
    void nonPlatformForbidden() {
        assertEquals(BaseCode.FORBIDDEN, assertThrows(BaseException.class, () -> controller.pending()).getCode());
        assertEquals(BaseCode.FORBIDDEN, assertThrows(BaseException.class,
            () -> controller.resolve(9001L, "RESOLVED")).getCode());
        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("pending/resolve: PLATFORM -> 正常处理")
    void platformAllowed() {
        UserHolder.setRole("PLATFORM");
        when(service.listPending()).thenReturn(List.of(Map.of("id", "9001")));

        assertEquals(1, controller.pending().getData().size());
        assertDoesNotThrow(() -> controller.resolve(9001L, "DISMISSED"));
        verify(service).resolve(1001L, 9001L, "DISMISSED");
    }
}
