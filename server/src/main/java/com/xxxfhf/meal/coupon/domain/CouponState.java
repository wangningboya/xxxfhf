package com.xxxfhf.meal.coupon.domain;

/**
 * 用户券实例的状态与合法迁移。
 *
 * <p>命名与 {@code OrderStatus} / {@code PayStatus} 一致：**表实体叫 {@code UserCoupon}，
 * 状态常量叫 {@code CouponState}**，两不相扰。
 *
 * <p><b>后三个是终态，不能改回 {@link #UNUSED}</b>：要补偿用户就再发一张新的 ——
 * 改状态会让「这张券到底什么时候被用掉的」永久失真，而那条时间正是退款与对账的依据。
 *
 * <p>迁移规则写在这里而不是散在 Service 里，理由与 {@code OrderStatus} 相同：
 * 判定散开后，加一条路径就会出现「这边能退、那边退不了」，而「这单取消了但券还是使用中」
 * 恰恰是最容易被用户发现的那类错。
 */
public final class CouponState {

    private CouponState() {
    }

    /** 可用 */
    public static final String UNUSED = "UNUSED";
    /** 已被某张订单占用，订单未终态。用户端显示「使用中 · 订单 XXX」 */
    public static final String LOCKED = "LOCKED";
    /** 已核销（订单已完成） */
    public static final String USED = "USED";
    /** 已过期 */
    public static final String EXPIRED = "EXPIRED";
    /** 商家撤回。**不在用户端出现** */
    public static final String REVOKED = "REVOKED";

    /** 终态：任何操作都不能把它们改回可用 */
    public static boolean isFinal(String status) {
        return USED.equals(status) || EXPIRED.equals(status) || REVOKED.equals(status);
    }

    /**
     * 是否计入「该用户已持有该模板的券数」（每人限领的判定）。
     *
     * <p>已使用的不计：一个人用完一张再发一张是正常回馈，不该被限领挡住。
     * 已过期 / 已撤回也不计 —— 它们已经无效了。**只有未使用与使用中的算持有**：
     * 使用中的券虽然此刻用不了，但订单可能被取消后退回；把他算成「没持有」，
     * 就能在这段时间里再发一张，退回后他手上就有两张。
     */
    public static boolean countsAsHeld(String status) {
        return UNUSED.equals(status) || LOCKED.equals(status);
    }

    public static String label(String status) {
        return switch (status == null ? "" : status) {
            case UNUSED -> "未使用";
            case LOCKED -> "使用中";
            case USED -> "已使用";
            case EXPIRED -> "已过期";
            case REVOKED -> "已撤回";
            default -> "未知";
        };
    }

    /** 用户端可见的状态（已撤回的不出现） */
    public static boolean visibleToUser(String status) {
        return !REVOKED.equals(status);
    }
}
