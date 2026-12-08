package com.xxxfhf.meal.coupon.domain;

/**
 * 减免方式。
 *
 * <p>只有两个取值，因为「满减 / 无门槛直减 / 折扣」在数据上是同一件事：
 * 先看门槛（{@code threshold_amount}），再按固定额或比例减。
 *
 * <table>
 *   <caption>三种券型与参数的对应</caption>
 *   <tr><th>券型</th><th>门槛</th><th>方式</th></tr>
 *   <tr><td>满减</td><td>&gt; 0</td><td>AMOUNT</td></tr>
 *   <tr><td>无门槛直减</td><td>= 0</td><td>AMOUNT</td></tr>
 *   <tr><td>折扣</td><td>≥ 0</td><td>RATE</td></tr>
 * </table>
 *
 * <p><b>取值一律大写</b>（{@code AMOUNT} / {@code RATE}）。这是本项目对「券域枚举」的约定，
 * 与 {@code order.status}（{@code pending_accept} 这类小写）并存 —— 两套都得认，
 * 因为它们是不同模块各自定下的写法。
 *
 * <p>由此带来一条硬要求：<b>前端比对前必须统一大小写</b>。曾经服务端给大写、
 * 前端按小写比对，结果单选组一个都不选中、有效期类型匹配不上走进另一条分支 ——
 * 这类错**不会报错**，只是页面看着怪（「N 天没地方选」就是这么来的）。
 */
public final class DeductionMode {

    private DeductionMode() {
    }

    /** 固定金额减免，取 {@code discount_amount} */
    public static final String AMOUNT = "AMOUNT";
    /** 按比例减免，取 {@code discount_percent}（90 = 9 折），可被 {@code max_discount_amount} 封顶 */
    public static final String RATE = "RATE";

    public static boolean isValid(String mode) {
        return AMOUNT.equals(mode) || RATE.equals(mode);
    }

    public static String label(String mode) {
        return RATE.equals(mode) ? "折扣" : "固定金额";
    }
}
