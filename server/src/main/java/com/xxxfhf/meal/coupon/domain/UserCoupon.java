package com.xxxfhf.meal.coupon.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * 用户券**实例**。一张券发一次一行，状态机、锁放、核销都在这里
 * （见 技术文档 2.16 / 优惠券需求.md 第四章）。
 *
 * <p><b>为什么不设 source（来源）列</b>：这张券「谁发的」由 {@link #operatorId} 回答
 * （0 = 系统、非 0 = 商家 user_id），比一个枚举多一层信息 —— 哪个店员发的。
 * 曾经设过的 {@code source} 要求「与模板 grant_type 一致」，会让商家手动补发一张
 * 自动券陷入两难（填模板值撞唯一键、填实际值违反一致性），那是自造的约束，已删除。
 */
@TableName("user_coupon")
public class UserCoupon {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long couponId;
    private Long userId;

    /** {@link CouponState} */
    private String status;

    private LocalDateTime receivedAt;

    /**
     * 生效时刻，**发放时算好写死**。
     *
     * <p>{@code FIXED} = {@code valid_start} 当天 00:00；{@code RELATIVE} = 领取时刻 + 模板的
     * {@code delay_days} 天。未到这一刻的券是「未生效」：**不能锁券、不进可用列表、不计角标**，
     * 但仍要在「我的券·未使用」里显示并注明生效日期 —— 藏起来用户会以为系统吞了券。
     *
     * <p>与 {@link #expireAt} 一样，退回顺延时两列一起推（只推一列等于每次取消白赚一段可用期）。
     */
    private LocalDateTime startAt;

    /**
     * 到期时刻，**发放时算好写死**。
     *
     * <p>判定只看这一列、不回查模板：模板改了有效期时长，已发出的券不受影响。
     * 相对有效期券被退回时顺延被锁定的时长（见 {@code CouponService} 的释放逻辑）。
     */
    private LocalDateTime expireAt;

    /**
     * 发放幂等键，**唯一**。前缀由发起者决定，与模板 grantType 无关：
     * <pre>
     * 商家手动发 manual:{couponId}:{batchNo}:{userId}   ← 同批同人只一行
     * 系统自动发 newbie:{couponId}:{userId}            ← 本期不产生
     *            count:{couponId}:{userId}:{周期键}     ← 本期不产生
     * </pre>
     */
    private String grantKey;

    /** 手动发券批次号（一次提交一个），核销明细与操作记录用它串起来 */
    private String batchNo;

    /** 占用它的订单；未被占用时为空 */
    private Long lockOrderId;
    private LocalDateTime lockedAt;

    private Long usedOrderId;
    private LocalDateTime usedAt;

    /** 被退回次数。仅观测用（判断「这张券是不是老被同一人下单又取消」），不参与任何校验 */
    private Integer releasedCount;

    /**
     * 这一张券**谁发出去的**：0 = 系统自动发，非 0 = 商家 user_id（同时是撤回操作人）。
     *
     * <p>「来源」只认这一列 —— 统计「人发 / 系统发」、追查「哪个店员发的」都按它。
     */
    private Long operatorId;

    /** 撤回原因（内部可见，不发给用户）；只在撤回时写入，其余状态为空 */
    private String revokeReason;

    private LocalDateTime createdAt;

    public boolean isUnused() {
        return CouponState.UNUSED.equals(status);
    }

    public boolean isLocked() {
        return CouponState.LOCKED.equals(status);
    }

    /* ---------------- getters / setters ---------------- */

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getCouponId() {
        return couponId;
    }

    public void setCouponId(Long couponId) {
        this.couponId = couponId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getReceivedAt() {
        return receivedAt;
    }

    public void setReceivedAt(LocalDateTime receivedAt) {
        this.receivedAt = receivedAt;
    }

    public LocalDateTime getStartAt() {
        return startAt;
    }

    public void setStartAt(LocalDateTime startAt) {
        this.startAt = startAt;
    }

    public LocalDateTime getExpireAt() {
        return expireAt;
    }

    public void setExpireAt(LocalDateTime expireAt) {
        this.expireAt = expireAt;
    }

    public String getGrantKey() {
        return grantKey;
    }

    public void setGrantKey(String grantKey) {
        this.grantKey = grantKey;
    }

    public String getBatchNo() {
        return batchNo;
    }

    public void setBatchNo(String batchNo) {
        this.batchNo = batchNo;
    }

    public Long getLockOrderId() {
        return lockOrderId;
    }

    public void setLockOrderId(Long lockOrderId) {
        this.lockOrderId = lockOrderId;
    }

    public LocalDateTime getLockedAt() {
        return lockedAt;
    }

    public void setLockedAt(LocalDateTime lockedAt) {
        this.lockedAt = lockedAt;
    }

    public Long getUsedOrderId() {
        return usedOrderId;
    }

    public void setUsedOrderId(Long usedOrderId) {
        this.usedOrderId = usedOrderId;
    }

    public LocalDateTime getUsedAt() {
        return usedAt;
    }

    public void setUsedAt(LocalDateTime usedAt) {
        this.usedAt = usedAt;
    }

    public Integer getReleasedCount() {
        return releasedCount;
    }

    public void setReleasedCount(Integer releasedCount) {
        this.releasedCount = releasedCount;
    }

    public Long getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(Long operatorId) {
        this.operatorId = operatorId;
    }

    public String getRevokeReason() {
        return revokeReason;
    }

    public void setRevokeReason(String revokeReason) {
        this.revokeReason = revokeReason;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
