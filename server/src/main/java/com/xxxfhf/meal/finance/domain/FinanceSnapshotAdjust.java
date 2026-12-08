package com.xxxfhf.meal.finance.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 结账之后、世界继续变化留下的痕迹。
 *
 * <p><b>两档，不是一档</b>：
 * <ul>
 *   <li>{@link #TAG_SURCHARGE} 补收 —— 原本欠着，后来收了（含次日门口收现金）。
 *       <b>不弹原因框</b>：这是每天都会发生的正常业务，天天弹等于逼商家闭眼确认，
 *       三天之后「强制填原因」就形同虚设。</li>
 *   <li>{@link #TAG_CORRECT} 改账 —— 收了又退回、退款额变了、收款方式变了、
 *       订单被取消或拒单。<b>强制填原因</b>：这几类才会让「昨天告诉你的结论」变成假的。</li>
 * </ul>
 *
 * <p>判断标准一句话：这个动作会不会让页面上已经说过的结论失效？不会就是补收，会就是改账。
 *
 * <p>{@code snapshotId} 决定归属：v1 期间产生的调整挂 v1，重结成 v2 之后挂 v2。
 * 这样切换版本时，「v1 之后发生过什么」与「v2 之后发生过什么」天然分开，
 * 不会出现「v2 变动额为 0 却还挂着 3 条改账」的矛盾。
 */
@TableName("finance_snapshot_adjust")
public class FinanceSnapshotAdjust {

    /** 补收：欠 → 收，不要求原因 */
    public static final String TAG_SURCHARGE = "surcharge";
    /**
     * 退款完成：待退 → 已退。
     *
     * <p>也是「不打扰」的一档：这正是结账后预期会发生的动作，不是谁把账改了。
     * 单独立一档而不是并入补收，是因为方向相反 —— 一个是钱进来、一个是钱出去，
     * 混成一个标签，差异清单就说不清当天到底是收钱还是退钱。
     */
    public static final String TAG_REFUND = "refund";
    /** 改账：会改变历史结论的动作，必须填原因 */
    public static final String TAG_CORRECT = "correct";

    /** 字段名常量，与 adjust.field 的存值一致 */
    public static final String FIELD_PAY_STATUS = "pay_status";
    public static final String FIELD_REFUND_AMOUNT = "refund_amount";
    public static final String FIELD_PAY_METHOD = "pay_method";
    public static final String FIELD_STATUS = "status";

    /**
     * 优惠金额（券）。
     *
     * <p>为什么也进差异留痕：结账后若有人改了订单的优惠（补用券 / 撤销优惠），
     * 营业额会变，而差异清单里若找不到这一行，商家只能看到「变动 -3」却不知道是谁改的。
     */
    public static final String FIELD_DISCOUNT_AMOUNT = "discount_amount";

    /** 实收金额：结账后补填或改实收，同样要留痕，否则收付差额会莫名变化 */
    public static final String FIELD_RECEIVED_AMOUNT = "received_amount";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long snapshotId;

    private LocalDate serveDate;

    private Long orderId;

    private String orderNo;

    /** pay_status / refund_amount / pay_method / status */
    private String field;

    private String beforeValue;

    private String afterValue;

    /** surcharge 补收 / correct 改账 */
    private String tag;

    private String reason;

    /** 操作人；系统（定时任务自动取消等）为 0 */
    private Long operatorId;

    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getSnapshotId() {
        return snapshotId;
    }

    public void setSnapshotId(Long snapshotId) {
        this.snapshotId = snapshotId;
    }

    public LocalDate getServeDate() {
        return serveDate;
    }

    public void setServeDate(LocalDate serveDate) {
        this.serveDate = serveDate;
    }

    public Long getOrderId() {
        return orderId;
    }

    public void setOrderId(Long orderId) {
        this.orderId = orderId;
    }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public String getField() {
        return field;
    }

    public void setField(String field) {
        this.field = field;
    }

    public String getBeforeValue() {
        return beforeValue;
    }

    public void setBeforeValue(String beforeValue) {
        this.beforeValue = beforeValue;
    }

    public String getAfterValue() {
        return afterValue;
    }

    public void setAfterValue(String afterValue) {
        this.afterValue = afterValue;
    }

    public String getTag() {
        return tag;
    }

    public void setTag(String tag) {
        this.tag = tag;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public Long getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(Long operatorId) {
        this.operatorId = operatorId;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
