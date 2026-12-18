package com.xxxfhf.meal.goods.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.audit.AuditHelper;
import com.xxxfhf.meal.audit.domain.AuditActions;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.dict.domain.DictCodes;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.goods.domain.Combo;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.domain.DishCostHistory;
import com.xxxfhf.meal.goods.domain.GoodsStatus;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.goods.mapper.DishCostHistoryMapper;
import com.xxxfhf.meal.goods.mapper.DishMapper;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 菜品库（原料层）。
 *
 * 三条规则贯穿全类：
 * 1. **菜品不单独定价**，价格挂在盒饭上；这里根本没有价格字段
 * 2. **被任一盒饭引用就不能删**，只能停用 —— 停用后从盒饭选择器里消失，
 *    但已经把它配进盒饭的不受影响（需求 4.2）
 * 3. **成本是版本化的**（需求 4.24「历史成本」）：每变一次追加一行
 *    {@code dish_cost_history}，{@code dish.cost_price} 只是「当前价」的投影。
 *    于是改价不翻旧账、补录又能把过去那些天补齐——口径见集中版 8.5
 */
@Service
public class DishService {

    private static final Logger log = LoggerFactory.getLogger(DishService.class);

    /** 成本历史面板一次最多回多少版。超出置 {@code truncated}，由前端提示「只显示最近 N 版」 */
    private static final int MAX_HISTORY = 50;

    private final DishMapper dishMapper;
    private final ComboMapper comboMapper;
    /** 成本版本表：真相在这里，dish.cost_price 只是投影缓存 */
    private final DishCostHistoryMapper costHistoryMapper;
    /** 只读：补录前要算出「会重算几天、几单」，靠订单里的 items 快照判断 */
    private final OrderMapper orderMapper;
    /** 商品变更留痕（需求 4.19 / F-J13）：菜品是原料层，改一次会影响所有引用它的盒饭 */
    private final AuditService auditService;
    /** 原料分类取字典校验（需求 4.22）；本期没有维护入口，只在传了值时才校验 */
    private final DictService dictService;

    public DishService(DishMapper dishMapper, ComboMapper comboMapper,
                       DishCostHistoryMapper costHistoryMapper, OrderMapper orderMapper,
                       AuditService auditService, DictService dictService) {
        this.dishMapper = dishMapper;
        this.comboMapper = comboMapper;
        this.costHistoryMapper = costHistoryMapper;
        this.orderMapper = orderMapper;
        this.auditService = auditService;
        this.dictService = dictService;
    }

    /** 菜品列表。商家端用，停用的也要看得到（否则没法重新启用）。 */
    public List<Dish> list(String keyword, String status) {
        String kw = keyword == null ? "" : keyword.trim();
        return dishMapper.selectList(Wrappers.<Dish>lambdaQuery()
                .like(!kw.isEmpty(), Dish::getName, kw)
                .eq(status != null && !status.isBlank(), Dish::getStatus, status)
                .orderByAsc(Dish::getSort)
                .orderByAsc(Dish::getName));
    }

    /**
     * 新增 / 编辑菜品。
     *
     * <p>成本的写法是「追加一版 + 重算投影」：先判断这一版要不要写（日常改价且值没变就跳过），
     * 写完再按「{@code effective_from <= 今天} 的最后一条」重算 {@code dish.cost_price}。
     * 重算这一步**不判断本次填的是今天还是过去**——补录一条更早的版本时投影不该回退，
     * 而第一次补录时投影又该跟着变，只有统一重算才能两种情况都对。
     *
     * @param id 为空表示新增；非空表示编辑
     */
    @Transactional
    public Dish save(DishCommand cmd) {
        String name = requireName(cmd.name());
        LocalDate today = LocalDate.now();
        LocalDate effectiveFrom = resolveEffectiveFrom(cmd.effectiveFrom(), today);
        boolean backdate = effectiveFrom.isBefore(today);
        Integer newCost = requireCost(cmd.costPrice());
        String reason = resolveReason(cmd.reason(), backdate);
        boolean creating = cmd.id() == null;

        Dish dish;
        if (creating) {
            dish = new Dish();
            dish.setStatus(GoodsStatus.ENABLED);
            dish.setSort(cmd.sort() == null ? 0 : cmd.sort());
        } else {
            dish = require(cmd.id());
            // 编辑时 sort 传 null 表示「不动」，而不是「归零」——
            // 否则前端只改个名字就会把排序清掉
            if (cmd.sort() != null) {
                dish.setSort(cmd.sort());
            }
        }
        dish.setName(name);
        // 原料分类本期没有维护入口（需求 4.22）：**传了才改**。
        // 无条件 set 的后果是任何只改名字的调用都会把它顺手清空 —— 这正是
        // ComboService 早年踩过的坑，这里不重复。
        if (cmd.categoryCode() != null) {
            dish.setCategoryCode(dictService.requireValue(
                    DictCodes.DISH_CATEGORY, "原料分类", cmd.categoryCode(), "保存菜品"));
        }
        // 成本是**整体覆盖**，不是「传了才改」：两个前端入口（后台 DishList.vue
        // 编辑抽屉、小程序 dishes.js 表单，后者 v3.124 起）保存时都始终携带这个字段，
        // 清空输入框就是要清掉成本，若按「null = 不动」处理，成本就永远删不掉了。
        // 与 categoryCode / sort 的取舍相反，是因为那两项有「不传 = 不改」的必要。
        // v3.124 之前小程序保存不传本字段，每次在小程序改菜名都会把成本清成「未录」。
        if (creating) {
            dish.setCostPrice(newCost);
            dishMapper.insert(dish);
            // 建菜就写基线版本，保证任何供餐日取价都命中，不会走「无版本回落投影」的兜底
            insertVersion(dish.getId(), effectiveFrom, newCost, reason);
            log.info("新增菜品 id={} name={} 基线成本={}", dish.getId(), name, newCost);
        } else {
            Integer currentOn = costOn(dish.getId(), effectiveFrom);
            // 补录（生效日早于今天）总是留一行：那是显式知情动作，值没变也值得留痕。
            // 日常改价只在值真的变了才写 —— 否则前端每次提交全字段都会留一行噪音，
            // 「只改名称的调用不得改动成本」也靠这条守住。
            if (backdate || !Objects.equals(currentOn, newCost)) {
                insertVersion(dish.getId(), effectiveFrom, newCost, reason);
                log.info("菜品成本变更 id={} name={} 生效日={} {} -> {} 原因={}",
                        dish.getId(), name, effectiveFrom, currentOn, newCost, reason);
            }
            // 投影必须重算，不能直接 set newCost：补录一条更早的版本时，
            // 今天真正生效的仍是后面那版，当前价不该被历史补录带偏
            dish.setCostPrice(costOn(dish.getId(), today));
            dishMapper.updateById(dish);
            log.info("编辑菜品 id={} name={}", dish.getId(), name);
        }
        auditService.record(AuditActions.TABLE_DISH, dish.getId(),
                creating ? AuditActions.DISH_CREATE : AuditActions.DISH_UPDATE,
                (creating ? "新增菜品：" : "修改菜品：") + name
                        + "｜成本：" + costText(newCost)
                        + (backdate ? "｜补录生效日：" + effectiveFrom + "｜原因：" + reason : "")
                        + (creating ? "" : "｜状态：" + GoodsStatus.label(dish.getStatus())));
        return dish;
    }

    /** 启用 / 停用。停用不会影响已把它配进盒饭的那些盒饭。 */
    @Transactional
    public Dish updateStatus(Long id, String status) {
        requireStatus(status);
        Dish dish = require(id);
        dish.setStatus(status);
        dishMapper.updateById(dish);
        log.info("菜品状态变更 id={} -> {}", id, status);
        auditService.record(AuditActions.TABLE_DISH, id, AuditActions.DISH_STATUS,
                "菜品「" + dish.getName() + "」" + GoodsStatus.label(status));
        return dish;
    }

    /** 删除。被盒饭引用时拒绝，并点名是哪几个盒饭，让商家能判断该不该停用。 */
    @Transactional
    public void delete(Long id) {
        Dish dish = require(id);
        List<String> usedBy = comboNamesUsing(id);
        if (!usedBy.isEmpty()) {
            throw BizException.conflict("「" + dish.getName() + "」正被 " + usedBy.size()
                    + " 个盒饭引用（" + preview(usedBy) + "），只能停用不能删除");
        }
        dishMapper.deleteById(id);
        log.info("删除菜品 id={} name={}", id, dish.getName());
        auditService.record(AuditActions.TABLE_DISH, id, AuditActions.DISH_DELETE,
                "删除菜品：" + dish.getName());
    }

    public Dish require(Long id) {
        Dish dish = id == null ? null : dishMapper.selectById(id);
        if (dish == null) {
            throw BizException.notFound("菜品不存在");
        }
        return dish;
    }

    /**
     * 哪些盒饭引用了这道菜。
     *
     * 盒饭的组成存在 JSON 列里，没有关联表可 join，所以整表取回在内存里比。
     * 单店盒饭数量在几十个量级，这个代价可以接受；真到上千个再考虑冗余一张关联表。
     */
    private List<String> comboNamesUsing(Long dishId) {
        List<Combo> combos = comboMapper.selectList(Wrappers.<Combo>lambdaQuery()
                .select(Combo::getId, Combo::getName, Combo::getDishes));
        List<String> names = new ArrayList<>();
        for (Combo combo : combos) {
            if (combo.getDishes() == null) {
                continue;
            }
            for (ComboDish item : combo.getDishes()) {
                if (dishId.equals(item.dishId())) {
                    names.add(combo.getName());
                    break;
                }
            }
        }
        return names;
    }

    private static String requireName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty()) {
            throw BizException.param("请填写菜品名称");
        }
        if (name.length() > 64) {
            throw BizException.param("菜品名称最多 64 个字");
        }
        return name;
    }

    private static void requireStatus(String status) {
        if (!GoodsStatus.ENABLED.equals(status) && !GoodsStatus.DISABLED.equals(status)) {
            throw BizException.param("状态只能是 enabled 或 disabled");
        }
    }

    /**
     * 单份原料成本（分）。null = 未录入，允许；0 = 真的不要钱，也允许。
     *
     * 上限 999.99 元不是业务约束，是防手滑：成本填成 9999 元会让所有盒饭毛利显示成大额亏损，
     * 而页面不会报错。下限只挡负数——负成本会让毛利高过售价，比缺数据更容易误导。
     */
    private static Integer requireCost(Integer cost) {
        if (cost == null) {
            return null;
        }
        if (cost < 0) {
            throw BizException.param("成本不能为负数");
        }
        if (cost > 99999) {
            throw BizException.param("单份成本最多 999.99 元");
        }
        return cost;
    }

    /* ==================== 成本版本 ==================== */

    /**
     * 某道菜在某一天生效的成本（分）。取 {@code effective_from <= date} 的最后一条，
     * 同一生效日多版取 id 最大的（纠错生效）。没有版本返回 {@code null}。
     */
    private Integer costOn(Long dishId, LocalDate date) {
        DishCostHistory latest = costHistoryMapper.selectOne(Wrappers.<DishCostHistory>lambdaQuery()
                .eq(DishCostHistory::getDishId, dishId)
                .le(DishCostHistory::getEffectiveFrom, date)
                .orderByDesc(DishCostHistory::getEffectiveFrom)
                .orderByDesc(DishCostHistory::getId)
                .last("LIMIT 1"));
        return latest == null ? null : latest.getCostPrice();
    }

    private void insertVersion(Long dishId, LocalDate effectiveFrom, Integer costPrice, String reason) {
        DishCostHistory version = new DishCostHistory();
        version.setDishId(dishId);
        version.setCostPrice(costPrice);
        version.setEffectiveFrom(effectiveFrom);
        version.setOperatorId(AuditHelper.actor());
        version.setReason(reason);
        version.setCreatedAt(LocalDateTime.now());
        costHistoryMapper.insert(version);
    }

    /**
     * 补录的影响面：该菜在 {@code [from, today]} 内出现在多少个订单、多少个供餐日里，
     * 以及这次写入会「接管」哪一段（上一版 / 下一版）。
     *
     * <p>只读 {@code order.items} 的 JSON 快照（按 {@code dishes[].dishId} 匹配）与
     * {@code serve_date}，**只计 PREP_INCLUDED**（已接单及之后）——待接单与取消 / 拒单的单
     * 既不进销量也不进成本，把它们算进来只会让人以为改了更多历史。
     *
     * <p>不用 SQL 的 {@code JSON_CONTAINS}：它用不上索引，且不同 MySQL 版本对路径表达式的
     * 行为有差异。单店区间内几百上千单，一次查询 + 内存过滤更快也更可控。
     *
     * <p>预检接口与保存接口**必须共用这一个方法**：两处各写一份，迟早出现
     * 「弹窗说 3 天、存完说 4 天」，用户会开始怀疑这个数。
     *
     * <p><b>为什么还要返回上下边界</b>：只说「影响 12 天」不能让人判断这次改得对不对 ——
     * 他不知道这 12 天是被哪两版夹着的。给出「上一版 11-01 ¥3.20、下一版 12-02 ¥3.50」，
     * 才能让人意识到自己选的日期会把 12-02 之前全部吃掉。这是 D 方案可用性的前提（集中版 8.7）。
     */
    public AffectedCost countAffected(Long dishId, LocalDate from, LocalDate today) {
        require(dishId);
        LocalDate start = from == null ? today : from;
        DishCostHistory prev = neighborVersion(dishId, start, false);
        DishCostHistory next = neighborVersion(dishId, start, true);
        if (!start.isBefore(today)) {
            // 生效日是今天或未来：不影响任何历史，天数与单数都是 0
            return new AffectedCost(0, 0, start,
                    prev == null ? null : prev.getEffectiveFrom(), prev == null ? null : prev.getCostPrice(),
                    next == null ? null : next.getEffectiveFrom(), next == null ? null : next.getCostPrice());
        }
        List<Order> orders = orderMapper.selectList(Wrappers.<Order>lambdaQuery()
                .select(Order::getId, Order::getServeDate, Order::getItems, Order::getStatus)
                .ge(Order::getServeDate, start)
                .le(Order::getServeDate, today)
                .in(Order::getStatus, OrderStatus.PREP_INCLUDED));
        int orderCount = 0;
        Set<LocalDate> days = new HashSet<>();
        for (Order order : orders) {
            if (containsDish(order.getItems(), dishId)) {
                orderCount++;
                if (order.getServeDate() != null) {
                    days.add(order.getServeDate());
                }
            }
        }
        return new AffectedCost(orderCount, days.size(), start,
                prev == null ? null : prev.getEffectiveFrom(), prev == null ? null : prev.getCostPrice(),
                next == null ? null : next.getEffectiveFrom(), next == null ? null : next.getCostPrice());
    }

    /**
     * 相邻版本：{@code after = false} 取严格早于该日的最近一版，{@code true} 取严格晚于的最近一版。
     *
     * <p><b>两侧都严格</b>：同日若已有一版，它会被本次写入按「同日取 id 最大」顶掉，
     * 所以它既不是这次会接管的历史（那是同日之前的部分），也不该被当成「下一版」。
     */
    private DishCostHistory neighborVersion(Long dishId, LocalDate date, boolean after) {
        return costHistoryMapper.selectOne(Wrappers.<DishCostHistory>lambdaQuery()
                .eq(DishCostHistory::getDishId, dishId)
                .lt(!after, DishCostHistory::getEffectiveFrom, date)
                .gt(after, DishCostHistory::getEffectiveFrom, date)
                .orderByAsc(after, DishCostHistory::getEffectiveFrom)
                .orderByAsc(after, DishCostHistory::getId)
                .orderByDesc(!after, DishCostHistory::getEffectiveFrom)
                .orderByDesc(!after, DishCostHistory::getId)
                .last("LIMIT 1"));
    }

    /**
     * 成本版本列表（集中版 8.7）。
     *
     * <p>排序与 {@link CostResolver} **同源**（{@code effective_from DESC, id DESC}）：
     * 面板第一行和「实际生效那版」必须是同一个判定，否则这类不一致最难被发现。
     *
     * <p>限 {@value #MAX_HISTORY} 条并回 {@code truncated}，**不静默截断** —— 看漏一版
     * 会让人误判接管区间。{@code current} 标的是「{@code effective_from <= 今天} 的首条」，
     * 不是第一行（第一行可能本来就是过去日期，也可能同日有更早版本）。
     */
    public DishCostHistoryView costHistory(Long dishId) {
        Dish dish = require(dishId);
        List<DishCostHistory> all = costHistoryMapper.selectList(
                Wrappers.<DishCostHistory>lambdaQuery()
                        .eq(DishCostHistory::getDishId, dishId)
                        .orderByDesc(DishCostHistory::getEffectiveFrom)
                        .orderByDesc(DishCostHistory::getId));
        LocalDate today = LocalDate.now();
        boolean truncated = all.size() > MAX_HISTORY;
        List<DishCostHistory> limited = truncated ? all.subList(0, MAX_HISTORY) : all;
        List<DishCostHistoryView.Row> rows = new ArrayList<>(limited.size());
        boolean currentMarked = false;
        for (DishCostHistory version : limited) {
            // 倒序遍历里第一条 <= 今天的就是当前生效版，标记一次即可
            boolean current = !currentMarked && version.getEffectiveFrom() != null
                    && !version.getEffectiveFrom().isAfter(today);
            if (current) {
                currentMarked = true;
            }
            rows.add(new DishCostHistoryView.Row(version.getId(), version.getCostPrice(),
                    version.getEffectiveFrom(), version.getOperatorId(),
                    auditService.operatorName(version.getOperatorId()),
                    version.getReason(), version.getCreatedAt(), current));
        }
        return new DishCostHistoryView(dish.getId(), dish.getName(), dish.getCostPrice(),
                truncated, rows);
    }

    private static boolean containsDish(List<OrderItem> items, Long dishId) {
        if (items == null) {
            return false;
        }
        for (OrderItem item : items) {
            if (item.dishes() == null) {
                continue;
            }
            for (ComboDish dish : item.dishes()) {
                if (dishId.equals(dish.dishId())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 生效日：空按今天；**晚于今天一律拒**（不设下限，允许早于建菜日）。
     *
     * <p>拒绝未来日期是因为它只会制造账面空白：今天录、下周才生效，中间那些天用哪一版？
     * 允许早于建菜日则是有用的：老菜首次补录时，它的建菜日期可能本来就录得比实际晚。
     */
    private static LocalDate resolveEffectiveFrom(LocalDate raw, LocalDate today) {
        if (raw == null) {
            return today;
        }
        if (raw.isAfter(today)) {
            throw BizException.param("生效日不能晚于今天");
        }
        return raw;
    }

    /** 补录（生效日早于今天）必须写原因：那是唯一会改写历史毛利的入口。 */
    private static String resolveReason(String raw, boolean backdate) {
        String reason = trimToNull(raw);
        if (backdate && reason == null) {
            throw BizException.param("补录过去的成本必须填写原因");
        }
        if (reason != null && reason.length() > 200) {
            throw BizException.param("原因最多 200 个字");
        }
        return reason;
    }

    private static String costText(Integer cost) {
        if (cost == null) {
            return "未录入";
        }
        return String.format("%.2f 元", cost / 100.0);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** 错误文案里最多点三个名字，多了用「等」收尾，避免异常信息比屏幕还长。 */
    private static String preview(List<String> names) {
        if (names.size() <= 3) {
            return String.join("、", names);
        }
        return String.join("、", names.subList(0, 3)) + " 等";
    }

    /**
     * 保存入参。
     *
     * @param id            为空 = 新增
     * @param categoryCode  原料分类存值（字典 dish_category）；传 null 表示不动，
     *                      传了值就必须是启用着的项（传空串会因为「请选择原料分类」被拒）
     * @param sort          编辑时传 null 表示不修改排序
     * @param costPrice     单份原料成本（分）。**整体覆盖**：null 表示清空/未录入，
     *                      不是「不修改」——要保留原值，前端必须把原值一起回传
     * @param effectiveFrom 该版成本的生效供餐日；null = 今天（日常改价的默认路径）。
     *                      早于今天就等于「补录历史」，必须给 {@code reason}；
     *                      晚于今天直接 400，不制造「今天录、下周生效」的账面空白
     * @param reason        补录 / 纠错的原因，日常改价为空
     */
    public record DishCommand(Long id, String name, String categoryCode, Integer sort,
                              Integer costPrice, LocalDate effectiveFrom, String reason) {

        /** 日常改价（生效日 = 今天、无原因）的便捷构造，等价于显式传两个 null。 */
        public DishCommand(Long id, String name, String categoryCode, Integer sort, Integer costPrice) {
            this(id, name, categoryCode, sort, costPrice, null, null);
        }
    }

    /**
     * 补录的影响面。
     *
     * @param affectedOrderCount 区间内包含该菜的订单数（只计已接单及之后）
     * @param affectedDays       这些订单落在多少个供餐日上（= 有几个日子的毛利会变）
     * @param fromDate           计算起点，回显给前端拼提示文案
     * @param prevEffectiveFrom  该日期之前最近一版的生效日；无则为 {@code null}（早于所有版本）
     * @param prevCost           那一版的成本（分），可为 {@code null}（当时标为未录）
     * @param nextEffectiveFrom  该日期之后最近一版的生效日；无则为 {@code null}（接管到今天）
     * @param nextCost           那一版的成本（分），可为 {@code null}
     */
    public record AffectedCost(int affectedOrderCount, int affectedDays, LocalDate fromDate,
                               LocalDate prevEffectiveFrom, Integer prevCost,
                               LocalDate nextEffectiveFrom, Integer nextCost) {

        /** 只关心影响面、不关心边界时的便捷构造（现有调用与测试沿用）。 */
        public AffectedCost(int affectedOrderCount, int affectedDays, LocalDate fromDate) {
            this(affectedOrderCount, affectedDays, fromDate, null, null, null, null);
        }
    }

    /**
     * 成本版本列表。
     *
     * @param currentCostPrice 当前价投影（{@code dish.cost_price}），列表顶部概览用
     * @param truncated        是否超出 {@value #MAX_HISTORY} 条被截断（不静默截断）
     */
    public record DishCostHistoryView(Long dishId, String dishName, Integer currentCostPrice,
                                      boolean truncated, List<Row> rows) {

        /**
         * @param costPrice    该版成本（分）；{@code null} = 从该日起标为未录，前端显示「未录」而非 ¥0.00
         * @param operatorName 操作人（{@code 0} → 「系统」；账号已删 → id 字符串）
         * @param current      是否为当前生效版（{@code effective_from <= 今天} 的首条）
         */
        public record Row(Long id, Integer costPrice, LocalDate effectiveFrom, Long operatorId,
                          String operatorName, String reason, LocalDateTime createdAt,
                          boolean current) {
        }
    }
}
