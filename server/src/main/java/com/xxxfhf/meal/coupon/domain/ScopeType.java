package com.xxxfhf.meal.coupon.domain;

/**
 * 券的适用范围。
 *
 * <p>分类券的抵扣基数只算所选分类下的商品金额（含该行规格差价），
 * <b>门槛也按这部分判</b>：一张「盒饭满 20 减 3」，用户买 12 元盒饭 + 15 元自制菜，
 * 若按整单 27 元判达门槛并减 3 元，这 3 元里有 1.95 元补给自制菜 —— 分类限制被绕过。
 */
public final class ScopeType {

    private ScopeType() {
    }

    /** 全部商品（不含配送费） */
    public static final String ALL = "ALL";
    /** 指定分类，取值在 {@code coupon.scope_values}（字典 {@code combo_category} 的**存值**） */
    public static final String CATEGORY = "CATEGORY";

    public static boolean isValid(String type) {
        return ALL.equals(type) || CATEGORY.equals(type);
    }

    public static String label(String type) {
        return CATEGORY.equals(type) ? "指定分类" : "全部商品";
    }
}
