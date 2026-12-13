package com.xxxfhf.meal.order.controller;

import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.auth.RequirePerm;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.PageResult;
import com.xxxfhf.meal.order.service.OrderAdminService;
import com.xxxfhf.meal.order.service.OrderService;
import com.xxxfhf.meal.order.service.OrderStatusLogService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 商家端订单处理。小程序商家页与网页后台共用。
 *
 * 权限分工：看单用 order.view，动单用 order.accept，钱的事用 order.payment。
 */
@RestController
@RequestMapping("/admin/order")
public class OrderAdminController {

    /** xlsx 的媒体类型。导出接口只有这一个返回形式 */
    private static final MediaType XLSX =
            MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");

    private final OrderAdminService orderAdminService;
    private final OrderService orderService;
    private final OrderStatusLogService statusLogService;

    public OrderAdminController(OrderAdminService orderAdminService, OrderService orderService,
                                OrderStatusLogService statusLogService) {
        this.orderAdminService = orderAdminService;
        this.orderService = orderService;
        this.statusLogService = statusLogService;
    }

    /**
     * 列表。份数已释放的单置顶、待接单优先。
     *
     * @param cancelRequested 传 true 只返回「用户已提交取消申请、等待处理」的单。
     *                        商家漏处理是这条链路最容易出的事，所以要能一键筛出来
     * @param payStatus       收款状态（v1.53）：工作台「待核对收款」「待退款」两个待办点进来时按它筛
     */
    @GetMapping("/list")
    @RequirePerm({Perms.ORDER_VIEW, Perms.ORDER_ACCEPT})
    public ApiResponse<PageResult<OrderAdminService.AdminOrderRow>> list(
            @RequestParam(required = false) String serveDate,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Boolean cancelRequested,
            @RequestParam(required = false) String payStatus,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(PageResult.of(orderAdminService.list(
                serveDate, status, keyword, cancelRequested, payStatus, page, pageSize)));
    }

    /**
     * 「用户订单」查询台（`F-J19` / 需求 4.29）。
     *
     * <p>与 {@code /list} 的差别只有**排序**（查账流水 vs 排产队列），where 在 service 里
     * 走同一个方法。所以这里没有 {@code sort} 参数 —— 有它的话，口径就由调用方决定了。
     *
     * <p>权限只要 {@code order.view}：这是纯查询。行内的接单 / 收款 / 同意取消
     * 各自走原接口、各自校验原权限，不在这里放行。
     */
    @GetMapping("/user-list")
    @RequirePerm(Perms.ORDER_VIEW)
    public ApiResponse<PageResult<OrderAdminService.AdminOrderRow>> userList(
            // v3.114 的 userId / keyword 已删除：核实过本接口只有「用户订单」一页在用，
            // 前后端同版本发布。留着才是债 —— 两个互斥参数迟早有人同时传
            @RequestParam(required = false) List<Long> userIds,
            @RequestParam(required = false) String serveDateStart,
            @RequestParam(required = false) String serveDateEnd,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String payStatus,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(PageResult.of(orderAdminService.userList(
                userIds, serveDateStart, serveDateEnd, status, payStatus, page, pageSize)));
    }

    /**
     * 「用户订单」的选人候选（v3.117 / 需求 4.29 / 决策 `D-54`）。
     *
     * <p>**列全量用户**（昵称 / 掩码手机号 / 订单数 / 最近下单日），`keyword` 只过滤候选。
     * 不复用 {@code /admin/user/all}（v3.123 前是 {@code /admin/address/miniprogram/users}）：
     * 那个要 {@code user.address} /
     * {@code user.view}，本页只挂 {@code order.view}，只有看单权限的账号一点就 403。
     *
     * <p>挂 {@code order.view} 不放大权限：订单列表本来就返回用户昵称与掩码手机号，
     * 这里只是把同一批字段换个入口列出，**手机号同样掩码**。
     */
    @GetMapping("/users")
    @RequirePerm(Perms.ORDER_VIEW)
    public ApiResponse<PageResult<OrderAdminService.UserPickerRow>> users(
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(PageResult.of(orderAdminService.usersForPicker(keyword, page, pageSize)));
    }

    /**
     * 催收清单（v3.50 / 需求 4.21 / `F-F07`）：已出餐或已完成、但钱还没到的单。
     *
     * <p>单独一个接口而不是给 {@code /list} 再加参数：它的排序是「供餐日升序，欠得最久的在前」，
     * 与订单列表的「待接单优先」正好相反，混在一个接口里迟早会被改回去。
     *
     * <p>权限同订单查看与收款：这份清单里每一行都要能直接点「确认收款」。
     */
    @GetMapping("/collect")
    @RequirePerm({Perms.ORDER_PAYMENT, Perms.ORDER_VIEW})
    public ApiResponse<PageResult<OrderAdminService.AdminOrderRow>> collect(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(PageResult.of(orderAdminService.collect(page, pageSize)));
    }

    /**
     * 导出催收清单（xlsx）。
     *
     * <p>用 {@code prep.export} 而不是 {@code order.view}：这张表带顾客与电话，
     * 与备菜表同属「能把明细拿走」的一类，权限口径保持一致。
     */
    @GetMapping("/collect/export")
    @RequirePerm(Perms.PREP_EXPORT)
    public org.springframework.http.ResponseEntity<byte[]> exportCollect() {
        byte[] body = orderAdminService.exportCollect();
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment()
                                .filename("待收款_" + java.time.LocalDate.now() + ".xlsx",
                                        java.nio.charset.StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(XLSX)
                .body(body);
    }

    @GetMapping("/detail")
    @RequirePerm({Perms.ORDER_VIEW, Perms.ORDER_ACCEPT})
    public ApiResponse<OrderAdminService.AdminOrderRow> detail(@RequestParam Long orderId) {
        return ApiResponse.ok(orderAdminService.detail(orderId));
    }

    /**
     * 按订单号取订单 ID。**扫标签上的小程序码落地时用**。
     *
     * <p>只回 ID 不回详情：落地页拿到 ID 就跳详情页，让它走同一条渲染路径，
     * 不要在扫码入口再维护一份「详情长什么样」。
     */
    @GetMapping("/by-no")
    @RequirePerm({Perms.ORDER_VIEW, Perms.ORDER_ACCEPT})
    public ApiResponse<Long> byNo(@RequestParam String orderNo) {
        return ApiResponse.ok(orderAdminService.idByOrderNo(orderNo));
    }

    /**
     * 订单状态流转记录（时间轴），按时间正序，中文名与配色随行下发。
     *
     * <p><b>不并入 /detail</b>：详情接口被小程序商家端共用，塞一个只有网页后台用的数组会让它无谓变重；
     * 记录条数随订单生命周期增长，将来加筛选或分页也不必动详情协议。
     */
    @GetMapping("/status-log")
    @RequirePerm({Perms.ORDER_VIEW, Perms.ORDER_ACCEPT})
    public ApiResponse<List<OrderStatusLogService.Row>> statusLog(@RequestParam Long orderId) {
        return ApiResponse.ok(statusLogService.list(orderId));
    }

    /**
     * 联系顾客：取一次完整号码用于拨号。
     *
     * <p>号码平时是掩码的，这个接口每调一次都会写进订单时间轴并受频控约束：
     * 同一笔订单 24 小时最多 5 次、同一操作人每天最多 100 次、订单结束后 7 天关闭。
     * 前端拿到就拨号，不放进页面数据、不落缓存 —— 它不是「查号码」的通用入口。
     */
    @GetMapping("/{orderId}/contact-phone")
    @RequirePerm({Perms.ORDER_VIEW, Perms.ORDER_ACCEPT})
    public ApiResponse<String> contactPhone(@PathVariable Long orderId) {
        return ApiResponse.ok(orderAdminService.contactPhone(UserContext.userId(), orderId));
    }

    /** 接单，支持批量。取消申请中的单会被跳过并给出原因。 */
    @PostMapping("/accept")
    @RequirePerm(Perms.ORDER_ACCEPT)
    public ApiResponse<OrderAdminService.AcceptResult> accept(@Valid @RequestBody AcceptRequest request) {
        return ApiResponse.ok(orderAdminService.accept(
                UserContext.userId(), request.orderIds(),
                Boolean.TRUE.equals(request.confirmOversell())));
    }

    /**
     * 拒单：原因必填、释放份数；「用户声称已付款」的单必须回答一次「钱收到没有」。
     *
     * <p>两条路的账上结果完全相反：选了收款方式 = 钱确实到了 → 转「待退款」并记下渠道；
     * 选 {@code none} = 用户报了但没付 → 销掉申报、按未收款结案，待退款里不会多出一笔。
     */
    @PostMapping("/reject")
    @RequirePerm(Perms.ORDER_ACCEPT)
    public ApiResponse<OrderService.OrderView> reject(@Valid @RequestBody RejectRequest request) {
        return ApiResponse.ok(orderAdminService.reject(
                UserContext.userId(), request.orderId(), request.reason(), request.receiveMethod()));
    }

    /**
     * 批量拒单（v1.53 / F-J11）：整批共用一条原因。
     *
     * <p>逐单走 {@code reject} 同一条路径，状态已变的单收进 {@code skipped}，
     * 整批全部跳过也不报错 —— 由前端把 {@code skipped} 原样展示，商家自己决定要不要重试。
     */
    @PostMapping("/reject-batch")
    @RequirePerm(Perms.ORDER_ACCEPT)
    public ApiResponse<OrderAdminService.RejectResult> rejectBatch(
            @Valid @RequestBody RejectBatchRequest request) {
        return ApiResponse.ok(orderAdminService.rejectBatch(
                UserContext.userId(), request.orderIds(), request.reason(),
                request.receiveMethod()));
    }

    /** 推进状态：accepted → ready → completed。自取与配送共用 ready，只是文案不同。 */
    @PostMapping("/advance")
    @RequirePerm(Perms.ORDER_ACCEPT)
    public ApiResponse<OrderService.OrderView> advance(@Valid @RequestBody AdvanceRequest request) {
        return ApiResponse.ok(orderAdminService.advance(
                UserContext.userId(), request.orderId(), request.status()));
    }

    /** 输 4 位取餐码核销。serveDate 留空按今天。 */
    @PostMapping("/pickup")
    @RequirePerm(Perms.ORDER_ACCEPT)
    public ApiResponse<OrderService.OrderView> pickup(@Valid @RequestBody PickupRequest request) {
        return ApiResponse.ok(orderAdminService.pickupByCode(
                UserContext.userId(), request.serveDate(), request.code()));
    }

    /** 收款推进：confirm 确认收款 / revert 回退为未收款。 */
    @PostMapping("/payment")
    @RequirePerm(Perms.ORDER_PAYMENT)
    public ApiResponse<OrderService.OrderView> payment(@Valid @RequestBody PaymentRequest request) {
        Long operatorId = UserContext.userId();
        return switch (request.action()) {
            case "confirm" -> ApiResponse.ok(orderAdminService.confirmPayment(
                    operatorId, request.orderId(), request.payMethod(), request.receivedAmount()));
            case "revert" -> ApiResponse.ok(orderAdminService.revertPayment(
                    operatorId, request.orderId(), request.reason()));
            default -> throw com.xxxfhf.meal.common.BizException.param("action 只能是 confirm 或 revert");
        };
    }

    /**
     * 撤销待退款（v3.70）：核实后其实没收到这笔钱，待退款 → 未收款。
     *
     * <p>拒单时把「钱收到没有」选错（点了微信，其实没到），这单就进了待退款台账。
     * 没有这个出口，只能标「已退款」（钱根本没退过，账上造假），或者让虚账一直挂着。
     * 原因必填，原样进用户站内消息 —— 用户那边看着「待退款」，需要知道为什么变回未收款。
     */
    @PostMapping("/refunding/cancel")
    @RequirePerm(Perms.ORDER_PAYMENT)
    public ApiResponse<OrderService.OrderView> cancelRefunding(
            @Valid @RequestBody RefundingCancelRequest request) {
        return ApiResponse.ok(orderAdminService.cancelRefunding(
                UserContext.userId(), request.orderId(), request.reason()));
    }

    /**
     * 标记退款完成（待退款 → 已退款），记录操作人与时间。
     *
     * <p>v1.53 起必须带 {@code refundAmount}（前端弹窗默认填全额，商家可改成实际退的）。
     * 不带时按订单合计处理，兼容还没更新的旧版小程序。
     */
    @PostMapping("/refund")
    @RequirePerm(Perms.ORDER_PAYMENT)
    public ApiResponse<OrderService.OrderView> refund(@Valid @RequestBody RefundRequest request) {
        return ApiResponse.ok(orderAdminService.refund(UserContext.userId(), request.orderId(),
                request.refundAmount(), request.refundMethod(), request.refundReason(),
                request.refundRemark()));
    }

    /**
     * 退款台账（P0-3）：待退 / 已退两个页签。
     *
     * <p>单独一个接口而不是给订单列表加筛选：它的排序是「挂得最久在前」，
     * 与订单列表的「待接单优先」正好相反，混在一起迟早被改回去。
     *
     * <p>权限同催收清单：这份清单里每一行都要能直接点「标记已退款」。
     */
    @GetMapping("/refunds")
    @RequirePerm({Perms.ORDER_PAYMENT, Perms.ORDER_VIEW})
    public ApiResponse<PageResult<OrderAdminService.RefundRow>> refunds(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(defaultValue = "refunding") String tab,
            @RequestParam(required = false) String keyword) {
        return ApiResponse.ok(PageResult.of(
                orderAdminService.refundPage(page, pageSize, tab, keyword)));
    }

    /** 导出台账（xlsx）。与催收导出一致，用 prep.export —— 带顾客与电话的表同属「能拿走明细」一类 */
    @GetMapping("/refunds/export")
    @RequirePerm(Perms.PREP_EXPORT)
    public org.springframework.http.ResponseEntity<byte[]> exportRefunds(
            @RequestParam(defaultValue = "refunding") String tab) {
        byte[] body = orderAdminService.exportRefunds(tab);
        String name = "refunded".equals(tab) ? "已退款" : "待退款";
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                        org.springframework.http.ContentDisposition.attachment()
                                .filename(name + "_" + java.time.LocalDate.now() + ".xlsx",
                                        java.nio.charset.StandardCharsets.UTF_8)
                                .build().toString())
                .contentType(XLSX)
                .body(body);
    }

    /**
     * 更正已退款记录（P0-3）：金额 / 方式 / 原因填错时用。
     *
     * <p>不改变收款状态（仍是 refunded），只改字段 —— 状态机回到 refunding 等于
     * 给重复退款开口子。必须填更正原因，旧值进审计。
     */
    @PostMapping("/refund/correct")
    @RequirePerm(Perms.ORDER_PAYMENT)
    public ApiResponse<OrderService.OrderView> correctRefund(
            @Valid @RequestBody RefundCorrectRequest request) {
        return ApiResponse.ok(orderAdminService.correctRefund(UserContext.userId(),
                request.orderId(), request.refundAmount(), request.refundMethod(),
                request.refundReason(), request.refundRemark(), request.correctReason()));
    }

    /** 退款原因选项：服务端是中文名的唯一来源，前端不维护映射表 */
    @GetMapping("/refund/reasons")
    @RequirePerm({Perms.ORDER_PAYMENT, Perms.ORDER_VIEW})
    public ApiResponse<List<com.xxxfhf.meal.order.domain.RefundReason.Option>> refundReasons() {
        return ApiResponse.ok(com.xxxfhf.meal.order.domain.RefundReason.all());
    }

    /** 审批用户的取消申请。 */
    @PostMapping("/cancel-request")
    @RequirePerm(Perms.ORDER_ACCEPT)
    public ApiResponse<OrderService.OrderView> cancelRequest(
            @Valid @RequestBody CancelHandleRequest request) {
        return ApiResponse.ok(orderAdminService.handleCancelRequest(
                UserContext.userId(), request.orderId(),
                Boolean.TRUE.equals(request.approve()), request.remark()));
    }

    /**
     * 代客下单（F-H06）：商家替用户下单。
     *
     * 与自助下单的区别是**不看截单时间** —— 顾客临时微信说要一份往往已经过了截单点；
     * 停业、份数上限、菜单发布状态照旧校验，目标用户必须已通过审核。
     *
     * {@code force=true} 时地址不可用也放行（N-44）：商家二次确认后仍要下这一单，
     * 时间轴会记一条「商家强制下单：<原因>」。
     */
    @PostMapping("/proxy")
    @RequirePerm(Perms.ORDER_ACCEPT)
    public ApiResponse<OrderService.OrderView> proxy(@Valid @RequestBody ProxyRequest request) {
        return ApiResponse.ok(orderService.createForUser(request.userId(),
                new OrderService.CreateCommand(request.serveDate(), request.deliveryType(),
                        request.addressId(), request.pickupSlot(), request.remark(),
                        request.items(), null, request.couponItemId()),
                Boolean.TRUE.equals(request.force())));
    }

    /**
     * @param confirmOversell 商家已在「份数不足」弹框里点了继续（v3.86）。首次提交不传；
     *                        {@code accept} 返回非空 {@code oversell} 时说明一单都没接，
     *                        确认后带 {@code true} 重提交才真正执行、并允许 {@code sold_qty} 超过限量
     */
    public record AcceptRequest(
            @NotEmpty(message = "请选择要接单的订单") List<Long> orderIds,
            Boolean confirmOversell) {
    }

    /**
     * @param userId 替谁下单。必须是已通过审核的群成员
     * @param force  地址不可用时是否强制下单（默认 false 返回 409）。只跳过地址可用性，
     *               「地址不存在」「不是该用户的地址」仍然拒
     */
    /**
     * @param force        地址不可用时是否强制下单（商家二次确认后放行）
     * @param couponItemId 使用的券（{@code user_coupon.id}），券属于**被代下单的用户**。
     *                     代客下单可用券（优惠券需求 3.2「推定项」）：顾客在群里说
     *                     「用我那张券」，商家替他下，券的归属与统计都记在顾客头上
     */
    public record ProxyRequest(
            @NotNull(message = "请选择下单用户") Long userId,
            String serveDate,
            String deliveryType,
            Long addressId,
            String pickupSlot,
            String remark,
            @NotEmpty(message = "请选择盒饭") List<OrderService.ItemInput> items,
            Boolean force,
            Long couponItemId) {
    }

    /**
     * @param receiveMethod 收款核实，仅当该单是「用户声称已付款」时必填：
     *                      {@code none} = 没收到这笔钱，其余为字典 {@code pay_method} 的存值。
     *                      不在这里用 {@code @NotBlank} 卡 —— 未收款 / 已确认收款的单
     *                      根本不需要这个值，全局必填会把它们一起挡掉
     */
    public record RejectRequest(
            @NotNull(message = "缺少订单 ID") Long orderId,
            @NotBlank(message = "拒单必须填写原因") String reason,
            String receiveMethod) {
    }

    /**
     * @param reason        整批共用的一条原因，必填
     * @param receiveMethod 收款核实，批里只要有「用户声称已付款」的单就必填，整批共用
     */
    public record RejectBatchRequest(
            @NotEmpty(message = "请选择要拒单的订单") List<Long> orderIds,
            @NotBlank(message = "拒单必须填写原因") String reason,
            String receiveMethod) {
    }

    /**
     * @param refundAmount 实际退款金额（分）。为空按订单合计；须 &gt;0 且 ≤ 合计
     * @param refundMethod 退款方式：字典 pay_method 的 item_value；**必填**，渠道净额靠它
     * @param refundReason 退款原因：cancel/undelivered/quality/duplicate/other；**必填**
     * @param refundRemark 退款备注（选填，≤200）
     */
    public record RefundRequest(
            @NotNull(message = "缺少订单 ID") Long orderId,
            Integer refundAmount,
            String refundMethod,
            String refundReason,
            String refundRemark) {
    }

    /**
     * @param correctReason 更正原因，必填 —— 这是唯一能无声改掉历史金额的入口
     */
    public record RefundCorrectRequest(
            @NotNull(message = "缺少订单 ID") Long orderId,
            Integer refundAmount,
            String refundMethod,
            String refundReason,
            String refundRemark,
            @NotBlank(message = "请填写更正原因") String correctReason) {
    }

    public record AdvanceRequest(
            @NotNull(message = "缺少订单 ID") Long orderId,
            @NotBlank(message = "缺少目标状态") String status) {
    }

    public record PickupRequest(String serveDate, @NotBlank(message = "请输入取餐码") String code) {
    }

    /**
     * 收款推进。
     *
     * <p>{@code payMethod} 只在 {@code action = confirm} 时必填（校验在
     * {@code DictService.requireValue} 里按字典 {@code pay_method} 做，不在这里加
     * {@code @NotBlank} —— {@code revert} 不需要方式，加了会让回退也跟着失败）。
     *
     * <p>v3.50 起 {@code action = revert} 必须带 {@code reason}：原因会原样进用户的
     * 站内消息。校验放在 Service 里（按 action 分支），不在这里加 {@code @NotBlank}。
     */
    /**
     * 收款操作。
     *
     * @param receivedAmount 实收金额（分）。**仅 confirm 用**，可空 —— 为空按应收落库。
     *                       与应收不一致时只留痕不阻断：钱确实收了，不让记账比记错更糟。
     *                       旧版页面不传这个字段也能正常收款，不会因为上线顺序不同而 400
     */
    public record PaymentRequest(
            @NotNull(message = "缺少订单 ID") Long orderId,
            @NotBlank(message = "缺少操作类型") String action,
            String payMethod,
            String reason,
            Integer receivedAmount) {
    }

    public record IdRequest(@NotNull(message = "缺少订单 ID") Long orderId) {
    }

    /** 撤销待退款：原因必填，用户端会直接看到 */
    public record RefundingCancelRequest(
            @NotNull(message = "缺少订单 ID") Long orderId,
            @NotBlank(message = "撤销待退款必须填写原因") String reason) {
    }

    public record CancelHandleRequest(
            @NotNull(message = "缺少订单 ID") Long orderId,
            Boolean approve,
            String remark) {
    }
}
