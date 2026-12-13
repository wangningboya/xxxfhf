package com.xxxfhf.meal.user.domain;

/**
 * 用户审核状态。与《需求文档》第二章的一致。
 */
public final class AuditStatus {

    private AuditStatus() {
    }

    /** 已进入、待商家审核：只能浏览，不能下单 */
    public static final String PENDING = "pending";
    /** 审核通过，可下单 */
    public static final String APPROVED = "approved";
    /** 驳回，需联系群管理员 */
    public static final String REJECTED = "rejected";
    /** 被禁用 */
    public static final String DISABLED = "disabled";
    /**
     * 用户自助注销（v3.121 / 需求 4.17）。
     *
     * <p>与 {@link #DISABLED} 分开是为了区分「商家停用的人」与「自己走掉的人」：后者是**终态**，
     * 不可恢复、不可重新审核、不可指定为商家，后台「全部状态」也不含它。
     * 有订单的账号只做匿名化（昵称「已注销」、openid 等置空），行必须留着当交易凭证。
     */
    public static final String DELETED = "deleted";
}
