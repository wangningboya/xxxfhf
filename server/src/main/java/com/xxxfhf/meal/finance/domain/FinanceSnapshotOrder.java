package com.xxxfhf.meal.finance.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 快照里的订单明细：一单一行，记的是**结账那一刻**的状态。
 *
 * <p><b>它回答的问题</b>：「那天到底是哪 20 单、各自什么状态」。订单表答不了 ——
 * 那张表的现状早被后续操作改过，事后补不出当时的样子。
 *
 * <p><b>它决定了版本切换是真功能还是装饰品</b>：页面切到 v1 时读这张表，
 * 才能看到 v1 当时的数字；如果偷懒读订单表，点得动、看到的还是现在。
 *
 * <p>只存判断账面所需的字段，不存收货地址与明细快照：那些在 {@code order} 表里
 * 已有独立快照，不随收款状态变化，重复存一份只会让这张表变胖。
 */
@TableName("finance_snapshot_order")
public class FinanceSnapshotOrder {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long snapshotId;

    private Long orderId;

    private String orderNo;

    private Integer totalAmount;

    /** 结账那一刻的订单状态（pending_accept / accepted / completed / cancelled …） */
    private String status;

    /** 结账那一刻的收款状态（unpaid / claimed / paid / refunding / refunded） */
    private String payStatus;

    /** 结账那一刻已退出去的钱（分），未退款的单为 0 */
    private Integer refundAmount;

    private String payMethod;

    /**
     * 结账那一刻的优惠金额（分），未用券为 0。
     *
     * <p>必须存：否则切到历史版本时，这单显示 15 元，而当时页面明明写 12 元 ——
     * 版本下拉就成了装饰，这正是明细单独存快照要避免的事。
     */
    private Integer discountAmount;

    /**
     * 结账那一刻的实收金额（分），为空表示当时没填（按 {@code totalAmount} 对待）。
     *
     * <p>与 {@code totalAmount} 的关系是「券后应收 vs 真实到账」：
     * 用户付了原价时，两个数不一样，而快照要能解释这个差。
     */
    private Integer receivedAmount;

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

    public Integer getTotalAmount() {
        return totalAmount;
    }

    public void setTotalAmount(Integer totalAmount) {
        this.totalAmount = totalAmount;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getPayStatus() {
        return payStatus;
    }

    public void setPayStatus(String payStatus) {
        this.payStatus = payStatus;
    }

    public Integer getRefundAmount() {
        return refundAmount;
    }

    public void setRefundAmount(Integer refundAmount) {
        this.refundAmount = refundAmount;
    }

    public String getPayMethod() {
        return payMethod;
    }

    public void setPayMethod(String payMethod) {
        this.payMethod = payMethod;
    }

    public Integer getDiscountAmount() {
        return discountAmount;
    }

    public void setDiscountAmount(Integer discountAmount) {
        this.discountAmount = discountAmount;
    }

    public Integer getReceivedAmount() {
        return receivedAmount;
    }

    public void setReceivedAmount(Integer receivedAmount) {
        this.receivedAmount = receivedAmount;
    }
}
