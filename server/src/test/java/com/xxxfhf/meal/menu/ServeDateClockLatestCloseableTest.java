package com.xxxfhf.meal.menu;

import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * 「结账最晚可到 N 天后」这一项的读取边界（N 是把边界往后放的天数，不是往前补）。
 *
 * <p><b>为什么要单独测</b>：这个值决定「哪些供餐日能被冻结成快照」，而结账一旦点下就留版本，
 * 只能靠重结纠正。所以读取侧必须自己夹范围 —— 后台保存接口已经卡了 0~7，
 * 但库里可能被手工改脏，脏值不能顺带把一整年的账都变成可提前冻结的。
 */
@ExtendWith(MockitoExtension.class)
class ServeDateClockLatestCloseableTest {

    @Mock
    private ConfigService configService;

    private ServeDateClock clock;

    private final LocalDate today = LocalDate.now();

    @BeforeEach
    void setUp() {
        clock = new ServeDateClock(configService);
    }

    @Test
    @DisplayName("默认 0：最晚只能结今天")
    void defaultsToToday() {
        when(configService.getInt(eq(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS), anyInt())).thenReturn(0);

        assertThat(clock.latestCloseable()).isEqualTo(today);
    }

    @Test
    @DisplayName("配 1：可以结到明天（次日预订制下手上真有单的就是这批）")
    void allowsTomorrow() {
        when(configService.getInt(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS,
                ConfigKey.FINANCE_CLOSE_AHEAD_DAYS_DEFAULT)).thenReturn(1);

        assertThat(clock.latestCloseable()).isEqualTo(today.plusDays(1));
    }

    @Test
    @DisplayName("配置缺失：回落默认值 0，不会因为读不到就放开")
    void missingConfigFallsBackToToday() {
        // getInt 的第二个参数就是默认值，这里直接断言传下去的是 0
        when(configService.getInt(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS, 0)).thenReturn(0);

        assertThat(clock.latestCloseable()).isEqualTo(today);
    }

    @Test
    @DisplayName("配成负数：按今天处理，不能倒退成「只准结过去」")
    void negativeClampsToToday() {
        when(configService.getInt(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS,
                ConfigKey.FINANCE_CLOSE_AHEAD_DAYS_DEFAULT)).thenReturn(-3);

        assertThat(clock.latestCloseable()).isEqualTo(today);
    }

    @Test
    @DisplayName("配成 365：夹到上限 7 天，不能把一整年都放开")
    void hugeValueClampsToMax() {
        when(configService.getInt(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS,
                ConfigKey.FINANCE_CLOSE_AHEAD_DAYS_DEFAULT)).thenReturn(365);

        assertThat(clock.latestCloseable())
                .isEqualTo(today.plusDays(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS_MAX));
    }

    @Test
    @DisplayName("上限值本身可用")
    void maxValueIsUsable() {
        when(configService.getInt(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS,
                ConfigKey.FINANCE_CLOSE_AHEAD_DAYS_DEFAULT))
                .thenReturn(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS_MAX);

        assertThat(clock.latestCloseable())
                .isEqualTo(today.plusDays(ConfigKey.FINANCE_CLOSE_AHEAD_DAYS_MAX));
    }
}
