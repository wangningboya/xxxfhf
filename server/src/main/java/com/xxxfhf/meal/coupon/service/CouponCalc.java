package com.xxxfhf.meal.coupon.service;

import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.ScopeType;
import com.xxxfhf.meal.order.domain.OrderItem;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 优惠券的金额试算，**唯一出处**。
 *
 * <p>下单与确认页试算必须调同一个方法。试算用一套、下单用另一套，用户会经历
 * 「页面上减了 3 元，提交后只减了 2 元」—— 这是最招投诉的一类不一致，
 * 而且两边各自看都「算对了」，事后无从判断哪边错。
 *
 * <p><b>与 {@code MoneyCalc} 的分工</b>：{@code CouponCalc} 只算优惠，不碰订单；
 * {@code MoneyCalc} 读订单的 {@code discount_amount} 列，**不重算优惠、不读券表** ——
 * 它算的是已成事实的账，优惠在落单那一刻已经冻进订单了。
 *
 * <p>无状态、无依赖、无副作用：可以被单测直接钉住，不必起 Spring。
 */
public final class CouponCalc {

    private CouponCalc() {
    }

    /**
     * 「未生效」文案里的时刻之一：只写月-日，与「我的券」卡片一致。
     *
     * <p>另一支 {@link #FULL_FMT} 露到分 —— 用哪个不由调用方决定，由**数据本身**决定，
     * 见 {@link #startText}。同一个起点在四处文案里必须写成同一句话。
     */
    private static final DateTimeFormatter NOT_YET_FMT = DateTimeFormatter.ofPattern("MM-dd");

    /** 带时分的月-日。年不写：券的有效期不跨年，多写一个年份只是噪音 */
    private static final DateTimeFormatter FULL_FMT = DateTimeFormatter.ofPattern("MM-dd HH:mm");

    /**
     * 起点时刻的可读形式：**精度跟随数据**。
     *
     * <p>按天券的起点永远是 `00:00`，写「12-10」就够了；`HOUR` 券配了延迟时，
     * 起点是「领取时刻 + D 天」，会带时分 —— 这时只写「12-11」就是在骗人：
     * 用户 12-11 一早打开小程序，看到的是一张「今天生效」却下不了单的券。
     *
     * <p>反过来说，判据只能看「这一列的值长什么样」，不能看「这张券是什么类型」——
     * 后者要求调用方也懂有效期模型，四处调用迟早有一处忘了传。
     */
    static String startText(LocalDateTime start) {
        if (start == null) {
            return "";
        }
        return start.toLocalTime().equals(LocalTime.MIDNIGHT)
                ? start.format(NOT_YET_FMT) : start.format(FULL_FMT);
    }

    /**
     * 终点时刻的可读形式：`23:59:59` 认作「按天券的最后一天」，只写日期。
     *
     * <p>`HOUR` 券「2 小时」的终点一定不是 `23:59:59`（除非恰好撞上），所以它会露到分，
     * 这正是要的效果：一张 13:23 领的 2 小时券，写成「12-09 至 12-09 可用」读者会以为全天可用。
     */
    static String endText(LocalDateTime end) {
        if (end == null) {
            return "";
        }
        return end.toLocalTime().equals(LocalTime.of(23, 59, 59))
                ? end.format(NOT_YET_FMT) : end.format(FULL_FMT);
    }

    /** 不可用原因。{@link #OK} 之外的几项都对应确认页上的一句人话 */
    public enum Reason {
        OK,
        /** 券已过期（按 user_coupon.expire_at 判，不看模板） */
        EXPIRED,
        /** 券还没到生效时刻（延迟生效券，按 user_coupon.start_at 判） */
        NOT_YET,
        /** 本单没有一分钱落在适用范围内（全是不适用分类，或明细为空） */
        SCOPE_EMPTY,
        /** 可用金额未达门槛 */
        BELOW_THRESHOLD
    }

    /**
     * 一张券对一单的试算结果。
     *
     * @param applyAmount    抵扣基数（分）：适用范围内商品金额 + 规格差价，**不含配送费**
     * @param discountAmount 实际减免（分）：已封顶、已舍入、已保证至少付 1 分
     * @param shortfall      还差多少才达门槛（分）；{@link Reason#BELOW_THRESHOLD} 时有意义
     * @param notBefore      生效时刻，仅 {@link Reason#NOT_YET} 时用于文案；其余为 null
     */
    public record Result(boolean usable, Reason reason, int applyAmount, int discountAmount,
                         int shortfall, LocalDateTime notBefore) {

        /** 不可用时给用户看的一句话；可用时为空串 */
        public String reasonText() {
            return switch (reason) {
                case OK -> "";
                case EXPIRED -> "这张券已过期";
                case NOT_YET -> notBefore == null
                        ? "这张券还没到生效日期"
                        : startText(notBefore) + " 才生效";
                case SCOPE_EMPTY -> "本单商品不适用于这张券";
                case BELOW_THRESHOLD -> "还差 ¥" + yuan(shortfall) + " 可用";
            };
        }

        public static Result unusable(Reason reason, int applyAmount, int shortfall) {
            return new Result(false, reason, applyAmount, 0, shortfall, null);
        }

        public static Result notYet(int applyAmount, LocalDateTime startAt) {
            return new Result(false, Reason.NOT_YET, applyAmount, 0, 0, startAt);
        }
    }

    /**
     * 该券对本单的**可用金额**（分）。
     *
     * <p>口径（优惠券需求 2.5）：
     * <pre>
     * applyAmount = Σ（适用范围内每行 (单价 + 规格差价) × 份数）
     * </pre>
     * <ul>
     *   <li><b>配送费一律不参与</b>：它不在 items 里，天然被排除。允许抵配送费等于
     *       店里既让了商品钱、又白贴一趟运费，而「配送费」这个配置项也就名存实亡；</li>
     *   <li><b>分类券按 {@code items[].category} 快照过滤</b>，不看盒饭当前分类 ——
     *       商家改分类不能让历史统计漂移；</li>
     *   <li>历史订单没有 category，归「未分类」：对分类券而言就是不适用（不可用），
     *       而不是「当作全适用」。猜错的统计比空着更糟。</li>
     * </ul>
     */
    public static int applyAmount(List<OrderItem> items, Coupon coupon) {
        if (items == null || items.isEmpty() || coupon == null) {
            return 0;
        }
        Set<String> scope = scopeOf(coupon);
        int sum = 0;
        for (OrderItem item : items) {
            if (item == null) {
                continue;
            }
            if (coupon.isCategoryScope() && !scope.contains(trim(item.category()))) {
                continue;
            }
            int perUnit = item.priceOrZero() + specDelta(item);
            sum += perUnit * item.qtyOrZero();
        }
        return sum;
    }

    /**
     * 减免额（分）：判门槛 → 固定额 / 折扣率 → 封顶 → 四舍五入到分 → 兜底至少付 1 分。
     *
     * <p><b>为什么四舍五入而不是向下取整</b>：15 元的单打 9 折，让利正好 1.5 元；
     * 向下取整变成 1.49 元、应付 13.51 元 —— 用户在收银台前算不出这个数，
     * 只会觉得「说好的 9 折呢」。四舍五入对账也更容易解释。
     *
     * <p><b>为什么必须有「至少付 1 分」的兜底</b>：优惠 ≥ 订单金额会产生 <b>0 元单</b>，
     * 而 0 元单会直接击穿六桶 —— 「未收」桶里挂一笔 0 元的单，商家点「确认收款」都显得荒谬，
     * 且 {@code totalAmount = 0} 会让勾稽恒等式的边界全部需要重判。一条兜底把这类
     * 丑东西挡在门外，比事后在每个消费方加 {@code if (amount > 0)} 便宜得多。
     *
     * @param applyAmount 可用金额（分），见 {@link #applyAmount}
     */
    public static int discountOf(int applyAmount, Coupon coupon) {
        if (applyAmount <= 0 || coupon == null) {
            return 0;
        }
        int theoretical;
        if (coupon.isRate()) {
            int percent = coupon.getDiscountPercent() == null ? 100 : coupon.getDiscountPercent();
            // 减免比例 = 100 − 折扣率；9 折（90）即减 10%
            int offPercent = Math.max(0, 100 - percent);
            theoretical = BigDecimal.valueOf(applyAmount)
                    .multiply(BigDecimal.valueOf(offPercent))
                    .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP)
                    .intValue();
            Integer cap = coupon.getMaxDiscountAmount();
            if (cap != null && cap > 0) {
                theoretical = Math.min(theoretical, cap);
            }
        } else {
            theoretical = coupon.getDiscountAmount() == null ? 0 : coupon.getDiscountAmount();
        }
        // 至少付 1 分：可用金额 3 元的单，5 元券只减 2.99
        int hardCap = applyAmount - 1;
        int discount = Math.min(theoretical, hardCap);
        return Math.max(0, discount);
    }

    /**
     * 完整评估：可用性、不可用原因、可用金额、减免额 —— 确认页与下单共用这一个入口。
     *
     * <p><b>时间判定的两个坑</b>：
     * <ol>
     *   <li>「未生效」与「已过期」必须分开：都返回不可用，但一个说「12-10 才生效」（等两天就有了），
     *       一个说「已过期」（这张券废了）。同一句话会让用户对其中一半做出错误动作。</li>
     *   <li>判定顺序：先时间、后金额。反过来会先给用户报「本单不适用」，而真实原因是券还没生效 ——
     *       他照着提示换商品，换完发现还是不能用。</li>
     * </ol>
     *
     * @param startAt  这张**券实例**的生效时刻；为空按「已生效」处理（v1.92 之前的存量数据没有这一列）
     * @param expireAt 这张**券实例**的到期时刻（不是模板的有效期）；为空按不过期处理（不该出现，
     *                 但历史数据可能有）
     * @param now      判定基准。用服务端时间，与截单判定同一条规矩（客户端时钟不可信）
     */
    public static Result evaluate(List<OrderItem> items, Coupon coupon,
                                  LocalDateTime startAt, LocalDateTime expireAt, LocalDateTime now) {
        int apply = applyAmount(items, coupon);
        if (startAt != null && now != null && startAt.isAfter(now)) {
            return Result.notYet(apply, startAt);
        }
        if (expireAt != null && now != null && !expireAt.isAfter(now)) {
            return Result.unusable(Reason.EXPIRED, apply, 0);
        }
        if (apply <= 0) {
            return Result.unusable(Reason.SCOPE_EMPTY, 0, 0);
        }
        int threshold = coupon.getThresholdAmount() == null ? 0 : coupon.getThresholdAmount();
        if (apply < threshold) {
            return Result.unusable(Reason.BELOW_THRESHOLD, apply, threshold - apply);
        }
        int discount = discountOf(apply, coupon);
        if (discount <= 0) {
            // 券面参数错到算不出减免（如 AMOUNT 型没填金额）：当作不可用，不要给出一个 0 元优惠的「成功」
            return Result.unusable(Reason.SCOPE_EMPTY, apply, 0);
        }
        return new Result(true, Reason.OK, apply, discount, 0, null);
    }

    /** 单行的规格差价合计（分，未乘份数） */
    private static int specDelta(OrderItem item) {
        if (item.specs() == null || item.specs().isEmpty()) {
            return 0;
        }
        int delta = 0;
        for (OrderItem.Spec spec : item.specs()) {
            delta += spec.priceDelta() == null ? 0 : spec.priceDelta();
        }
        return delta;
    }

    /** 分类券的适用分类集合（字典存值）；解析结果为空的 CATEGORY 券等于不适用任何商品 */
    private static Set<String> scopeOf(Coupon coupon) {
        Set<String> values = new HashSet<>();
        String raw = coupon.getScopeValues();
        if (raw == null || raw.isBlank()) {
            return values;
        }
        for (String part : raw.split(",")) {
            String value = trim(part);
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    /** 分 → 元展示：整数元不带小数，非整数元保留两位。与两端页面的写法一致 */
    static String yuan(int cent) {
        int abs = Math.abs(cent);
        int yuanPart = abs / 100;
        int fenPart = abs % 100;
        String sign = cent < 0 ? "-" : "";
        if (fenPart == 0) {
            return sign + yuanPart;
        }
        return sign + yuanPart + "." + (fenPart < 10 ? "0" + fenPart : String.valueOf(fenPart));
    }

    /** 券的减免说明（用户端展示），如「减 ¥3」「9 折，最高减 ¥5」 */
    public static String deductionText(Coupon coupon) {
        if (coupon == null) {
            return "";
        }
        if (coupon.isRate()) {
            int percent = coupon.getDiscountPercent() == null ? 100 : coupon.getDiscountPercent();
            String base = trimPercent(percent) + " 折";
            Integer cap = coupon.getMaxDiscountAmount();
            return cap != null && cap > 0 ? base + "，最高减 ¥" + yuan(cap) : base;
        }
        int amount = coupon.getDiscountAmount() == null ? 0 : coupon.getDiscountAmount();
        return "减 ¥" + yuan(amount);
    }

    /** 门槛说明：0 为「无门槛」，否则「满 ¥20 可用」 */
    public static String thresholdText(Coupon coupon) {
        if (coupon == null || coupon.noThreshold()) {
            return "无门槛";
        }
        return "满 ¥" + yuan(coupon.getThresholdAmount()) + " 可用";
    }

    /** 90 → "9"，85 → "8.5"：折扣率在页面上不写成「9.0 折」 */
    private static String trimPercent(int percent) {
        if (percent % 10 == 0) {
            return String.valueOf(percent / 10);
        }
        return String.valueOf(percent / 10.0);
    }

    /** 适用范围说明（用户端展示）。分类名由调用方按字典翻译后传入，本类不依赖字典 */
    public static String scopeText(Coupon coupon, List<String> categoryLabels) {
        if (coupon == null || !coupon.isCategoryScope()) {
            return "全部商品";
        }
        if (categoryLabels == null || categoryLabels.isEmpty()) {
            return ScopeType.CATEGORY.equals(coupon.getScopeType()) ? "指定商品" : "全部商品";
        }
        return "仅限" + String.join("、", categoryLabels);
    }
}
