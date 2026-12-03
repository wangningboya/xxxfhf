package com.xxxfhf.meal.goods.service;

import com.xxxfhf.meal.goods.domain.DishCostHistory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 成本取价的口径。
 *
 * <p>这套规则要同时成立三件事，任一条错了都会让「改价不翻旧账」失效：
 * 跨生效日取最近那版、同日多版取 id 最大的（纠错生效）、没有版本时回落当前价。
 */
class CostResolverTest {

    private static final Long DISH = 1L;
    private static final LocalDate D_2020 = LocalDate.of(2020, 1, 1);
    private static final LocalDate D_NOV20 = LocalDate.of(2026, 11, 20);
    private static final LocalDate D_DEC02 = LocalDate.of(2026, 12, 2);

    @Test
    @DisplayName("跨生效日：11-15 用旧价，12-02 用新价 —— 改价不翻旧账")
    void picksVersionByServeDate() {
        CostResolver resolver = CostResolver.load(List.of(
                version(1L, 300, D_2020),
                version(2L, 360, D_DEC02)
        ), Map.of(DISH, 360));

        assertThat(resolver.on(DISH, LocalDate.of(2026, 11, 15))).isEqualTo(300);
        assertThat(resolver.on(DISH, D_DEC02)).isEqualTo(360);
        assertThat(resolver.on(DISH, LocalDate.of(2026, 12, 31))).isEqualTo(360);
    }

    @Test
    @DisplayName("补录一条中间的版本：它只覆盖自己的区间，不碰前面也不碰后面")
    void backdatedVersionCoversItsWindowOnly() {
        CostResolver resolver = CostResolver.load(List.of(
                version(1L, 300, D_2020),
                version(2L, 360, D_DEC02),
                version(3L, 320, D_NOV20)
        ), Map.of(DISH, 360));

        assertThat(resolver.on(DISH, LocalDate.of(2026, 11, 19))).isEqualTo(300);
        assertThat(resolver.on(DISH, D_NOV20)).isEqualTo(320);
        assertThat(resolver.on(DISH, LocalDate.of(2026, 12, 1))).isEqualTo(320);
        assertThat(resolver.on(DISH, D_DEC02)).isEqualTo(360);
    }

    @Test
    @DisplayName("同一生效日多版：取 id 最大的，纠错才生效")
    void sameDayTakesHighestId() {
        CostResolver resolver = CostResolver.load(List.of(
                version(5L, 3600, D_DEC02),
                version(7L, 300, D_NOV20),
                version(6L, 360, D_DEC02)
        ), Map.of(DISH, 360));

        // 6 是纠错后的版本；5 那行（3600）留在表里可追溯，但不再参与计算
        assertThat(resolver.on(DISH, D_DEC02)).isEqualTo(360);
    }

    @Test
    @DisplayName("版本值本身是 null：返回 null 表示缺成本，绝不回落到当前价")
    void nullVersionStaysNull() {
        CostResolver resolver = CostResolver.load(List.of(
                version(1L, 300, D_2020),
                version(2L, null, D_DEC02)
        ), Map.of(DISH, 300));

        assertThat(resolver.on(DISH, LocalDate.of(2026, 12, 10))).isNull();
    }

    @Test
    @DisplayName("该日之前一条版本都没有：回落 dish.cost_price（历史数据不完整的兜底）")
    void fallsBackWhenNoVersionBeforeDate() {
        CostResolver resolver = CostResolver.load(List.of(
                version(1L, 360, D_DEC02)
        ), Map.of(DISH, 360));

        assertThat(resolver.on(DISH, LocalDate.of(2026, 11, 15))).isEqualTo(360);
    }

    @Test
    @DisplayName("一条版本都没有、也没有兜底价：null")
    void noVersionAndNoFallback() {
        assertThat(CostResolver.empty(Map.of()).on(DISH, D_DEC02)).isNull();
    }

    @Test
    @DisplayName("别的菜的版本不会串味")
    void versionsAreScopedByDish() {
        CostResolver resolver = CostResolver.load(List.of(
                version(1L, 300, D_2020),
                version(2L, 900, D_2020, 2L)
        ), Map.of(DISH, 300, 2L, 900));

        assertThat(resolver.on(DISH, D_DEC02)).isEqualTo(300);
        assertThat(resolver.on(2L, D_DEC02)).isEqualTo(900);
    }

    @Test
    @DisplayName("dishId 为空返回 null，不抛异常")
    void nullDishId() {
        assertThat(CostResolver.empty(Map.of()).on(null, D_DEC02)).isNull();
    }

    private static DishCostHistory version(Long id, Integer cost, LocalDate effectiveFrom) {
        return version(id, cost, effectiveFrom, DISH);
    }

    private static DishCostHistory version(Long id, Integer cost, LocalDate effectiveFrom, Long dishId) {
        DishCostHistory version = new DishCostHistory();
        version.setId(id);
        version.setDishId(dishId);
        version.setCostPrice(cost);
        version.setEffectiveFrom(effectiveFrom);
        return version;
    }
}
