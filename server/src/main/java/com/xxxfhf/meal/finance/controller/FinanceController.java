package com.xxxfhf.meal.finance.controller;

import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.auth.RequirePerm;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.finance.domain.FinanceDailySnapshot;
import com.xxxfhf.meal.finance.service.FinanceService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.domain.DateParam;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * 对账视图（商家端）。
 *
 * <p>查看与结账都受 {@code finance.view} —— 能看对账的人就能结账。单店场景不存在
 * 「能看账但不能结账」的角色，为此多开一个权限项只会让角色页更难配。
 *
 * <p>导出仍受 {@code prep.export}：与备菜导出同一个「能拿走明细」的权限，
 * 不让两处口径分裂。
 */
@RestController
@RequestMapping("/admin/finance")
public class FinanceController {

    private static final MediaType XLSX = MediaType.parseMediaType(
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final FinanceService financeService;
    private final FinanceSnapshotService snapshotService;

    public FinanceController(FinanceService financeService,
                             FinanceSnapshotService snapshotService) {
        this.financeService = financeService;
        this.snapshotService = snapshotService;
    }

    /** 六桶汇总（实时）。serveDate 留空按明天。 */
    @GetMapping
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<FinanceService.FinanceSummary> summary(
            @RequestParam(required = false) String serveDate) {
        return ApiResponse.ok(financeService.summary(DateParam.parse(serveDate, "供餐日期")));
    }

    /**
     * 完整视图：所选版本快照 + 实时当前值 + 变动额 + 差异清单 + 该版本明细。
     *
     * @param version 版本号，留空取最新
     */
    @GetMapping("/daily")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<FinanceSnapshotService.DailyDetail> daily(
            @RequestParam(required = false) String serveDate,
            @RequestParam(required = false) Integer version) {
        LocalDate date = DateParam.parse(serveDate, "供餐日期");
        if (date == null) {
            throw BizException.param("请先选择供餐日");
        }
        return ApiResponse.ok(snapshotService.detail(date, version));
    }

    /** 版本下拉数据：倒序，每项带时间、触发方式、操作人、总额与重结原因 */
    @GetMapping("/versions")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<List<FinanceSnapshotService.VersionItem>> versions(
            @RequestParam(required = false) String serveDate) {
        LocalDate date = DateParam.parse(serveDate, "供餐日期");
        if (date == null) {
            throw BizException.param("请先选择供餐日");
        }
        return ApiResponse.ok(snapshotService.versions(date));
    }

    /** 未结账日期清单：工作台角标与列表页用，只列「有订单但没有快照」的日子 */
    @GetMapping("/unclosed")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<List<LocalDate>> unclosed() {
        return ApiResponse.ok(snapshotService.unclosedDates());
    }

    /**
     * 结账 / 重新结账。
     *
     * <p>最晚只能结到 {@link FinanceSnapshotService#latestCloseable}：默认是「今天」，明天及以后
     * 一律拒绝 —— 那一批还没送出去，冻结下来的不是成交，是一份计划。
     *
     * <p>v3.66 起放宽到「当天也能结」（此前只能结昨天及更早）。原因是打烊盘现金是餐饮的真实动作：
     * 晚上收工、钱箱要当面对清，逼着第二天凭记忆补记，比当天多结一次更糟。当天结账的代价也是明确的 ——
     * 之后收进来的钱记「补收」、改过的记「改账」，这正是差异清单存在的理由。
     *
     * <p>v3.67 起这条边界可由配置 {@code financeCloseAheadDays} 往后放（默认 0 = 只能结今天）。
     * 唯一用途是测试：次日预订制下真正有单的是明天那批，不放宽就只能干等一天才能验结账流程。
     *
     * <p>重新结账要求填原因 ——「不留原因地把账改成想要的样子」是这套机制唯一的漏洞，
     * 版本号 + 原因正好堵上：谁在什么时候把 1,060 改成 1,120，账上全写着。
     */
    @PostMapping("/close")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<FinanceSnapshotService.DailyDetail> close(@RequestBody CloseRequest request) {
        LocalDate date = DateParam.parse(request.serveDate(), "供餐日期");
        if (date == null) {
            throw BizException.param("请选择要结账的供餐日");
        }
        LocalDate lastCloseable = snapshotService.latestCloseable();
        if (date.isAfter(lastCloseable)) {
            throw BizException.param("这一批还没送出去，结账最晚只能到 " + lastCloseable
                    + "（系统配置项「结账最晚可到」可往后放宽，正式营业请保持 0 天后）");
        }

        FinanceDailySnapshot latest = snapshotService.latestOf(date);
        boolean reopen = latest != null;
        // 归一成空串而不是 null：首次结账前端根本不传 reason，留着 null 后面每个
        // isEmpty() / length() 都是一个空指针。这里的 null 与 "" 语义相同，都叫「没写原因」。
        String reason = request.reason() == null ? "" : request.reason().trim();
        if (reopen && reason.isEmpty()) {
            throw BizException.param("重新结账请填写原因（如「漏记 2 单现金」）");
        }
        if (reason.length() > 200) {
            throw BizException.param("结账原因最多 200 字");
        }

        snapshotService.close(date, reopen
                        ? FinanceSnapshotService.TRIGGER_REOPEN
                        : FinanceSnapshotService.TRIGGER_MANUAL,
                UserContext.userId(), reason.isEmpty() ? null : reason);
        // 回一份完整视图：前端拿到就能直接渲染，不必再发一次请求
        return ApiResponse.ok(snapshotService.detail(date, null));
    }

    /** 点数字下钻：列出该口径对应的订单（实时值，不受快照影响）。 */
    @GetMapping("/detail")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<List<FinanceService.FinanceRow>> detail(
            @RequestParam(required = false) String serveDate,
            @RequestParam String bucket) {
        return ApiResponse.ok(financeService.detail(
                DateParam.parse(serveDate, "供餐日期"), bucket));
    }

    /**
     * 导出 Excel。已结账的日子会**多一列「结账值」**与一行「变动额」——
     * 会计要的是「当时报了多少、现在变成多少」，只给一套数就永远说不清是哪边变了。
     */
    @GetMapping("/export")
    @RequirePerm(Perms.PREP_EXPORT)
    public ResponseEntity<byte[]> export(@RequestParam(required = false) String serveDate) {
        LocalDate date = DateParam.parse(serveDate, "供餐日期");
        LocalDate fileDate = date == null ? LocalDate.now().plusDays(1) : date;
        byte[] body = financeService.export(fileDate, snapshotService.latestOf(fileDate));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("对账_" + fileDate + ".xlsx", StandardCharsets.UTF_8)
                        .build().toString())
                .contentType(XLSX)
                .body(body);
    }

    /** 结账请求体：reason 仅重新结账时必填 */
    public record CloseRequest(String serveDate, String reason) {
    }
}
