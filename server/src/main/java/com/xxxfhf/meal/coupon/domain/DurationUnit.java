package com.xxxfhf.meal.coupon.domain;

/**
 * 相对有效期的**时长单位**（{@code coupon.duration_unit}）。
 *
 * <p>与 {@link ValidType} 同风格的常量类，不用 enum —— 库里存字符串、MyBatis 直接映射，
 * 多一层 enum 转换只会多一处「值对不上」的可能。
 *
 * <p><b>这个字段决定 {@code start_at} 要不要归零、{@code expire_at} 要不要减一秒</b>，
 * 两者必须成套：
 * <table>
 *   <caption>按天与按小时的两套动作</caption>
 *   <tr><th>单位</th><th>start_at</th><th>expire_at</th></tr>
 *   <tr><td>{@link #DAY}</td><td>归零到 00:00:00</td><td>+ N 天 − 1 秒</td></tr>
 *   <tr><td>{@link #HOUR}</td><td><b>保留领取时刻到秒</b></td><td>+ N 小时（不减）</td></tr>
 * </table>
 *
 * <p>为什么 HOUR 不能归零：「2 小时」的全部意义就是「从领到那一刻开始倒计时」。
 * 归零后 {@code delay_days = 0} 的券在下午 3 点领到手就是 {@code 00:00 ~ 02:00}，
 * <b>发出来就已经过期</b>（库里 UNUSED、页面显示可用、一进结算判过期）。
 */
public final class DurationUnit {

    private DurationUnit() {
    }

    /** 按天：N 天 = N 个完整自然日，起点 00:00、终点第 N 天 23:59:59 */
    public static final String DAY = "DAY";
    /** 按小时：N 小时从领取时刻起算，起点带时分秒、终点不减一秒 */
    public static final String HOUR = "HOUR";

    /** 空值按天处理：加字段之前的数据全是按天的 */
    public static String of(String unit) {
        return HOUR.equalsIgnoreCase(unit) ? HOUR : DAY;
    }

    public static boolean isHour(String unit) {
        return HOUR.equalsIgnoreCase(unit);
    }

    /** 该单位下 {@code duration_value} 的合法上限（含） */
    public static int maxValue(String unit) {
        return isHour(unit) ? 168 : 365;
    }

    /** 该单位下 {@code duration_value} 的合法下限（含） */
    public static int minValue(String unit) {
        return 1;
    }

    public static String label(String unit) {
        return isHour(unit) ? "小时" : "天";
    }
}
