package com.xxxfhf.meal.coupon.service;

import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.ScopeType;
import com.xxxfhf.meal.order.domain.OrderItem;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 优惠券金额试算（{@link CouponCalc}）。
 *
 * <p>这个类不碰 Spring、不碰数据库，所以每个口径都能被彻底钉住 ——
 * 而它是整个模块唯一会「算错钱」的地方，其余问题都只是显示不对。
 *
 * <p>四类断言缺一不可：**抵扣基数**（分类混装、不含配送费）、**减免额**
 * （门槛 / 封顶 / 舍入 / 一分钱兜底）、**可用性判定**（过期 / 不适用 / 未达门槛）、
 * **文案与试算一致**。
 */
class CouponCalcTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 7, 20, 0);

    /**
     * 旧形态的调用：不带 {@code startAt}（= 已生效），只验金额与到期。
     *
     * <p>v1.93 起 {@link CouponCalc#evaluate} 多了「生效时刻」一个参数 —— 未生效与已过期
     * 是两种不同的不可用。这个重载让原有的金额类用例保持原样，避免为了加一个参数
     * 把三十条断言全部重写（重写三十条断言的过程本身就是引入新错的过程）。
     */
    private static CouponCalc.Result evaluate(List<OrderItem> items, Coupon coupon,
                                              LocalDateTime expireAt, LocalDateTime now) {
        return CouponCalc.evaluate(items, coupon, null, expireAt, now);
    }

    /* ==================== 抵扣基数 ==================== */

    @Nested
    @DisplayName("抵扣基数 applyAmount")
    class ApplyAmount {

        @Test
        @DisplayName("全单券：商品 + 规格差价 × 份数，配送费不计（items 里本来就没有配送费）")
        void allScope() {
            List<OrderItem> items = List.of(
                    item(1L, "红烧肉饭", 1500, 2, "bento", 300),
                    item(2L, "素菜", 500, 1, "homemade", 0));
            assertThat(CouponCalc.applyAmount(items, allCoupon()))
                    // (1500 + 300) × 2 + 500 = 4100
                    .isEqualTo(4100);
        }

        @Test
        @DisplayName("分类券：只算所选分类，别的分类一分不算")
        void categoryScope() {
            List<OrderItem> items = List.of(
                    item(1L, "红烧肉饭", 1200, 1, "bento", 0),
                    item(2L, "自制菜", 1500, 1, "homemade", 0));
            Coupon coupon = categoryCoupon("bento");
            assertThat(CouponCalc.applyAmount(items, coupon)).isEqualTo(1200);
        }

        @Test
        @DisplayName("分类券多选：bento,homemade 两类都算")
        void categoryScopeMulti() {
            List<OrderItem> items = List.of(
                    item(1L, "红烧肉饭", 1200, 1, "bento", 0),
                    item(2L, "自制菜", 1500, 1, "homemade", 0),
                    item(3L, "饮料", 300, 1, "drink", 0));
            Coupon coupon = categoryCoupon("bento, homemade");
            assertThat(CouponCalc.applyAmount(items, coupon)).isEqualTo(2700);
        }

        @Test
        @DisplayName("分类券：分类带空格与重复项也能正确解析")
        void categoryScopeTrimsAndDedupes() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 1200, 1, "bento", 0));
            Coupon coupon = categoryCoupon(" bento , bento ");
            assertThat(CouponCalc.applyAmount(items, coupon)).isEqualTo(1200);
        }

        @Test
        @DisplayName("历史订单没有 category：分类券当作不适用，不猜成全适用")
        void legacyItemWithoutCategory() {
            List<OrderItem> items = List.of(item(1L, "卤肉饭", 1500, 1, null, 0));
            assertThat(CouponCalc.applyAmount(items, categoryCoupon("bento"))).isZero();
            // 全单券不受影响：它本来就不看分类
            assertThat(CouponCalc.applyAmount(items, allCoupon())).isEqualTo(1500);
        }

        @Test
        @DisplayName("分类券选值为空：不适用任何商品（配错了就不可用，不是「全适用」）")
        void categoryScopeEmpty() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 1200, 1, "bento", 0));
            assertThat(CouponCalc.applyAmount(items, categoryCoupon(""))).isZero();
        }

        @Test
        @DisplayName("明细为空：0")
        void emptyItems() {
            assertThat(CouponCalc.applyAmount(List.of(), allCoupon())).isZero();
            assertThat(CouponCalc.applyAmount(null, allCoupon())).isZero();
        }

        @Test
        @DisplayName("份数为 0 或为空：该行不计，但不会抛异常")
        void zeroQty() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 1500, 0, "bento", 0));
            assertThat(CouponCalc.applyAmount(items, allCoupon())).isZero();
        }
    }

    /* ==================== 减免额 ==================== */

    @Nested
    @DisplayName("减免额 discountOf")
    class Discount {

        @Test
        @DisplayName("满减券：满 20 减 3，25 元的单减 3 元")
        void fixedAmount() {
            assertThat(CouponCalc.discountOf(2500, amountCoupon(2000, 300))).isEqualTo(300);
        }

        @Test
        @DisplayName("无门槛直减：门槛 0，3 元券对 25 元的单减 3 元")
        void noThresholdCoupon() {
            assertThat(CouponCalc.discountOf(2500, amountCoupon(0, 300))).isEqualTo(300);
        }

        @Test
        @DisplayName("9 折券：15 元的单减 1.5 元（四舍五入到分，正好 150）")
        void rateCouponHalf() {
            assertThat(CouponCalc.discountOf(1500, rateCoupon(90, null))).isEqualTo(150);
        }

        @Test
        @DisplayName("9 折券封顶 5 元：60 元的单理论减 6 元，实减 5 元")
        void rateCouponCapped() {
            assertThat(CouponCalc.discountOf(6000, rateCoupon(90, 500))).isEqualTo(500);
        }

        @Test
        @DisplayName("折扣券未达封顶：60 元的单打 8 折减 12 元，封顶 5 元时减 5 元")
        void rateCouponCapApplies() {
            assertThat(CouponCalc.discountOf(6000, rateCoupon(80, 500))).isEqualTo(500);
            // 20 元的单打 8 折减 4 元，未到封顶
            assertThat(CouponCalc.discountOf(2000, rateCoupon(80, 500))).isEqualTo(400);
        }

        @Test
        @DisplayName("舍入是 HALF_UP 而不是向下取整：333 分打 5 折减 167 分（不是 166）")
        void roundingHalfUp() {
            // 333 × 50% = 166.5 → 167
            assertThat(CouponCalc.discountOf(333, rateCoupon(50, null))).isEqualTo(167);
            // 335 × 10% = 33.5 → 34
            assertThat(CouponCalc.discountOf(335, rateCoupon(90, null))).isEqualTo(34);
        }

        @Test
        @DisplayName("一分钱兜底：5 元券打 3 元的单，只减 2.99，至少付 1 分")
        void pennyFloor() {
            assertThat(CouponCalc.discountOf(300, amountCoupon(0, 500))).isEqualTo(299);
        }

        @Test
        @DisplayName("一分钱兜底也管折扣券：1 分钱的单打 1 折也不能减成 0")
        void pennyFloorRate() {
            assertThat(CouponCalc.discountOf(1, rateCoupon(10, null))).isZero();
            // 可用金额 2 分、1 折（减 90%）理论减 2 分，兜底为 1 分
            assertThat(CouponCalc.discountOf(2, rateCoupon(10, null))).isEqualTo(1);
        }

        @Test
        @DisplayName("可用金额为 0：减 0，不产出负数")
        void zeroApplyAmount() {
            assertThat(CouponCalc.discountOf(0, amountCoupon(0, 300))).isZero();
            assertThat(CouponCalc.discountOf(-100, amountCoupon(0, 300))).isZero();
        }

        @Test
        @DisplayName("券参数缺失（AMOUNT 型没填金额）：减 0，不抛异常")
        void missingAmount() {
            Coupon coupon = amountCoupon(0, 300);
            coupon.setDiscountAmount(null);
            assertThat(CouponCalc.discountOf(2500, coupon)).isZero();
        }
    }

    /* ==================== 可用性 ==================== */

    @Nested
    @DisplayName("可用性 evaluate")
    class Evaluate {

        @Test
        @DisplayName("可用：满 20 减 3，25 元的单")
        void usable() {
            CouponCalc.Result result = evaluate(
                    List.of(item(1L, "红烧肉饭", 2500, 1, "bento", 0)),
                    amountCoupon(2000, 300), NOW.plusDays(3), NOW);
            assertThat(result.usable()).isTrue();
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.OK);
            assertThat(result.applyAmount()).isEqualTo(2500);
            assertThat(result.discountAmount()).isEqualTo(300);
            assertThat(result.reasonText()).isEmpty();
        }

        @Test
        @DisplayName("未达门槛：还差多少要能算出来，且给出「还差 ¥5 可用」")
        void belowThreshold() {
            CouponCalc.Result result = evaluate(
                    List.of(item(1L, "红烧肉饭", 1500, 1, "bento", 0)),
                    amountCoupon(2000, 300), NOW.plusDays(3), NOW);
            assertThat(result.usable()).isFalse();
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.BELOW_THRESHOLD);
            assertThat(result.shortfall()).isEqualTo(500);
            assertThat(result.discountAmount()).isZero();
            assertThat(result.reasonText()).isEqualTo("还差 ¥5 可用");
        }

        @Test
        @DisplayName("分类混装：12 元盒饭 + 15 元自制菜，「仅限盒饭满 20 减 3」不可用")
        void categoryMixed() {
            List<OrderItem> items = List.of(
                    item(1L, "红烧肉饭", 1200, 1, "bento", 0),
                    item(2L, "自制菜", 1500, 1, "homemade", 0));
            Coupon coupon = categoryCoupon("bento");
            coupon.setThresholdAmount(2000);
            CouponCalc.Result result = evaluate(items, coupon,
                    NOW.plusDays(3), NOW);
            assertThat(result.usable()).isFalse();
            // 只差 8 元，不是按整单 27 元算出的「已达门槛」
            assertThat(result.applyAmount()).isEqualTo(1200);
            assertThat(result.shortfall()).isEqualTo(800);
        }

        @Test
        @DisplayName("全是不适用分类：原因是不适用，不是未达门槛")
        void scopeEmpty() {
            List<OrderItem> items = List.of(item(1L, "自制菜", 1500, 1, "homemade", 0));
            CouponCalc.Result result = evaluate(items, categoryCoupon("bento"),
                    NOW.plusDays(3), NOW);
            assertThat(result.usable()).isFalse();
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.SCOPE_EMPTY);
            assertThat(result.reasonText()).isEqualTo("本单商品不适用于这张券");
        }

        @Test
        @DisplayName("已过期：到期时刻恰好等于现在也算过期（判定用 !isAfter）")
        void expired() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 2500, 1, "bento", 0));
            CouponCalc.Result result = evaluate(items, amountCoupon(2000, 300), NOW, NOW);
            assertThat(result.usable()).isFalse();
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.EXPIRED);
            assertThat(result.reasonText()).isEqualTo("这张券已过期");
        }

        @Test
        @DisplayName("过期判定先于门槛判定：过期券不要提示「还差 5 元」")
        void expiredBeforeThreshold() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 1500, 1, "bento", 0));
            CouponCalc.Result result = evaluate(items, amountCoupon(2000, 300),
                    NOW.minusSeconds(1), NOW);
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.EXPIRED);
        }

        @Test
        @DisplayName("到期时刻为空：按不过期处理（历史脏数据不阻断下单）")
        void nullExpire() {
            CouponCalc.Result result = evaluate(
                    List.of(item(1L, "红烧肉饭", 2500, 1, "bento", 0)),
                    amountCoupon(2000, 300), null, NOW);
            assertThat(result.usable()).isTrue();
        }

        @Test
        @DisplayName("试算与写入同源：evaluate 的 discountAmount 与 discountOf 完全一致")
        void consistent() {
            Coupon coupon = rateCoupon(90, 500);
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 6000, 1, "bento", 0));
            CouponCalc.Result result = evaluate(items, coupon, NOW.plusDays(1), NOW);
            assertThat(result.discountAmount())
                    .isEqualTo(CouponCalc.discountOf(CouponCalc.applyAmount(items, coupon), coupon));
        }

        @Test
        @DisplayName("未生效：不可用、原因与过期分开，文案带生效日期")
        void notYet() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 2500, 1, "bento", 0));
            // 按天券的起点是「某天 00:00」，这里照实构造 —— 原来用 NOW.plusDays(2) 会同时带上 20:00，
            // 那是以天券不会出现的形状，断言「12-09 才生效」只是碰巧对上
            LocalDateTime startAt = NOW.toLocalDate().plusDays(2).atStartOfDay();
            CouponCalc.Result result = CouponCalc.evaluate(items, amountCoupon(2000, 300),
                    startAt, startAt.plusDays(5), NOW);
            assertThat(result.usable()).isFalse();
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.NOT_YET);
            assertThat(result.discountAmount()).isZero();
            // 说「已过期」会让用户以为这张券废了、直接删掉
            assertThat(result.reason()).isNotEqualTo(CouponCalc.Reason.EXPIRED);
            assertThat(result.reasonText()).isEqualTo("12-09 才生效");
        }

        @Test
        @DisplayName("未生效时刻带时分：小时券配了延迟，写「12-11 13:23 才生效」而不是「12-11 才生效」")
        void notYetWithTimeOfDay() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 2500, 1, "bento", 0));
            // HOUR 券的起点 = 领取时刻 + D 天，保时分秒。只写日期的话，用户 12-11 一早就
            // 打开小程序，看到的是一张「今天生效」却下不了单的券
            LocalDateTime startAt = LocalDateTime.of(2026, 12, 11, 13, 23);
            CouponCalc.Result result = CouponCalc.evaluate(items, amountCoupon(2000, 300),
                    startAt, startAt.plusHours(2), NOW);

            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.NOT_YET);
            assertThat(result.reasonText()).isEqualTo("12-11 13:23 才生效");
        }

        @Test
        @DisplayName("未生效判定先于门槛判定：券还没到生效日，不该提示「还差 5 元」")
        void notYetBeforeThreshold() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 1500, 1, "bento", 0));
            CouponCalc.Result result = CouponCalc.evaluate(items, amountCoupon(2000, 300),
                    NOW.plusHours(1), NOW.plusDays(10), NOW);
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.NOT_YET);
        }

        @Test
        @DisplayName("生效时刻已到（同一秒）：视为已生效，不因毫秒误差拦人")
        void startAtReached() {
            List<OrderItem> items = List.of(item(1L, "红烧肉饭", 2500, 1, "bento", 0));
            CouponCalc.Result result = CouponCalc.evaluate(items, amountCoupon(2000, 300),
                    NOW, NOW.plusDays(5), NOW);
            assertThat(result.usable()).isTrue();
        }
    }

    /* ==================== 展示文案 ==================== */

    @Nested
    @DisplayName("展示文案")
    class Texts {

        @Test
        @DisplayName("减免说明：固定额与折扣（含封顶）")
        void deductionText() {
            assertThat(CouponCalc.deductionText(amountCoupon(2000, 300))).isEqualTo("减 ¥3");
            assertThat(CouponCalc.deductionText(rateCoupon(90, null))).isEqualTo("9 折");
            assertThat(CouponCalc.deductionText(rateCoupon(90, 500))).isEqualTo("9 折，最高减 ¥5");
            assertThat(CouponCalc.deductionText(rateCoupon(85, null))).isEqualTo("8.5 折");
        }

        @Test
        @DisplayName("门槛说明：0 为无门槛")
        void thresholdText() {
            assertThat(CouponCalc.thresholdText(amountCoupon(2000, 300))).isEqualTo("满 ¥20 可用");
            assertThat(CouponCalc.thresholdText(amountCoupon(0, 300))).isEqualTo("无门槛");
        }

        @Test
        @DisplayName("范围说明：分类名由调用方翻译，缺翻译时给兜底文案")
        void scopeText() {
            assertThat(CouponCalc.scopeText(allCoupon(), List.of())).isEqualTo("全部商品");
            assertThat(CouponCalc.scopeText(categoryCoupon("bento"), List.of("盒饭"))).isEqualTo("仅限盒饭");
            assertThat(CouponCalc.scopeText(categoryCoupon("bento"), List.of())).isEqualTo("指定商品");
        }

        @Test
        @DisplayName("金额展示：整数元不带小数，非整数元补两位")
        void yuan() {
            assertThat(CouponCalc.yuan(300)).isEqualTo("3");
            assertThat(CouponCalc.yuan(250)).isEqualTo("2.50");
            assertThat(CouponCalc.yuan(5)).isEqualTo("0.05");
            assertThat(CouponCalc.yuan(2000)).isEqualTo("20");
        }

        @Test
        @DisplayName("起点文案：精度跟随数据 —— 零点只写日期，带时分则露到分")
        void startText() {
            // 按天券 / FIXED 券的起点都在零点，多写「00:00」只是噪音
            assertThat(CouponCalc.startText(LocalDateTime.of(2026, 12, 10, 0, 0))).isEqualTo("12-10");
            // HOUR 券配了延迟：起点保住领取时刻，只写日期会让用户以为当天零点就生效
            assertThat(CouponCalc.startText(LocalDateTime.of(2026, 12, 11, 13, 23)))
                    .isEqualTo("12-11 13:23");
            // 一分不差地落在零点，仍按天写 —— 判的是值，不是「有没有秒」
            assertThat(CouponCalc.startText(LocalDateTime.of(2026, 12, 11, 0, 0, 0)))
                    .isEqualTo("12-11");
            assertThat(CouponCalc.startText(null)).isEmpty();
        }

        @Test
        @DisplayName("终点文案：23:59:59 认作「按天券最后一天」，其余时刻露到分")
        void endText() {
            assertThat(CouponCalc.endText(LocalDateTime.of(2026, 12, 16, 23, 59, 59)))
                    .isEqualTo("12-16");
            // 2 小时券的终点：写成「12-09」读者会以为全天可用
            assertThat(CouponCalc.endText(LocalDateTime.of(2026, 12, 9, 15, 23)))
                    .isEqualTo("12-09 15:23");
            // 差一秒就不是「按天券最后一天」了 —— 这正是 HOUR 券不能被截成日期的原因
            assertThat(CouponCalc.endText(LocalDateTime.of(2026, 12, 9, 23, 59, 58)))
                    .isEqualTo("12-09 23:59");
            assertThat(CouponCalc.endText(null)).isEmpty();
        }
    }

    /* ==================== 边界（v2.00 补齐） ==================== */

    /**
     * 这一组全部是「差一分、差一天、差一个等号」的输入。
     *
     * <p>它们之所以必须有：把 {@code apply < threshold} 写成 {@code <=}，日常用例
     * （25 元过 20 门槛、12 元不到门槛）**全都还是绿的**，只有「刚好 20 元」的券被静默判死 ——
     * 而那恰恰是商家最常配的一档。边界用例的作用不是提高覆盖率，是让「差一个等号」必红。
     */
    @Nested
    @DisplayName("边界：差一分 / 差一天 / 差一个等号")
    class Boundaries {

        @Test
        @DisplayName("可用金额恰好等于门槛：必须可用（< 写成 <= 就差这一条）")
        void exactThresholdIsUsable() {
            CouponCalc.Result result = CouponCalc.evaluate(
                    List.of(item(1L, "盒饭", 2000, 1, "bento", 0)),
                    amountCoupon(2000, 300), null, NOW.plusDays(1), NOW);

            assertThat(result.usable()).isTrue();
            assertThat(result.discountAmount()).isEqualTo(300);
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.OK);
        }

        @Test
        @DisplayName("差 1 分未达门槛：shortfall 精确到 1 分，别报成「还差 ¥0.01 可用」以外的数")
        void oneCentBelowThreshold() {
            CouponCalc.Result result = CouponCalc.evaluate(
                    List.of(item(1L, "盒饭", 1999, 1, "bento", 0)),
                    amountCoupon(2000, 300), null, NOW.plusDays(1), NOW);

            assertThat(result.usable()).isFalse();
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.BELOW_THRESHOLD);
            assertThat(result.shortfall()).isEqualTo(1);
            assertThat(result.reasonText()).isEqualTo("还差 ¥0.01 可用");
        }

        @Test
        @DisplayName("可用金额只有 1 分：兜底至少付 1 分后减 0 → 判「不适用」，不能成 0 元单")
        void tinyAmountCannotBecomeFree() {
            CouponCalc.Result result = CouponCalc.evaluate(
                    List.of(item(1L, "袋装小菜", 1, 1, "drink", 0)),
                    amountCoupon(0, 500), null, NOW.plusDays(1), NOW);

            assertThat(result.usable()).isFalse();
            // 不给「减 0 元」的成功结果：那会让订单带着一张已核销的券、金额一分没变
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.SCOPE_EMPTY);
            assertThat(result.discountAmount()).isZero();
        }

        @Test
        @DisplayName("折扣率边界：1 表示 1 折（减 99%），99 表示减 1%，都不报错")
        void rateExtremes() {
            assertThat(CouponCalc.discountOf(10000, rateCoupon(1, null))).isEqualTo(9900);
            assertThat(CouponCalc.discountOf(10000, rateCoupon(99, null))).isEqualTo(100);
        }

        @Test
        @DisplayName("封顶恰好等于理论减免：不越界、也不无故少减")
        void capEqualsTheoretical() {
            // 1000 分打 9 折 = 减 100 分，封顶也正好 100
            assertThat(CouponCalc.discountOf(1000, rateCoupon(90, 100))).isEqualTo(100);
        }

        @Test
        @DisplayName("封顶低于理论减免：按封顶减")
        void capBelowTheoretical() {
            // 10000 分打 9 折 = 减 1000，封顶 500
            assertThat(CouponCalc.discountOf(10000, rateCoupon(90, 500))).isEqualTo(500);
        }

        @Test
        @DisplayName("四舍五入：250 分减 5% = 12.5 分 → 13 分（向下取整会变成 12）")
        void halfUpRounding() {
            assertThat(CouponCalc.discountOf(250, rateCoupon(95, null))).isEqualTo(13);
        }

        @Test
        @DisplayName("空明细：可用金额 0，判不适用而不是「无门槛券可用」")
        void emptyItemsIsScopeEmpty() {
            CouponCalc.Result result = CouponCalc.evaluate(List.of(), amountCoupon(0, 300),
                    null, NOW.plusDays(1), NOW);

            assertThat(result.usable()).isFalse();
            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.SCOPE_EMPTY);
        }

        @Test
        @DisplayName("分类券的值全是空白：等于不适用任何商品，不能当作「全适用」")
        void blankScopeValuesMatchesNothing() {
            assertThat(CouponCalc.applyAmount(
                    List.of(item(1L, "盒饭", 2000, 1, "bento", 0)), categoryCoupon("  ")))
                    .isZero();
        }

        @Test
        @DisplayName("历史明细没有分类快照：对分类券不适用（不猜、不当全适用）")
        void missingCategoryIsNotApplicable() {
            assertThat(CouponCalc.applyAmount(
                    List.of(item(1L, "老订单", 2000, 1, null, 0)), categoryCoupon("bento")))
                    .isZero();
        }

        @Test
        @DisplayName("已过期 + 分类不适用同时成立：先报「已过期」，别让用户去换商品")
        void expiredWinsOverScopeMismatch() {
            CouponCalc.Result result = CouponCalc.evaluate(
                    List.of(item(1L, "自制菜", 2000, 1, "homemade", 0)),
                    categoryCoupon("bento"), null, NOW.minusDays(1), NOW);

            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.EXPIRED);
            assertThat(result.reasonText()).isEqualTo("这张券已过期");
        }

        @Test
        @DisplayName("未生效 + 分类不适用同时成立：先报「X 才生效」，换商品是白费力气")
        void notYetWinsOverScopeMismatch() {
            CouponCalc.Result result = CouponCalc.evaluate(
                    List.of(item(1L, "自制菜", 2000, 1, "homemade", 0)),
                    categoryCoupon("bento"), NOW.plusDays(2), NOW.plusDays(10), NOW);

            assertThat(result.reason()).isEqualTo(CouponCalc.Reason.NOT_YET);
            assertThat(result.reasonText()).contains("才生效");
        }

        @Test
        @DisplayName("存量券没有 start_at：按已生效处理，不能一律判「未生效」")
        void nullStartAtMeansEffective() {
            CouponCalc.Result result = CouponCalc.evaluate(
                    List.of(item(1L, "盒饭", 2000, 1, "bento", 0)),
                    amountCoupon(0, 300), null, NOW.plusDays(1), NOW);

            assertThat(result.usable()).isTrue();
        }

        @Test
        @DisplayName("存量券没有 expire_at：按不过期处理（不该出现，但历史数据可能有）")
        void nullExpireAtMeansNeverExpires() {
            CouponCalc.Result result = CouponCalc.evaluate(
                    List.of(item(1L, "盒饭", 2000, 1, "bento", 0)),
                    amountCoupon(0, 300), null, null, NOW);

            assertThat(result.usable()).isTrue();
        }

        @Test
        @DisplayName("门槛 0 与 null 等价：都表示无门槛")
        void nullThresholdIsNoThreshold() {
            Coupon coupon = amountCoupon(0, 300);
            coupon.setThresholdAmount(null);

            assertThat(CouponCalc.thresholdText(coupon)).isEqualTo("无门槛");
            assertThat(CouponCalc.evaluate(List.of(item(1L, "盒饭", 100, 1, "bento", 0)),
                    coupon, null, NOW.plusDays(1), NOW).usable()).isTrue();
        }
    }

    /* ==================== 夹具 ==================== */

    private static OrderItem item(Long comboId, String name, int price, int qty,
                                  String category, int specDelta) {
        List<OrderItem.Spec> specs = specDelta == 0
                ? List.of()
                : List.of(new OrderItem.Spec("主食", "杂粮饭", specDelta, true));
        return new OrderItem(comboId, name, price, qty, List.of(), specs, category);
    }

    private static Coupon allCoupon() {
        Coupon coupon = new Coupon();
        coupon.setDeductionMode(DeductionMode.AMOUNT);
        coupon.setThresholdAmount(0);
        coupon.setDiscountAmount(300);
        coupon.setScopeType(ScopeType.ALL);
        return coupon;
    }

    private static Coupon amountCoupon(int threshold, int discount) {
        Coupon coupon = allCoupon();
        coupon.setThresholdAmount(threshold);
        coupon.setDiscountAmount(discount);
        return coupon;
    }

    private static Coupon rateCoupon(int percent, Integer maxDiscount) {
        Coupon coupon = new Coupon();
        coupon.setDeductionMode(DeductionMode.RATE);
        coupon.setThresholdAmount(0);
        coupon.setDiscountPercent(percent);
        coupon.setMaxDiscountAmount(maxDiscount);
        coupon.setScopeType(ScopeType.ALL);
        return coupon;
    }

    private static Coupon categoryCoupon(String values) {
        Coupon coupon = amountCoupon(0, 300);
        coupon.setScopeType(ScopeType.CATEGORY);
        coupon.setScopeValues(values);
        return coupon;
    }
}
