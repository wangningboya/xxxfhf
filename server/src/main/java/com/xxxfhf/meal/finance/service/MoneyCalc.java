package com.xxxfhf.meal.finance.service;

import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;

import java.util.List;
import java.util.function.Function;

/**
 * 一笔订单的「算账口径」，唯一出处。
 *
 * <p>对账页（{@link FinanceService}）与经营分析（{@code StatService}）都要回答
 * 「这单算不算营业额、净已收多少、算不算一单、几份、成本多少」。这两处各写一套，
 * 三个月后必然对不上，而那时无法判断哪边错 —— 所以判定全部收在这里，
 * 两边只负责累加。
 *
 * <p>无状态、无依赖，只有入参出参：这样它可以被单测直接钉住，不必起 Spring。
 */
public final class MoneyCalc {

    private MoneyCalc() {
    }

    /**
     * 有效单：未取消且未拒单。
     *
     * <p>「有效」只影响应收 / 未收 / 声称已付 / 已确认收款四个桶；
     * <b>退款相关不分有效单</b> —— 钱确实动过，取消单也要留痕，否则月底差一笔找不到。
     */
    public static boolean isValid(Order order) {
        String status = order.getStatus();
        return !OrderStatus.CANCELLED.equals(status) && !OrderStatus.REJECTED.equals(status);
    }

    /**
     * 这笔订单贡献的**净已收**（分）。
     *
     * <p>净已收 = 已确认收款 + 待退款 + 已退款单实际留下的钱：
     * <ul>
     *   <li>{@code paid}：只有有效单才算 —— 取消单的「已收款」是待退的钱，
     *       算进净已收会把该退的当成赚到的；</li>
     *   <li>{@code refunding}：钱此刻还在商家的口袋里，只是已经许出去要还，
     *       钱包余额上看得见，所以要算；</li>
     *   <li>{@code refunded}：只留下「合计 − 实退」。线下退款天然有部分退
     *       （少送一份、扣掉已发生的配送费），按合计算是虚的。</li>
     * </ul>
     */
    public static int netReceived(Order order) {
        String pay = order.getPayStatus() == null ? "" : order.getPayStatus();
        int amount = amountOf(order);
        return switch (pay) {
            case PayStatus.PAID -> isValid(order) ? amount : 0;
            case PayStatus.REFUNDING -> amount;
            case PayStatus.REFUNDED -> amount - refundedAmount(order);
            default -> 0;
        };
    }

    /**
     * 实际退款额（分）：优先 {@code refund_amount}，为空回退订单合计。
     *
     * <p>回退是为了兼容 v3.49 之前的历史单 —— 那时没有部分退款的概念，
     * 退就是全退，回退合计与当时的语义一致。
     */
    public static int refundedAmount(Order order) {
        if (order.getRefundAmount() != null) {
            return order.getRefundAmount();
        }
        return amountOf(order);
    }

    /** 订单合计（分），空值按 0。 */
    public static int amountOf(Order order) {
        return order.getTotalAmount() == null ? 0 : order.getTotalAmount();
    }

    /**
     * 商家确认收款时记下的**实收金额**（分），为空回退订单合计。
     *
     * <p>回退是为了兼容券上线前的历史单：那时没有「实收」这一列，
     * 系统默认为「用户按应收金额转账」，回退合计与当时的语义一致。
     *
     * <p><b>六桶不读这一列</b>，只有「渠道汇总」与「收付差额」读它。
     * 六桶要是按实收算，一笔应收 12、实收 15 的单会让勾稽每天报 −3，
     * 而那不是错账，是多收了钱。
     */
    public static int receivedAmount(Order order) {
        return order.getReceivedAmount() == null ? amountOf(order) : order.getReceivedAmount();
    }

    /**
     * 收付差额（分）= 实收 − 应收。正数多收、负数少收。
     *
     * <p>只对「钱真的进过口袋」的单有意义，见 {@link #moneyCameIn}。
     */
    public static int payDelta(Order order) {
        return receivedAmount(order) - amountOf(order);
    }

    /**
     * 钱是否真的进过口袋：{@code paid} / {@code refunding} / {@code refunded}。
     *
     * <p>后两者也算 —— 它们都经历过「确认收款」这一步，只是后来许出去要还。
     * 只在 {@code paid} 上算收付差额，会出现「一单转待退款，差额凭空消失」，
     * 商家会以为多收的钱被系统吞了。
     */
    public static boolean moneyCameIn(Order order) {
        String pay = order.getPayStatus() == null ? "" : order.getPayStatus();
        return PayStatus.PAID.equals(pay) || PayStatus.REFUNDING.equals(pay)
                || PayStatus.REFUNDED.equals(pay);
    }

    /**
     * 是否计入「订单数」与「销量」：只看 {@link OrderStatus#PREP_INCLUDED}。
     *
     * <p>待接单不算 —— 还没接，商家没备料；取消 / 拒单不算 —— 没做。
     * 这与备菜统计、销量排行必须同口径，否则「订单数 17、备菜 19 份」这种对不上的数
     * 会天天被问。
     */
    public static boolean counted(Order order) {
        return OrderStatus.PREP_INCLUDED.contains(order.getStatus());
    }

    /**
     * 订单份数 = Σ 明细行 {@code items[].qty}。
     *
     * <p>{@code qty} 缺失按 <b>1</b> 算，不按 0：空值只可能来自历史数据或前端漏传，
     * 按 0 会让这一行凭空消失——销量少一份没人发现，报错才发现已经晚了。
     */
    public static int qty(Order order) {
        List<OrderItem> items = order.getItems();
        if (items == null || items.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (OrderItem item : items) {
            total += qtyOf(item);
        }
        return total;
    }

    /** 单行份数，{@code qty} 为空按 1。 */
    public static int qtyOf(OrderItem item) {
        return item.qty() == null ? 1 : item.qty();
    }

    /**
     * 单行商品金额（分）= (售价 + Σ 规格差价) × 份数。
     *
     * <p>只用于**排行里的行毛利**：整单净已收是订单级的数，拆不到行上；
     * 排行要的是「哪道菜赚」，用售价快照更贴近。它**不等于**该行的净已收贡献
     * （退款、配送费都在订单级），所以页面必须写清排行口径，不能拿它去对总账。
     */
    public static int lineGoodsAmount(OrderItem item) {
        return (item.priceOrZero() + specDeltaOf(item)) * qtyOf(item);
    }

    /** 单份的规格差价合计（分）。 */
    public static int specDeltaOf(OrderItem item) {
        if (item.specs() == null || item.specs().isEmpty()) {
            return 0;
        }
        int delta = 0;
        for (OrderItem.Spec spec : item.specs()) {
            delta += spec.priceDelta() == null ? 0 : spec.priceDelta();
        }
        return delta;
    }

    /**
     * 订单成本（分）。**{@code null} 表示缺成本，不是一个「0 元的成本」。**
     *
     * <p>构成只有两项，与盒饭库的成本公式严格一致：
     * <pre>
     * 订单成本 = Σ(明细行 qty ×［Σ(组成菜 qty × 该供餐日成本) + 每份包装成本］)
     * </pre>
     *
     * <p>五条与「看起来该这么算」相反的地方：
     * <ul>
     *   <li><b>任一组成菜缺成本 → 整单 {@code null}</b>，不是把缺的跳过累加。
     *       按 0 加总出来的成本会偏低、毛利会偏高，而这个数正是定价依据；</li>
     *   <li><b>{@code items} 为空或某行 {@code dishes} 为空同样 {@code null}</b>：
     *       只有包装、没有原料的「成本」比没有更误导（自制菜直接整份卖会走到这里）；</li>
     *   <li><b>规格差价不进成本</b>：它是纯加价，没有对应的支出；</li>
     *   <li><b>配送费不进成本</b>：有收入、没有支出数据，硬算只能瞎编；</li>
     *   <li><b>退款单不特殊处理</b>：退款只改 {@code pay_status} 不改 {@code status}，
     *       全额退款单仍是 completed，成本照算、营业额 0 → 毛利为负。
     *       菜做了、钱退了，这是真实损耗，不是 bug。</li>
     * </ul>
     *
     * <p>返回 {@code Integer} 而<strong>不是</strong> {@code int}：{@code null} 是有意义的
     * 状态，写 0 会静默污染后续汇总，而汇总错了没人看得出来。
     *
     * @param unitCost    dishId → 该供餐日的单份成本；返回 {@code null} 表示这道菜缺成本。
     *                    由 {@code CostResolver.on(dishId, serveDate)} 预先绑定好日期传入，
     *                    避免本类依赖 goods 包的具体实现
     * @param packageCost 每份的包装成本（分）；0 表示不核算
     */
    public static Integer orderCost(Order order, Function<Long, Integer> unitCost, int packageCost) {
        List<OrderItem> items = order.getItems();
        if (items == null || items.isEmpty()) {
            return null;
        }
        int total = 0;
        for (OrderItem item : items) {
            List<ComboDish> dishes = item.dishes();
            if (dishes == null || dishes.isEmpty()) {
                return null;
            }
            int perBox = packageCost;
            for (ComboDish dish : dishes) {
                Integer unit = unitCost.apply(dish.dishId());
                if (unit == null) {
                    return null;
                }
                perBox += unit * dish.qtyOrDefault();
            }
            total += perBox * qtyOf(item);
        }
        return total;
    }
}
