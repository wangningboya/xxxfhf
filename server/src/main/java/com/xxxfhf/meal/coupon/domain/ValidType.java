package com.xxxfhf.meal.coupon.domain;

/**
 * 有效期类型。
 *
 * <p>两种形态的到期时刻都由服务端算好写进 {@code user_coupon.expire_at}，
 * 判定只看那一列、不回查模板 —— 模板改了时长，已发出的券不受影响。
 */
public final class ValidType {

    private ValidType() {
    }

    /** 固定起止：{@code valid_start} ~ {@code valid_end}，与领取时间无关。活动券用这个 */
    public static final String FIXED = "FIXED";
    /** 领取后 N 天：{@code expire_at = 领取时刻 + N × 24 小时}，不按自然日切 */
    public static final String RELATIVE = "RELATIVE";

    public static boolean isValid(String type) {
        return FIXED.equals(type) || RELATIVE.equals(type);
    }

    public static String label(String type) {
        return RELATIVE.equals(type) ? "领取后生效" : "固定有效期";
    }
}
