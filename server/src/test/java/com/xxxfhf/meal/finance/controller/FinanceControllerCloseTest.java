package com.xxxfhf.meal.finance.controller;

import com.xxxfhf.meal.auth.CurrentUser;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.finance.domain.FinanceDailySnapshot;
import com.xxxfhf.meal.finance.service.FinanceService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 结账接口的参数边界（P0-1）。
 *
 * <p><b>这个类存在的原因</b>：上线前只按「重结必须填原因」设计过参数校验，
 * 但首次结账前端根本不传 {@code reason}，反序列化后是 {@code null}，
 * 随后 {@code reason.length()} 直接空指针 —— 用户点「结账」看到 500。
 * 校验代码里「null 三元 + 立即取长度」是同一个坑的高发写法，这里逐条钉住。
 */
@ExtendWith(MockitoExtension.class)
class FinanceControllerCloseTest {

    private static final Long OPERATOR = 9L;

    @Mock
    private FinanceService financeService;
    @Mock
    private FinanceSnapshotService snapshotService;

    private FinanceController controller;

    /** 可结账的日期：昨天。不硬编码，否则测试明年就过期 */
    private final LocalDate yesterday = LocalDate.now().minusDays(1);

    @BeforeEach
    void setUp() {
        controller = new FinanceController(financeService, snapshotService);
        // 默认按正式口径：最晚可结今天（配置 financeCloseAheadDays = 0）。
        // 每个用例都可改这一行来模拟「结账最晚可到 N 天后」。
        //
        // lenient 是因为「缺日期」「日期格式错」这类用例在走到边界判断前就抛了，
        // 严格桩会判定这次打桩没被用到而报错——那是测试写法的噪音，不是代码问题。
        lenient().when(snapshotService.latestCloseable()).thenReturn(LocalDate.now());
        UserContext.set(new CurrentUser(OPERATOR, "merchant", "approved", Set.of("finance.view")));
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    private static FinanceDailySnapshot snapshot(int version) {
        FinanceDailySnapshot row = new FinanceDailySnapshot();
        row.setVersion(version);
        return row;
    }

    private static FinanceController.CloseRequest req(LocalDate date, String reason) {
        return new FinanceController.CloseRequest(date.toString(), reason);
    }

    /* ---------- 回归：首次结账没填原因 ---------- */

    @Test
    @DisplayName("首次结账 reason 为 null：不抛空指针，按「没写原因」传给服务层")
    void firstCloseWithoutReasonDoesNotBlowUp() {
        when(snapshotService.latestOf(yesterday)).thenReturn(null);

        controller.close(req(yesterday, null));

        verify(snapshotService).close(eq(yesterday),
                eq(FinanceSnapshotService.TRIGGER_MANUAL), eq(OPERATOR), isNull());
    }

    @Test
    @DisplayName("首次结账 reason 是纯空白：等同于没填，不写进库")
    void firstCloseWithBlankReasonTreatedAsNone() {
        when(snapshotService.latestOf(yesterday)).thenReturn(null);

        controller.close(req(yesterday, "    "));

        verify(snapshotService).close(eq(yesterday),
                eq(FinanceSnapshotService.TRIGGER_MANUAL), eq(OPERATOR), isNull());
    }

    @Test
    @DisplayName("首次结账填了原因：trim 后原样保留（首次也可备注，只是不强制）")
    void firstCloseKeepsOptionalReason() {
        when(snapshotService.latestOf(yesterday)).thenReturn(null);

        controller.close(req(yesterday, "  漏记 2 单现金  "));

        verify(snapshotService).close(eq(yesterday),
                eq(FinanceSnapshotService.TRIGGER_MANUAL), eq(OPERATOR), eq("漏记 2 单现金"));
    }

    /* ---------- 重新结账：原因必填 ---------- */

    @Test
    @DisplayName("重新结账不填原因：400 而不是 500，且不落版本")
    void reopenWithoutReasonRejected() {
        when(snapshotService.latestOf(yesterday)).thenReturn(snapshot(1));

        assertThatThrownBy(() -> controller.close(req(yesterday, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("重新结账请填写原因");
        verify(snapshotService, never()).close(any(), any(), any(), any());
    }

    @Test
    @DisplayName("重新结账只填空格：同样算没填")
    void reopenWithBlankReasonRejected() {
        when(snapshotService.latestOf(yesterday)).thenReturn(snapshot(1));

        assertThatThrownBy(() -> controller.close(req(yesterday, "  \t ")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("重新结账请填写原因");
        verify(snapshotService, never()).close(any(), any(), any(), any());
    }

    @Test
    @DisplayName("重新结账填了原因：触发类型是 reopen，原因 trim 后入库")
    void reopenWithReasonUsesReopenTrigger() {
        when(snapshotService.latestOf(yesterday)).thenReturn(snapshot(1));

        controller.close(req(yesterday, " 漏记 2 单现金 "));

        verify(snapshotService).close(eq(yesterday),
                eq(FinanceSnapshotService.TRIGGER_REOPEN), eq(OPERATOR), eq("漏记 2 单现金"));
    }

    /* ---------- 原因长度 ---------- */

    @Test
    @DisplayName("原因 200 字：边界内，放行")
    void reasonOfExactly200Accepted() {
        when(snapshotService.latestOf(yesterday)).thenReturn(snapshot(1));

        controller.close(req(yesterday, "账".repeat(200)));

        verify(snapshotService).close(eq(yesterday),
                eq(FinanceSnapshotService.TRIGGER_REOPEN), eq(OPERATOR), eq("账".repeat(200)));
    }

    @Test
    @DisplayName("原因 201 字：拒绝，不静默截断")
    void reasonOver200Rejected() {
        when(snapshotService.latestOf(yesterday)).thenReturn(snapshot(1));

        assertThatThrownBy(() -> controller.close(req(yesterday, "账".repeat(201))))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最多 200 字");
        verify(snapshotService, never()).close(any(), any(), any(), any());
    }

    /* ---------- 日期边界 ---------- */

    @Test
    @DisplayName("结今天的账：放行（v3.66 起，打烊后盘现金要能结当天）")
    void allowsToday() {
        LocalDate today = LocalDate.now();
        when(snapshotService.latestCloseable()).thenReturn(today);
        when(snapshotService.latestOf(today)).thenReturn(null);

        controller.close(req(today, null));

        verify(snapshotService).close(eq(today),
                eq(FinanceSnapshotService.TRIGGER_MANUAL), eq(OPERATOR), isNull());
    }

    @Test
    @DisplayName("结未来的账：拒绝——那一批还没送出去")
    void rejectsFuture() {
        // 这条自己声明边界就是「今天」，不再吃 setUp 的默认桩：
        // 否则实现若把边界写死成 now() / 明天，这条依然会绿，等于没测到边界。
        LocalDate today = LocalDate.now();
        when(snapshotService.latestCloseable()).thenReturn(today);

        assertThatThrownBy(() -> controller.close(req(today.plusDays(1), null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("这一批还没送出去");
        // 日期校验在查版本之前：连库都不该碰
        verify(snapshotService, never()).latestOf(any());
    }

    @Test
    @DisplayName("结账最晚可到 1 天后：明天那批的账可以结（配置驱动的测试通道）")
    void allowsTomorrowWhenAheadConfigured() {
        LocalDate tomorrow = LocalDate.now().plusDays(1);
        when(snapshotService.latestCloseable()).thenReturn(tomorrow);
        when(snapshotService.latestOf(tomorrow)).thenReturn(null);

        controller.close(req(tomorrow, "测试结账"));

        verify(snapshotService).close(eq(tomorrow),
                eq(FinanceSnapshotService.TRIGGER_MANUAL), eq(OPERATOR), eq("测试结账"));
    }

    @Test
    @DisplayName("提前 2 天仍不够：后天的账照样拒，边界来自服务端而非写死")
    void rejectsBeyondConfiguredWindow() {
        LocalDate tomorrow = LocalDate.now().plusDays(1);
        when(snapshotService.latestCloseable()).thenReturn(tomorrow);

        assertThatThrownBy(() -> controller.close(req(LocalDate.now().plusDays(2), null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最晚只能到 " + tomorrow);
        verify(snapshotService, never()).close(any(), any(), any(), any());
    }

    @Test
    @DisplayName("不传供餐日：400 人话，不是空指针")
    void rejectsMissingServeDate() {
        assertThatThrownBy(() -> controller.close(
                new FinanceController.CloseRequest(null, null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择要结账的供餐日");
    }

    @Test
    @DisplayName("供餐日格式错：提示应为 yyyy-MM-dd，而不是 500")
    void rejectsBadDateFormat() {
        assertThatThrownBy(() -> controller.close(
                new FinanceController.CloseRequest("2026-13-01", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("格式应为 yyyy-MM-dd");
    }

    /* ---------- 返回值 ---------- */

    @Test
    @DisplayName("结账成功：直接回一份完整视图，前端不必再发一次请求")
    void returnsDetailViewAfterClose() {
        when(snapshotService.latestOf(yesterday)).thenReturn(null);
        FinanceSnapshotService.DailyDetail view =
                new FinanceSnapshotService.DailyDetail(yesterday, true, snapshot(1),
                        null, null, java.util.List.of(), java.util.List.of(), java.util.List.of(),
                        LocalDate.now(), java.util.List.of());
        when(snapshotService.detail(yesterday, null)).thenReturn(view);

        var response = controller.close(req(yesterday, null));

        assertThat(response.data()).isSameAs(view);
    }
}
