package com.xxxfhf.meal.coupon.domain;

/**
 * 发放方式 —— 准确说，是「<b>这张券模板有没有自动发放规则</b>」。
 *
 * <p><b>它不回答「这一张券是谁发的」</b>，那个问题由 {@code user_coupon.operator_id} 回答
 * （0 = 系统，非 0 = 商家 user_id）。两者**不要求一致**：一张设了自动规则的券，
 * 商家照样可以手动补发（比如当天任务挂了），补出来的那张 operator_id 是商家、
 * 查重键走 {@code manual:} 前缀，不与系统已发的那张打架。
 *
 * <p>v3.91 草稿曾要求「券的来源必须与模板的 grant_type 一致」，那是个**自造的死结**：
 * 商家手动补发一张 {@code ORDER_COUNT} 模板的券时，source 填模板值会与系统已发的
 * 那张撞唯一键（插不进去），填实际值又违反一致性（统计错一处）。已删除，别再捡回来。
 */
public final class GrantType {

    private GrantType() {
    }

    /** 没有自动规则，只能人工发。**本期唯一取值** */
    public static final String MANUAL = "MANUAL";
    /** 新人审核通过自动发（**本期未实现**，需求 3.4 已设计） */
    public static final String NEWBIE = "NEWBIE";
    /** 满 X 单自动发（**本期未实现**，需求 3.3 已设计；阈值与周期两列也一并没建） */
    public static final String ORDER_COUNT = "ORDER_COUNT";

    public static boolean isValid(String type) {
        return MANUAL.equals(type) || NEWBIE.equals(type) || ORDER_COUNT.equals(type);
    }

    public static String label(String type) {
        return switch (type == null ? "" : type) {
            case NEWBIE -> "新人自动";
            case ORDER_COUNT -> "满单自动";
            default -> "手动发放";
        };
    }
}
