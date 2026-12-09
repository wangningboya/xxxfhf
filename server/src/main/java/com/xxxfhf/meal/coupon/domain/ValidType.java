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

    /** 固定起止：{@code valid_start} ~ {@code valid_end}，与领取时间无关，两端都可以带时分秒。活动券用这个 */
    public static final String FIXED = "FIXED";
    /**
     * 领取后生效：起点看 {@code delay_days}，有效时长看 {@code duration_value} + {@code duration_unit}。
     *
     * <p>{@link DurationUnit#DAY}：{@code start_at = (领取日 + D 天) 00:00}、{@code expire_at = start_at + N 天 − 1 秒}；
     * {@link DurationUnit#HOUR}：{@code start_at = 领取时刻 + D 天}（<b>不归零</b>）、{@code expire_at = start_at + N 小时}（<b>不减 1 秒</b>）。
     */
    public static final String RELATIVE = "RELATIVE";

    public static boolean isValid(String type) {
        return FIXED.equals(type) || RELATIVE.equals(type);
    }

    public static String label(String type) {
        return RELATIVE.equals(type) ? "领取后生效" : "固定有效期";
    }
}
