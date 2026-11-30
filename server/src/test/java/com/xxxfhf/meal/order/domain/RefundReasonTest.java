package com.xxxfhf.meal.order.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 退款原因的固定五值与文案（P0-3）。
 *
 * <p>这五个值要跨三端：网页后台下拉、小程序动作面板、Excel 导出统计。
 * 任何一端自己维护一份映射，月底的「漏送退了多少」就会少一截。
 */
class RefundReasonTest {

    @Test
    @DisplayName("固定五类，顺序即下拉顺序")
    void hasFiveOptions() {
        assertThat(RefundReason.all())
                .extracting(RefundReason.Option::code)
                .containsExactly("cancel", "undelivered", "quality", "duplicate", "other");
    }

    @Test
    @DisplayName("五个都有中文名，不给前端留空标签")
    void everyOptionHasLabel() {
        assertThat(RefundReason.all())
                .extracting(RefundReason.Option::label)
                .containsExactly("订单取消", "漏送少送", "质量问题", "重复付款", "其他");
    }

    @Test
    @DisplayName("合法码校验：只认这五个")
    void validatesKnownCodes() {
        assertThat(RefundReason.isValid(RefundReason.CANCEL)).isTrue();
        assertThat(RefundReason.isValid(RefundReason.UNDELIVERED)).isTrue();
        assertThat(RefundReason.isValid(RefundReason.QUALITY)).isTrue();
        assertThat(RefundReason.isValid(RefundReason.DUPLICATE)).isTrue();
        assertThat(RefundReason.isValid(RefundReason.OTHER)).isTrue();
    }

    @Test
    @DisplayName("空值、未知码、大小写不一致：一律不合法（存值必须精确匹配）")
    void rejectsUnknownCodes() {
        assertThat(RefundReason.isValid(null)).isFalse();
        assertThat(RefundReason.isValid("")).isFalse();
        assertThat(RefundReason.isValid("CANCEL")).isFalse();
        assertThat(RefundReason.isValid("refund")).isFalse();
    }

    @Test
    @DisplayName("中文名：历史空值显示「未记录」，不按取消猜")
    void labelOfBlankIsUnrecorded() {
        assertThat(RefundReason.label(null)).isEqualTo("未记录");
        assertThat(RefundReason.label("")).isEqualTo("未记录");
        assertThat(RefundReason.label("   ")).isEqualTo("未记录");
    }

    @Test
    @DisplayName("中文名：已知码给中文，未知码原样返回便于排查")
    void labelOfKnownAndUnknown() {
        assertThat(RefundReason.label(RefundReason.QUALITY)).isEqualTo("质量问题");
        assertThat(RefundReason.label("legacy_code")).isEqualTo("legacy_code");
    }
}
