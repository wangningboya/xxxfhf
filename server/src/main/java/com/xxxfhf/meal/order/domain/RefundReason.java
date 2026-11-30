package com.xxxfhf.meal.order.domain;

import java.util.List;

/**
 * 退款原因（P0-3）。固定五类，不做自定义维护。
 *
 * <p><b>为什么要固定而不是自由文本</b>：月底想知道「这个月因为漏送退了多少」，
 * 自由文本答不了 —— 十个人会写出八种说法。分类先兜住可统计的主干，
 * 细节交给 {@code refund_remark} 补充。
 *
 * <p><b>为什么不跟 {@code pay_method} 一样进字典</b>：那是商家会加项的口袋
 * （银行转账、代金券），这是业务归因，加项等于让统计口径自己漂。
 *
 * <p>历史单 {@code refund_reason} 为空：那是本次升级之前退的，
 * 页面显示「未记录」，<b>不按取消订单猜</b> —— 假数据比空值更坏。
 */
public final class RefundReason {

    /** 订单取消（含超时未接单关闭、商家拒单） */
    public static final String CANCEL = "cancel";
    /** 漏送 / 少送，退差价 */
    public static final String UNDELIVERED = "undelivered";
    /** 质量问题（异物、变质、口味投诉） */
    public static final String QUALITY = "quality";
    /** 重复付款 / 多付 */
    public static final String DUPLICATE = "duplicate";
    /** 其他，必须靠备注说明 */
    public static final String OTHER = "other";

    private static final List<Option> ALL = List.of(
            new Option(CANCEL, "订单取消"),
            new Option(UNDELIVERED, "漏送少送"),
            new Option(QUALITY, "质量问题"),
            new Option(DUPLICATE, "重复付款"),
            new Option(OTHER, "其他")
    );

    private RefundReason() {
    }

    public static List<Option> all() {
        return ALL;
    }

    /** 是否合法存值；空串按「未填」处理，由调用方决定是否必填 */
    public static boolean isValid(String code) {
        for (Option option : ALL) {
            if (option.code().equals(code)) {
                return true;
            }
        }
        return false;
    }

    /** 中文名；未知码原样返回，历史空值返回「未记录」 */
    public static String label(String code) {
        if (code == null || code.isBlank()) {
            return "未记录";
        }
        for (Option option : ALL) {
            if (option.code().equals(code)) {
                return option.label();
            }
        }
        return code;
    }

    /**
     * @param code  存值
     * @param label 中文名
     */
    public record Option(String code, String label) {
    }
}
