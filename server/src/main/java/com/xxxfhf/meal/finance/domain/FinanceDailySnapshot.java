package com.xxxfhf.meal.finance.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 日结快照：某个供餐日在某一刻被固定下来的账。
 *
 * <p><b>为什么必须有</b>：对账视图原本「进入时实时计算」，历史供餐日的数字会被之后
 * 每一次改收款、退款、取消订单改写。月底跟支付宝账单对账时，账已经被重算过，
 * 没有可固定的「当日快照」—— 只有一面会变形的镜子，没有底片。
 *
 * <p><b>为什么存两套数</b>：{@code *_amount} / {@code *_count} 拆成列，是为了排序、
 * 自校验与 SQL 直查；{@code summaryJson} 存 {@code FinanceSummary} 全文（含渠道汇总与
 * 勾稽明细），将来加字段不必改表。两者由同一次计算产出，不会打架。
 *
 * <p><b>版本</b>：{@code (serve_date, version)} 唯一。重新结账递增版本，旧版本不覆盖 ——
 * 「以前我认为这天收了多少」本身就是需要留证的事实。
 */
@TableName("finance_daily_snapshot")
public class FinanceDailySnapshot {

    @TableId(type = IdType.AUTO)
    private Long id;

    private LocalDate serveDate;

    /** 版本号，同日第一次结账为 1 */
    private Integer version;

    private Integer receivableAmount;
    private Integer receivableCount;
    private Integer paidAmount;
    private Integer paidCount;
    private Integer unpaidAmount;
    private Integer unpaidCount;
    private Integer claimedAmount;
    private Integer claimedCount;
    private Integer refundingAmount;
    private Integer refundingCount;
    private Integer refundedAmount;
    private Integer refundedCount;

    /** 当日订单总数，含已取消与已拒单 */
    private Integer orderCount;

    private Integer checkNetReceivable;
    private Integer checkNetReceived;

    /**
     * 结账那一刻的勾稽差额。
     *
     * <p>不为 0 **不阻止结账**（一笔查不出的历史脏数据会让那天永远结不了账，人只会绕过流程），
     * 但要把它钉在快照里：事后看「这天当时就是不平的，差 60」，比看一个随时会变的实时值有用。
     */
    private Integer checkDifference;

    /** 当日无订单：也结账，快照全 0，避免每天被兜底任务重复扫到 */
    private Boolean noOrder;

    /** auto 兜底 / manual 手动 / reopen 重新结账 */
    private String triggerType;

    /** 操作人；兜底任务写 0，与 refund_operator 的约定一致 */
    private Long operatorId;

    /** 重新结账原因，v1 为空 */
    private String reason;

    /** FinanceSummary 全文 JSON，作为加字段时的逃生口 */
    private String summaryJson;

    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public LocalDate getServeDate() {
        return serveDate;
    }

    public void setServeDate(LocalDate serveDate) {
        this.serveDate = serveDate;
    }

    public Integer getVersion() {
        return version;
    }

    public void setVersion(Integer version) {
        this.version = version;
    }

    public Integer getReceivableAmount() {
        return receivableAmount;
    }

    public void setReceivableAmount(Integer receivableAmount) {
        this.receivableAmount = receivableAmount;
    }

    public Integer getReceivableCount() {
        return receivableCount;
    }

    public void setReceivableCount(Integer receivableCount) {
        this.receivableCount = receivableCount;
    }

    public Integer getPaidAmount() {
        return paidAmount;
    }

    public void setPaidAmount(Integer paidAmount) {
        this.paidAmount = paidAmount;
    }

    public Integer getPaidCount() {
        return paidCount;
    }

    public void setPaidCount(Integer paidCount) {
        this.paidCount = paidCount;
    }

    public Integer getUnpaidAmount() {
        return unpaidAmount;
    }

    public void setUnpaidAmount(Integer unpaidAmount) {
        this.unpaidAmount = unpaidAmount;
    }

    public Integer getUnpaidCount() {
        return unpaidCount;
    }

    public void setUnpaidCount(Integer unpaidCount) {
        this.unpaidCount = unpaidCount;
    }

    public Integer getClaimedAmount() {
        return claimedAmount;
    }

    public void setClaimedAmount(Integer claimedAmount) {
        this.claimedAmount = claimedAmount;
    }

    public Integer getClaimedCount() {
        return claimedCount;
    }

    public void setClaimedCount(Integer claimedCount) {
        this.claimedCount = claimedCount;
    }

    public Integer getRefundingAmount() {
        return refundingAmount;
    }

    public void setRefundingAmount(Integer refundingAmount) {
        this.refundingAmount = refundingAmount;
    }

    public Integer getRefundingCount() {
        return refundingCount;
    }

    public void setRefundingCount(Integer refundingCount) {
        this.refundingCount = refundingCount;
    }

    public Integer getRefundedAmount() {
        return refundedAmount;
    }

    public void setRefundedAmount(Integer refundedAmount) {
        this.refundedAmount = refundedAmount;
    }

    public Integer getRefundedCount() {
        return refundedCount;
    }

    public void setRefundedCount(Integer refundedCount) {
        this.refundedCount = refundedCount;
    }

    public Integer getOrderCount() {
        return orderCount;
    }

    public void setOrderCount(Integer orderCount) {
        this.orderCount = orderCount;
    }

    public Integer getCheckNetReceivable() {
        return checkNetReceivable;
    }

    public void setCheckNetReceivable(Integer checkNetReceivable) {
        this.checkNetReceivable = checkNetReceivable;
    }

    public Integer getCheckNetReceived() {
        return checkNetReceived;
    }

    public void setCheckNetReceived(Integer checkNetReceived) {
        this.checkNetReceived = checkNetReceived;
    }

    public Integer getCheckDifference() {
        return checkDifference;
    }

    public void setCheckDifference(Integer checkDifference) {
        this.checkDifference = checkDifference;
    }

    public Boolean getNoOrder() {
        return noOrder;
    }

    public void setNoOrder(Boolean noOrder) {
        this.noOrder = noOrder;
    }

    public String getTriggerType() {
        return triggerType;
    }

    public void setTriggerType(String triggerType) {
        this.triggerType = triggerType;
    }

    public Long getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(Long operatorId) {
        this.operatorId = operatorId;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getSummaryJson() {
        return summaryJson;
    }

    public void setSummaryJson(String summaryJson) {
        this.summaryJson = summaryJson;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
