package com.xxxfhf.meal.order.domain;

import com.xxxfhf.meal.goods.domain.ComboDish;

import java.util.List;

/**
 * 订单明细的一项。存在 `order`.`items` 这个 JSON 数组里。
 *
 * 全部是**快照**：盒饭名、单价、组成菜品与份数、所选规格的名称与差价、商品分类。
 * 备菜统计只读这里，不 join 实时表 —— 改盒饭配菜、改规格差价、改盒饭名，都不影响历史订单。
 *
 * @param price    单价快照，单位分（取的是菜单发布时的价格快照，不是盒饭库当前价）
 * @param specs    所选规格，存名称与差价而不是 ID：选项被删了也能还原当时选的是什么
 * @param category 商品分类的**字典存值**（{@code bento} / {@code homemade} / 商家自建项的存值）。
 *                 分类券按它判定适用范围与抵扣基数，统计也按它归集。
 *                 <p><b>必须快照</b>：分类允许商家随时改（需求 4.22），商家把盒饭从「盒饭」
 *                 改成「自制菜」后，历史订单「这单抵的是哪种券」不能跟着漂移。
 *                 <p>与 {@code /menu} 的「分类不进快照」不冲突：那边说的是**菜单展示**
 *                 （改分类立即生效，用户看到最新分类），这里是**订单结算与统计**（下单那一刻
 *                 是什么分类，永久是什么分类）。两者用途不同，各按各的规则。
 *                 <p>历史订单没有这一项，统计时归「未分类」一档，**不回填、不猜**。
 */
public record OrderItem(Long comboId, String name, Integer price, Integer qty,
                        List<ComboDish> dishes, List<Spec> specs, String category) {

    /**
     * 不带分类的构造（v3.91 之前的调用点与历史数据反序列化用）。
     *
     * <p>保留它是为了让「分类」这个新增项不变成一次全库签名改动：
     * 传 {@code null} 分类与「历史订单没有分类」是同一种语义，统计归「未分类」。
     */
    public OrderItem(Long comboId, String name, Integer price, Integer qty,
                     List<ComboDish> dishes, List<Spec> specs) {
        this(comboId, name, price, qty, dishes, specs, null);
    }

    /**
     * @param groupName   组名快照，如「主食」
     * @param optionName  选项名快照，如「杂粮饭」
     * @param priceDelta  该选项的差价快照（分）
     * @param countInPrep 该组是否计入备菜（下单那一刻的口径）。
     *                    必须快照：商家中途把辣度改成「计入备菜」，历史统计不该凭空多出一批数据
     */
    public record Spec(String groupName, String optionName, Integer priceDelta, Boolean countInPrep) {
    }

    public int qtyOrZero() {
        return qty == null ? 0 : qty;
    }

    public int priceOrZero() {
        return price == null ? 0 : price;
    }

    /** 本行商品金额（分）= 单价 × 份数。不含规格差价。 */
    public int lineGoodsAmount() {
        return priceOrZero() * qtyOrZero();
    }

    /** 本行规格差价合计（分）= Σ 差价 × 份数。 */
    public int lineSpecAmount() {
        if (specs == null || specs.isEmpty()) {
            return 0;
        }
        int delta = 0;
        for (Spec spec : specs) {
            delta += spec.priceDelta() == null ? 0 : spec.priceDelta();
        }
        return delta * qtyOrZero();
    }
}
