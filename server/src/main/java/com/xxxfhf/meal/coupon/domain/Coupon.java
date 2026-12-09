package com.xxxfhf.meal.coupon.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * 优惠券**模板**。一种券一行（见 技术文档 2.15 / 优惠券需求.md 第二章）。
 *
 * <p>券型不是三个类型分支，而是「门槛 + 减免方式」两个参数的组合：
 * <table>
 *   <caption>三种叫法，两个参数</caption>
 *   <tr><th>券型</th><th>thresholdAmount</th><th>deductionMode</th></tr>
 *   <tr><td>满减</td><td>&gt; 0</td><td>{@link DeductionMode#AMOUNT}</td></tr>
 *   <tr><td>无门槛直减</td><td>0</td><td>{@link DeductionMode#AMOUNT}</td></tr>
 *   <tr><td>折扣</td><td>≥ 0</td><td>{@link DeductionMode#RATE}</td></tr>
 * </table>
 *
 * <p>{@code grantType} 只回答「有没有自动发放规则」，**不约束每一张券是谁发的**，
 * 详见 {@link GrantType} 的类注释。
 */
@TableName("coupon")
public class Coupon {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 券名，用户端原样展示。**不自动拼接** —— 自动拼出来的名字多半不是商家想说的话 */
    private String name;

    /** {@link DeductionMode#AMOUNT} / {@link DeductionMode#RATE} */
    private String deductionMode;

    /** 门槛（分），0 = 无门槛 */
    private Integer thresholdAmount;

    /** 固定减免（分），AMOUNT 时必填 > 0；RATE 时为空 */
    private Integer discountAmount;

    /** 折扣率，90 = 9 折，1~99；RATE 时必填，AMOUNT 时为空 */
    private Integer discountPercent;

    /** 折扣券封顶（分），为空 = 不封顶 */
    private Integer maxDiscountAmount;

    /** {@link ScopeType#ALL} / {@link ScopeType#CATEGORY} */
    private String scopeType;

    /** CATEGORY 时的分类**存值**逗号分隔（bento,homemade），不存项 ID */
    private String scopeValues;

    /** 发行总量（张），0 = 不限 */
    private Integer totalQty;

    /** 已发出张数，发放时条件更新 */
    private Integer issuedQty;

    /** 每人限领（张），0 = 不限 */
    private Integer perUserLimit;

    /** {@link ValidType#FIXED} / {@link ValidType#RELATIVE} */
    private String validType;

    /** 固定期起点，可带时分秒；留空时发放按「领取日 00:00:00」兜底 */
    private LocalDateTime validStart;
    /** 固定期终点，可带时分秒；留空时发放按「领取日 23:59:59」兜底 */
    private LocalDateTime validEnd;

    /**
     * RELATIVE 用：**生效后** N 个 {@link #durationUnit} 有效。
     *
     * <p>{@code DAY} 取 1~365，终点 = 第 N 天 23:59:59；{@code HOUR} 取 1~168，
     * 终点 = {@code start_at + N 小时}。原字段名 {@code valid_days}（v3.110 改名）——
     * 装小时数却叫 days 是最容易「看不出异常」的那类坑。
     */
    private Integer durationValue;

    /**
     * 时长单位，{@link DurationUnit#DAY} / {@link DurationUnit#HOUR}，空值按 {@code DAY}。
     *
     * <p><b>它决定起点要不要归零、终点要不要减一秒</b>，两件事必须成套做：
     * {@code DAY} 起点归零 00:00、终点 −1 秒；{@code HOUR} 起点保留领取时刻、终点不减。
     */
    private String durationUnit;

    /**
     * RELATIVE 的**生效延迟天数**：0 = 领取即生效，1~365，按自然日计（生效落在「领取日 + D 天」的 00:00）。
     *
     * <p>与 {@link #durationValue} 是**两个数字**：它只决定「哪天开始能用」，
     * 不占用有效时长 —— `delayDays = 2`、`durationValue = 5 DAY` 就是「第 3 天零点起可用，完整用满 5 个自然日」。
     * 写成「终点 = 领取 + N」的算法（微信卡券那套）会让用户实际只剩 3 天，商家按 5 天许诺、
     * 用户只拿到 3 天，事后无从解释。终点一律 `start_at + N 天 − 1 秒`。
     *
     * <p>可与 {@code HOUR} 组合（v3.110）：此时起点 = 领取时刻 + D 天，<b>保留时分秒</b>。
     *
     * <p>FIXED 时恒为 0（归零在 {@code CouponService.validateFace} 里做，不信前端传值）。
     */
    private Integer delayDays;

    /** {@link GrantType}：MANUAL 本期唯一取值 */
    private String grantType;

    /** {@link CouponStatus} */
    private String status;

    /** 内部备注，用户端不可见 */
    private String remark;

    private Long createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 门槛是否为零（无门槛券） */
    public boolean noThreshold() {
        return thresholdAmount == null || thresholdAmount <= 0;
    }

    public boolean isRate() {
        return DeductionMode.RATE.equals(deductionMode);
    }

    public boolean isCategoryScope() {
        return ScopeType.CATEGORY.equals(scopeType);
    }

    public boolean isActive() {
        return CouponStatus.ACTIVE.equals(status);
    }

    /** 不限量 */
    public boolean unlimitedQty() {
        return totalQty == null || totalQty <= 0;
    }

    /** 每人不限领 */
    public boolean unlimitedPerUser() {
        return perUserLimit == null || perUserLimit <= 0;
    }

    /* ---------------- getters / setters ---------------- */

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDeductionMode() {
        return deductionMode;
    }

    public void setDeductionMode(String deductionMode) {
        this.deductionMode = deductionMode;
    }

    public Integer getThresholdAmount() {
        return thresholdAmount;
    }

    public void setThresholdAmount(Integer thresholdAmount) {
        this.thresholdAmount = thresholdAmount;
    }

    public Integer getDiscountAmount() {
        return discountAmount;
    }

    public void setDiscountAmount(Integer discountAmount) {
        this.discountAmount = discountAmount;
    }

    public Integer getDiscountPercent() {
        return discountPercent;
    }

    public void setDiscountPercent(Integer discountPercent) {
        this.discountPercent = discountPercent;
    }

    public Integer getMaxDiscountAmount() {
        return maxDiscountAmount;
    }

    public void setMaxDiscountAmount(Integer maxDiscountAmount) {
        this.maxDiscountAmount = maxDiscountAmount;
    }

    public String getScopeType() {
        return scopeType;
    }

    public void setScopeType(String scopeType) {
        this.scopeType = scopeType;
    }

    public String getScopeValues() {
        return scopeValues;
    }

    public void setScopeValues(String scopeValues) {
        this.scopeValues = scopeValues;
    }

    public Integer getTotalQty() {
        return totalQty;
    }

    public void setTotalQty(Integer totalQty) {
        this.totalQty = totalQty;
    }

    public Integer getIssuedQty() {
        return issuedQty;
    }

    public void setIssuedQty(Integer issuedQty) {
        this.issuedQty = issuedQty;
    }

    public Integer getPerUserLimit() {
        return perUserLimit;
    }

    public void setPerUserLimit(Integer perUserLimit) {
        this.perUserLimit = perUserLimit;
    }

    public String getValidType() {
        return validType;
    }

    public void setValidType(String validType) {
        this.validType = validType;
    }

    public LocalDateTime getValidStart() {
        return validStart;
    }

    public void setValidStart(LocalDateTime validStart) {
        this.validStart = validStart;
    }

    public LocalDateTime getValidEnd() {
        return validEnd;
    }

    public void setValidEnd(LocalDateTime validEnd) {
        this.validEnd = validEnd;
    }

    public Integer getDurationValue() {
        return durationValue;
    }

    public void setDurationValue(Integer durationValue) {
        this.durationValue = durationValue;
    }

    public String getDurationUnit() {
        return durationUnit;
    }

    public void setDurationUnit(String durationUnit) {
        this.durationUnit = durationUnit;
    }

    public Integer getDelayDays() {
        return delayDays;
    }

    public void setDelayDays(Integer delayDays) {
        this.delayDays = delayDays;
    }

    public String getGrantType() {
        return grantType;
    }

    public void setGrantType(String grantType) {
        this.grantType = grantType;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(Long createdBy) {
        this.createdBy = createdBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
