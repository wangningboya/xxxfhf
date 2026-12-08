package com.xxxfhf.meal.coupon.domain;

/**
 * 券模板状态。
 *
 * <p><b>停发只影响新发放，已发出的券照常可用</b>：强制作废已发出的券会引发投诉，
 * 而「我不想再发了」和「我要把发出去的收回来」本来就是两件事 —— 后者有
 * {@link UserCoupon#STATUS_REVOKED} 逐张撤回这条专门的路。
 */
public final class CouponStatus {

    private CouponStatus() {
    }

    /** 草稿：可以编辑，但不能发放 */
    public static final String DRAFT = "DRAFT";
    /** 进行中：唯一可以发放的状态 */
    public static final String ACTIVE = "ACTIVE";
    /** 已停发：不能再发新的，已发出的照常可用 */
    public static final String STOPPED = "STOPPED";

    public static boolean isValid(String status) {
        return DRAFT.equals(status) || ACTIVE.equals(status) || STOPPED.equals(status);
    }

    public static String label(String status) {
        return switch (status == null ? "" : status) {
            case DRAFT -> "草稿";
            case ACTIVE -> "进行中";
            case STOPPED -> "已停发";
            default -> "未知";
        };
    }
}
