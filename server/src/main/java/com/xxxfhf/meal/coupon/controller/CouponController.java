package com.xxxfhf.meal.coupon.controller;

import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.coupon.service.CouponService;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.service.OrderService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户端优惠券（两个接口，见 优惠券需求 6.1 / 6.2）。
 *
 * <p>只有查与算，**没有领券**：本期只有商家手动定向发放，用户不能自助领。
 *
 * <p>两个接口都要 {@code requireApproved}：待审核用户看不到下单按钮，
 * 给他看券只会引出「为什么有券下不了单」。
 */
@RestController
@RequestMapping("/coupon/v1")
public class CouponController {

    private final CouponService couponService;
    private final OrderService orderService;
    private final AccessGuard accessGuard;

    public CouponController(CouponService couponService, OrderService orderService,
                            AccessGuard accessGuard) {
        this.couponService = couponService;
        this.orderService = orderService;
        this.accessGuard = accessGuard;
    }

    /**
     * 我的优惠券：未使用（含使用中）/ 已使用 / 已过期三个页签。
     *
     * <p>一次返回三页签全部数据（券的张数量级是几十，不是几万）：
     * 分成三个接口会让「切页签」变成三次请求，而切换本来就是即时的。
     */
    @GetMapping("/mine")
    public ApiResponse<CouponService.MyCoupons> mine() {
        Long userId = UserContext.userId();
        accessGuard.requireApproved(userId);
        return ApiResponse.ok(couponService.mine(userId));
    }

    /**
     * 确认页选券：本单的「可用 / 不可用」券列表与逐张试算。
     *
     * <p>入参是购物车（盒饭 + 份数 + 规格），不是金额：金额由服务端按菜单快照价重算 ——
     * 让前端传金额，等于把定价权交给客户端。
     *
     * <p>试算与下单调**同一个** {@code CouponCalc}，所以「页面上减 3 元、提交后减 2 元」
     * 这种最招投诉的不一致不会出现。
     */
    @PostMapping("/usable")
    public ApiResponse<CouponService.UsableCoupons> usable(@RequestBody UsableCommand command) {
        Long userId = UserContext.userId();
        accessGuard.requireApproved(userId);
        List<OrderItem> items = orderService.previewItems(
                command == null ? null : command.serveDate(),
                command == null ? List.of() : command.items());
        return ApiResponse.ok(couponService.usable(userId, items, LocalDateTime.now()));
    }

    /**
     * @param serveDate 供餐日，留空按明天（与下单同一口径）
     * @param items     购物车，字段与下单接口一致 —— 两处不一致会让试算和实际下单单据不同
     */
    public record UsableCommand(String serveDate, List<OrderService.ItemInput> items) {
    }
}
