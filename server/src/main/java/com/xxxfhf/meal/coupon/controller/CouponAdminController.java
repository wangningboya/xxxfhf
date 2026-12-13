package com.xxxfhf.meal.coupon.controller;

import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.auth.RequirePerm;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.PageResult;
import com.xxxfhf.meal.coupon.service.CouponService;
import com.xxxfhf.meal.user.service.UserDirectoryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;

/**
 * 商家端优惠券（8 个接口，见 优惠券需求 7.3）。
 *
 * <p>权限分两级：{@code coupon.manage} 能建、能发、能撤；{@code coupon.view} 只读。
 * 没有拆成「建券」与「发券」两个权限 —— 这个店只有几个人，能建券的人本来就该能发券，
 * 真正需要分离的是「看」与「动」。
 *
 * <p>小程序商家端复用这几个接口中的大部分（列表 / 建券 / 启停 / 逐个发 / 明细），
 * 只有批量发券与导出走网页后台：手机上勾 200 人不现实。
 */
@RestController
@RequestMapping("/admin/coupon")
public class CouponAdminController {

    private final CouponService couponService;
    private final UserDirectoryService userDirectoryService;

    public CouponAdminController(CouponService couponService,
                                 UserDirectoryService userDirectoryService) {
        this.couponService = couponService;
        this.userDirectoryService = userDirectoryService;
    }

    /**
     * 发券选人的候选名录（v3.123 / `N-119`）。
     *
     * <p>与 {@code GET /admin/user/all} **共用同一个实现** {@link UserDirectoryService#pageAll}，
     * 响应结构完全相同；**权限不同、路径不同**：发券只要求 {@code coupon.manage}，
     * 不该连带要求 {@code user.address} / {@code user.view} —— 否则只给了券权限的自定义角色
     * 一打开发券弹窗就 403（旧接口在地址域，`CouponList.vue` 曾为此写了一段专门的 403 提示）。
     *
     * <p>挂在 `coupon.manage` 上不放大权限：能发券的人本来就能看到发给谁，
     * 而这里回的是昵称 + **掩码**手机号 + 类型 + 审核状态，与券发放记录里的信息同一档。
     *
     * <p>网页后台（`CouponList.vue`，批量勾选）与小程序（`pages/merchant/coupon-grant`，
     * 逐个发）都走这一个出口。
     */
    @GetMapping("/users")
    @RequirePerm(Perms.COUPON_MANAGE)
    public ApiResponse<PageResult<UserDirectoryService.UserRow>> users(
            @RequestParam(required = false) String auditStatus,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(
                userDirectoryService.pageAll(auditStatus, keyword, page, pageSize));
    }

    /** 券模板列表 */
    @GetMapping("")
    @RequirePerm({Perms.COUPON_VIEW, Perms.COUPON_MANAGE})
    public ApiResponse<PageResult<CouponService.CouponView>> list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(couponService.list(status, keyword, page, pageSize));
    }

    /** 新建券模板（落为草稿，需再启用） */
    @PostMapping("")
    @RequirePerm(Perms.COUPON_MANAGE)
    public ApiResponse<CouponService.CouponView> create(
            @Valid @RequestBody CouponService.SaveCommand command) {
        return ApiResponse.ok(couponService.create(UserContext.userId(), command));
    }

    /**
     * 编辑券模板。
     *
     * <p>已发过券的模板不许改券面参数（门槛 / 减免 / 范围）：
     * 已发出的券读模板算优惠，改了等于把用户手上那张券的金额也改了。
     * 名称、备注、总量、限领、有效期可以改。
     */
    @PutMapping("/{id}")
    @RequirePerm(Perms.COUPON_MANAGE)
    public ApiResponse<CouponService.CouponView> update(@PathVariable Long id,
                                                        @Valid @RequestBody CouponService.SaveCommand command) {
        return ApiResponse.ok(couponService.update(UserContext.userId(), id, command));
    }

    /** 启停发券：停发只影响新发放，已发出的券照常可用 */
    @PostMapping("/{id}/status")
    @RequirePerm(Perms.COUPON_MANAGE)
    public ApiResponse<CouponService.CouponView> changeStatus(@PathVariable Long id,
                                                              @Valid @RequestBody StatusCommand command) {
        return ApiResponse.ok(couponService.changeStatus(UserContext.userId(), id, command.status()));
    }

    /**
     * 手动发券。网页后台支持多选（≤200 人），小程序端逐个发。
     *
     * @param batchNo 前端每次「发放」生成一次并在重试时复用；
     *                同批同人只落一行，双击提交不会重复发
     */
    @PostMapping("/{id}/grant")
    @RequirePerm(Perms.COUPON_MANAGE)
    public ApiResponse<CouponService.GrantResult> grant(@PathVariable Long id,
                                                        @Valid @RequestBody GrantCommand command) {
        return ApiResponse.ok(couponService.grant(
                UserContext.userId(), id, command.userIds(), command.batchNo()));
    }

    /** 单模板的核销明细（带效果统计头部） */
    @GetMapping("/{id}/records")
    @RequirePerm({Perms.COUPON_VIEW, Perms.COUPON_MANAGE})
    public ApiResponse<RecordsView> records(@PathVariable Long id,
                                            @RequestParam(required = false) String status,
                                            @RequestParam(required = false) String startDate,
                                            @RequestParam(required = false) String endDate,
                                            @RequestParam(defaultValue = "1") int page,
                                            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(new RecordsView(couponService.stats(id),
                couponService.records(id, status, date(startDate), date(endDate), page, pageSize)));
    }

    /** 跨模板的券实例流水（核销明细页）。与单模板明细的区别只是不带统计头部 */
    @GetMapping("/records")
    @RequirePerm({Perms.COUPON_VIEW, Perms.COUPON_MANAGE})
    public ApiResponse<PageResult<CouponService.RecordRow>> allRecords(
            @RequestParam(required = false) Long couponId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(couponService.records(couponId, status, date(startDate),
                date(endDate), page, pageSize));
    }

    /**
     * 撤回一张未使用的券。原因必填、只在内部可见。
     *
     * <p>只 {@code UNUSED} 可撤：使用中的正被订单占着，已用的撤回等于事后改账。
     */
    @PostMapping("/revoke")
    @RequirePerm(Perms.COUPON_MANAGE)
    public ApiResponse<Void> revoke(@Valid @RequestBody RevokeCommand command) {
        couponService.revoke(UserContext.userId(), command.itemId(), command.reason());
        return ApiResponse.ok();
    }

    /** 导出券流水（xlsx）。与备菜、对账同口径：带顾客信息的导出走 {@code prep.export} */
    @GetMapping("/records/export")
    @RequirePerm(Perms.PREP_EXPORT)
    public ResponseEntity<byte[]> exportRecords(
            @RequestParam(required = false) Long couponId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        if (couponId == null) {
            throw BizException.param("请先选择一张券再导出");
        }
        byte[] body = couponService.exportRecords(couponId, status, date(startDate), date(endDate));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename("券核销明细_" + LocalDate.now() + ".xlsx", StandardCharsets.UTF_8)
                        .build().toString())
                .contentType(org.springframework.http.MediaType.parseMediaType(
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .body(body);
    }

    private static LocalDate date(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (RuntimeException ex) {
            throw BizException.param("日期格式不对，应为 yyyy-MM-dd");
        }
    }

    /** 单模板明细 + 统计头部 */
    public record RecordsView(CouponService.CouponStats stats,
                              PageResult<CouponService.RecordRow> records) {
    }

    public record StatusCommand(@jakarta.validation.constraints.NotBlank(message = "缺少目标状态")
                                String status) {
    }

    public record GrantCommand(@NotNull(message = "请选择要发放的用户") List<Long> userIds,
                               String batchNo) {
    }

    public record RevokeCommand(@NotNull(message = "缺少券 ID") Long itemId,
                               @jakarta.validation.constraints.NotBlank(message = "请填写撤回原因")
                               String reason) {
    }
}
