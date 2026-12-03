package com.xxxfhf.meal.goods.service;

import com.xxxfhf.meal.goods.domain.DishCostHistory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 成本取价器：回答「某道菜在某个供餐日的成本是多少」。
 *
 * <p> 数据源是 {@code dish_cost_history}（追加式版本表）。用法固定为「一次载入、
 * 多次取价」：调用方先按区间把该出现过的全部菜品版本一次查回，再逐单逐菜问
 * {@link #on(Long, LocalDate)}。**不要每问一次查一次库**——90 天区间下那就是
 * M 单 × N 菜次查询，页面会直接卡到几秒。
 *
 * <p> 取价规则只有一条：{@code effective_from <= serveDate} 的行里，
 * 按 {@code (effective_from DESC, id DESC)} 取第一条。由此得到三件事：
 * <ul>
 *   <li><b>改价不翻旧账</b>：12-02 改价写的是「12-02 起 3.60」，11-15 取价时
 *       它排在 11 月那版之后，天然取不到；</li>
 *   <li><b>补录能进历史</b>：反过来插一条 11-20 的版本，11-20 之后的日子立刻改用它；</li>
 *   <li><b>同日多版取最新</b>：同一生效日再插一版就是纠错，靠 {@code id} 决胜。</li>
 * </ul>
 *
 * <p> 该菜在 {@code serveDate} 之前一条版本都没有时，回落 {@code dish.cost_price}
 * （当前价投影）并打 WARN —— 正常不该发生，建菜时就会写基线行；真出现了说明历史
 * 数据不完整，回落至少让页面有数可显示，但要在日志里留痕。
 */
public final class CostResolver {

    private static final Logger log = LoggerFactory.getLogger(CostResolver.class);

    /** dishId -> 该菜的全部版本，已按 (effectiveFrom ASC, id ASC) 排好。 */
    private final Map<Long, List<DishCostHistory>> versionsByDish;
    /** dishId -> dish.cost_price 当前投影；用于「该日之前没有版本」时兜底。 */
    private final Map<Long, Integer> fallback;
    /** 已经 WARN 过的菜，避免一次统计把同一道菜刷几百行日志。 */
    private final Set<Long> warned = new HashSet<>();

    private CostResolver(Map<Long, List<DishCostHistory>> versionsByDish, Map<Long, Integer> fallback) {
        this.versionsByDish = versionsByDish;
        this.fallback = fallback == null ? Map.of() : fallback;
    }

    /**
     * 载入版本行与兜底价。传入的集合不会被修改。
     *
     * @param versions 区间内的全部版本行，顺序随意（内部会排）
     * @param fallback dishId -> dish.cost_price；缺 key 表示「这个菜不存在」
     */
    public static CostResolver load(List<DishCostHistory> versions, Map<Long, Integer> fallback) {
        Map<Long, List<DishCostHistory>> grouped = new HashMap<>();
        if (versions != null) {
            for (DishCostHistory version : versions) {
                if (version == null || version.getDishId() == null || version.getEffectiveFrom() == null) {
                    continue;
                }
                grouped.computeIfAbsent(version.getDishId(), key -> new ArrayList<>()).add(version);
            }
        }
        Comparator<DishCostHistory> order = Comparator
                .comparing(DishCostHistory::getEffectiveFrom)
                .thenComparing(version -> version.getId() == null ? Long.MIN_VALUE : version.getId());
        grouped.values().forEach(list -> list.sort(order));
        return new CostResolver(grouped, fallback);
    }

    /** 一条版本都没有的取价器：所有菜都回落兜底价。 */
    public static CostResolver empty(Map<Long, Integer> fallback) {
        return new CostResolver(Map.of(), fallback);
    }

    /**
     * 某道菜在某供餐日的单份成本（分）。
     *
     * @return {@code null} = 该日缺成本（未录入或菜不存在），调用方必须显示「—」，
     *         **不能按 0 加总**
     */
    public Integer on(Long dishId, LocalDate serveDate) {
        if (dishId == null) {
            return null;
        }
        List<DishCostHistory> versions = versionsByDish.get(dishId);
        if (versions == null || serveDate == null) {
            return warnAndFallback(dishId, "该菜没有任何成本版本");
        }
        // 列表按生效日升序，从后往前找第一条 <= serveDate 的
        for (int i = versions.size() - 1; i >= 0; i--) {
            DishCostHistory version = versions.get(i);
            if (!version.getEffectiveFrom().isAfter(serveDate)) {
                return version.getCostPrice();
            }
        }
        return warnAndFallback(dishId, "该菜在 " + serveDate + " 之前没有成本版本");
    }

    private Integer warnAndFallback(Long dishId, String why) {
        if (warned.add(dishId)) {
            log.warn("成本取价回落当前价：dishId={}，{}。请检查 dish_cost_history 是否缺基线版本", dishId, why);
        }
        return fallback.get(dishId);
    }
}
