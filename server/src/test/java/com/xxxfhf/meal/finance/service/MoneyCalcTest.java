package com.xxxfhf.meal.finance.service;

import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一笔订单的算账口径（P1-1）。
 *
 * <p>这个类被对账页与经营分析共用，所以每个用例都在钉「同一个概念只有一种算法」。
 * 最容易被写错、而且写错后不会报错只会让账悄悄变形的四条：
 * <ul>
 *   <li>取消单的 {@code paid} <b>不算</b>净已收 —— 那是待退的钱，算进去等于把该还的当赚的；</li>
 *   <li>{@code refunded} 只算「合计 − 实退」，部分退款时剩下那部分仍是收过的钱；</li>
 *   <li>缺成本整单 {@code null}，<b>不按 0 累加</b> —— 按 0 算出来的毛利偏高，高得看不出来；</li>
 *   <li>规格差价与配送费不进成本（有收入、没有对应支出）。</li>
 * </ul>
 */
class MoneyCalcTest {

    /* ==================== 净已收 ==================== */

    @Test
    @DisplayName("已收款的接单：净已收 = 订单合计")
    void paidCounts() {
        assertEquals(3600, MoneyCalc.netReceived(order(OrderStatus.COMPLETED, PayStatus.PAID, 3600)));
    }

    @Test
    @DisplayName("已取消的已收款单不算净已收：这笔钱是待退的，不是赚到的")
    void cancelledPaidDoesNotCount() {
        assertEquals(0, MoneyCalc.netReceived(order(OrderStatus.CANCELLED, PayStatus.PAID, 3600)));
    }

    @Test
    @DisplayName("待退款仍算净已收：钱还在口袋里，只是已经许出去要还")
    void refundingCounts() {
        // 取消单也一样算 —— 钱确实动过，六桶里 refunding 不分有效单
        assertEquals(3600, MoneyCalc.netReceived(order(OrderStatus.CANCELLED, PayStatus.REFUNDING, 3600)));
    }

    @Test
    @DisplayName("部分退款：净已收 = 合计 − 实退，不是 0")
    void partialRefundKeepsRemainder() {
        Order order = order(OrderStatus.COMPLETED, PayStatus.REFUNDED, 3600);
        order.setRefundAmount(2000);

        assertEquals(1600, MoneyCalc.netReceived(order));
        assertEquals(2000, MoneyCalc.refundedAmount(order));
    }

    @Test
    @DisplayName("全额退款：净已收 0，refund_amount 为空时回退订单合计（v3.49 前的历史单）")
    void fullRefundWithoutAmountFallsBackToTotal() {
        Order order = order(OrderStatus.COMPLETED, PayStatus.REFUNDED, 3600);

        assertEquals(3600, MoneyCalc.refundedAmount(order));
        assertEquals(0, MoneyCalc.netReceived(order));
    }

    @Test
    @DisplayName("未付款与用户声称已付：都不算净已收（钱还没到手）")
    void unpaidAndClaimedDoNotCount() {
        assertEquals(0, MoneyCalc.netReceived(order(OrderStatus.ACCEPTED, PayStatus.UNPAID, 3600)));
        assertEquals(0, MoneyCalc.netReceived(order(OrderStatus.ACCEPTED, PayStatus.CLAIMED, 3600)));
    }

    /* ==================== 计单口径 ==================== */

    @Test
    @DisplayName("订单数只认接单及之后：待接单、取消、拒单都不算")
    void countedOnlyAfterAccept() {
        assertFalse(MoneyCalc.counted(order(OrderStatus.PENDING_ACCEPT, PayStatus.UNPAID, 100)));
        assertFalse(MoneyCalc.counted(order(OrderStatus.CANCELLED, PayStatus.UNPAID, 100)));
        assertFalse(MoneyCalc.counted(order(OrderStatus.REJECTED, PayStatus.UNPAID, 100)));

        assertTrue(MoneyCalc.counted(order(OrderStatus.ACCEPTED, PayStatus.UNPAID, 100)));
        assertTrue(MoneyCalc.counted(order(OrderStatus.READY, PayStatus.PAID, 100)));
        assertTrue(MoneyCalc.counted(order(OrderStatus.COMPLETED, PayStatus.PAID, 100)));
    }

    @Test
    @DisplayName("份数按明细行累加，qty 缺失按 1（按 0 会让这一行凭空消失）")
    void qtySumsAndDefaultsTo1() {
        Order order = order(OrderStatus.ACCEPTED, PayStatus.PAID, 0);
        order.setItems(List.of(
                item(1L, "红烧肉饭", 1500, 3, List.of(dish(11L, "红烧肉", 1))),
                item(2L, "例汤", 0, null, List.of(dish(12L, "例汤", 1)))));

        assertEquals(4, MoneyCalc.qty(order));
    }

    /* ==================== 订单成本 ==================== */

    @Test
    @DisplayName("成本 = Σ(明细行 qty ×［Σ(组成菜 qty × 成本) + 包装］)")
    void costMultipliesQty() {
        // 单份 = 红烧肉 1 份 3.00 + 青菜 2 份 1.20 = 5.40，加包装 0.80 = 6.20
        Order order = order(OrderStatus.COMPLETED, PayStatus.PAID, 3600);
        order.setItems(List.of(item(1L, "双拼饭", 1200, 3,
                List.of(dish(11L, "红烧肉", 1), dish(12L, "青菜", 2)))));

        // 620 × 3 = 1860
        assertEquals(1860, cost(order, Map.of(11L, 300, 12L, 120), 80));
    }

    @Test
    @DisplayName("任一道组成菜缺成本：整单 null，不把已知部分加起来")
    void missingDishCostMakesWholeOrderNull() {
        Order order = order(OrderStatus.COMPLETED, PayStatus.PAID, 3600);
        order.setItems(List.of(item(1L, "双拼饭", 1200, 1,
                List.of(dish(11L, "红烧肉", 1), dish(12L, "青菜", 1)))));

        // 红烧肉有价、青菜没有：返回值必须是 null，不能是 3.00 + 0.80
        assertNull(cost(order, Map.of(11L, 300), 80));
    }

    @Test
    @DisplayName("成本 0 与缺成本不是一回事：0 是不要钱，null 是不知道")
    void zeroCostIsNotMissing() {
        Order order = order(OrderStatus.COMPLETED, PayStatus.PAID, 1200);
        order.setItems(List.of(item(1L, "赠品饭", 1200, 1, List.of(dish(11L, "例汤", 1)))));

        assertEquals(80, cost(order, Map.of(11L, 0), 80));
    }

    @Test
    @DisplayName("items 为空或 dishes 为空：返回 null（只有包装的「成本」比没有更误导）")
    void emptyStructureReturnsNull() {
        Order emptyItems = order(OrderStatus.COMPLETED, PayStatus.PAID, 1200);
        assertNull(cost(emptyItems, Map.of(), 80));

        Order emptyDishes = order(OrderStatus.COMPLETED, PayStatus.PAID, 1200);
        emptyDishes.setItems(List.of(item(1L, "自制菜", 1200, 1, List.of())));
        assertNull(cost(emptyDishes, Map.of(), 80));
    }

    @Test
    @DisplayName("规格差价与配送费不进成本：纯加价，没有对应支出")
    void specDeltaAndDeliveryFeeExcluded() {
        Order order = order(OrderStatus.COMPLETED, PayStatus.PAID, 3600);
        order.setDeliveryFee(500);
        order.setItems(List.of(new OrderItem(1L, "红烧肉饭", 1500, 2,
                List.of(dish(11L, "红烧肉", 1)),
                List.of(new OrderItem.Spec("主食", "杂粮饭", 200, true)))));

        // 包装 0.80 + 红烧肉 3.00 = 3.80，× 2 份 = 7.60；规格差价 2.00 与配送费 5.00 都不进
        assertEquals(760, cost(order, Map.of(11L, 300), 80));
    }

    @Test
    @DisplayName("全额退款单：营业额 0、成本照算 → 毛利为负，这是真实损耗不是 bug")
    void fullyRefundedOrderHasNegativeMargin() {
        Order order = order(OrderStatus.COMPLETED, PayStatus.REFUNDED, 3600);
        order.setRefundAmount(3600);
        order.setItems(List.of(item(1L, "双拼饭", 1200, 3,
                List.of(dish(11L, "红烧肉", 1), dish(12L, "青菜", 2)))));

        int revenue = MoneyCalc.netReceived(order);
        Integer cost = cost(order, Map.of(11L, 300, 12L, 120), 80);

        assertEquals(0, revenue);
        assertEquals(1860, cost);
        assertEquals(-1860, revenue - cost);
    }

    @Test
    @DisplayName("行商品金额 = (售价 + 规格差价) × 份数，不含配送费")
    void lineGoodsAmountIncludesSpecDelta() {
        OrderItem line = new OrderItem(1L, "红烧肉饭", 1500, 2,
                List.of(dish(11L, "红烧肉", 1)),
                List.of(new OrderItem.Spec("主食", "杂粮饭", 200, true)));

        assertEquals(3400, MoneyCalc.lineGoodsAmount(line));
    }

    /* ==================== 夹具 ==================== */

    private static Order order(String status, String payStatus, int total) {
        Order order = new Order();
        order.setStatus(status);
        order.setPayStatus(payStatus);
        order.setTotalAmount(total);
        return order;
    }

    private static OrderItem item(Long comboId, String name, Integer price, Integer qty,
                                  List<ComboDish> dishes) {
        return new OrderItem(comboId, name, price, qty, dishes, List.of());
    }

    private static ComboDish dish(Long dishId, String name, Integer qty) {
        return new ComboDish(dishId, name, qty);
    }

    private static Integer cost(Order order, Map<Long, Integer> unitCost, int packageCost) {
        return MoneyCalc.orderCost(order, unitCost::get, packageCost);
    }
}
