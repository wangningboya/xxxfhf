package com.xxxfhf.meal.stat.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.finance.domain.FinanceDailySnapshot;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.finance.service.MoneyCalc;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.domain.DishCostHistory;
import com.xxxfhf.meal.goods.mapper.DishCostHistoryMapper;
import com.xxxfhf.meal.goods.mapper.DishMapper;
import com.xxxfhf.meal.goods.service.CostResolver;
import com.xxxfhf.meal.menu.domain.DailyMenu;
import com.xxxfhf.meal.menu.domain.MenuStatus;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.RegionSnapshot;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import org.springframework.stereotype.Service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 经营分析（P1-1）。四个端点共用同一套口径与同一份订单集合。
 *
 * <p><b>为什么不建汇总表</b>：单店日均几十单、一年上限万级行，一次
 * {@code serve_date BETWEEN} 拉回来在内存里分桶即可。建汇总表就要维护增量、
 * 补数、失败重跑，这个体量纯亏 —— 而"亏"的具体表现是报表某天莫名少一批单，
 * 且没人会想到去查那张表。
 *
 * <p><b>金额冻结、结构实时</b>：
 * <ul>
 *   <li>营业额：已结账日读 {@code finance_daily_snapshot.check_net_received}，
 *       与对账页逐位相等。不这么做的后果是「报表差 1 块钱」永远解释不清；</li>
 *   <li>订单数 / 销量 / 区域 / 毛利：实时算。<b>订单数不能读快照的
 *       {@code order_count}</b> —— 那一列是「当天提交的全部订单数」（含待接单、
 *       取消、拒单），而这里的口径是「接单及之后」（{@link OrderStatus#PREP_INCLUDED}）。
 *       两个数在同一天能差出好几单，混用会让「17 单、客单价 60」变成「21 单、48.6」；</li>
 *   <li>毛利里的成本取**该供餐日生效价**（{@link CostResolver}），所以改价不翻旧账。</li>
 * </ul>
 *
 * <p><b>查询不按状态过滤</b>：退款额来自已取消 / 已拒单的单，用 {@code PREP_INCLUDED}
 * 过滤会把这部分钱漏掉。状态分流在内存里做。
 */
@Service
public class StatService {

    /** 区间上限。366 天直接拒绝，**不静默截断** —— 截断会让人以为看的是整年。 */
    public static final int MAX_RANGE_DAYS = 365;
    private static final int DEFAULT_RANK_LIMIT = 10;
    private static final int MAX_RANK_LIMIT = 50;
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM-dd");
    private static final DateTimeFormatter YEAR_MONTH = DateTimeFormatter.ofPattern("yyyy-MM");

    private final OrderMapper orderMapper;
    private final FinanceSnapshotService snapshotService;
    private final DishCostHistoryMapper costHistoryMapper;
    private final DishMapper dishMapper;
    private final DailyMenuMapper menuMapper;
    private final ConfigService configService;

    public StatService(OrderMapper orderMapper, FinanceSnapshotService snapshotService,
                       DishCostHistoryMapper costHistoryMapper, DishMapper dishMapper,
                       DailyMenuMapper menuMapper, ConfigService configService) {
        this.orderMapper = orderMapper;
        this.snapshotService = snapshotService;
        this.costHistoryMapper = costHistoryMapper;
        this.dishMapper = dishMapper;
        this.menuMapper = menuMapper;
        this.configService = configService;
    }

    /* ==================== 一、指标卡 ==================== */

    /**
     * 四张卡：营业额 / 订单数 / 客单价 / 毛利额（含缺成本单数）。
     *
     * <p><b>客单价的分母不是订单数</b>，是「净已收 > 0 的单数」。某天 17 单只有 15 单
     * 收到钱，客单价该是 900/15 = 60，不是 900/17 = 52.9 —— 后者会把涨价的效果自己抹平。
     * 两个分母不同，页面上必须各写一句脚注。
     */
    public StatOverview overview(LocalDate from, LocalDate to) {
        Range range = requireRange(from, to);
        List<Order> orders = ordersInRange(range);
        Map<LocalDate, FinanceDailySnapshot> snapshots = snapshots(range);

        int revenue = 0;
        int orderCount = 0;
        int paidOrderCount = 0;
        int discountAmount = 0;
        Map<LocalDate, Integer> liveRevenue = new HashMap<>();
        for (Order order : orders) {
            if (MoneyCalc.counted(order)) {
                orderCount++;
            }
            if (MoneyCalc.netReceived(order) > 0) {
                paidOrderCount++;
            }
            // 让利只算有效单：取消 / 拒单的券已经退回或作废，那笔优惠没有真的发生
            if (MoneyCalc.isValid(order) && order.getDiscountAmount() != null) {
                discountAmount += order.getDiscountAmount();
            }
            if (order.getServeDate() != null) {
                liveRevenue.merge(order.getServeDate(), MoneyCalc.netReceived(order), Integer::sum);
            }
        }
        // 营业额按日取：已结账日读快照，未结账日实时。快照日多算的只有「结账后又改动」的差异
        for (LocalDate date : datesOf(orders, snapshots)) {
            FinanceDailySnapshot snapshot = snapshots.get(date);
            revenue += snapshot == null
                    ? liveRevenue.getOrDefault(date, 0)
                    : netReceivedOf(snapshot);
        }

        int packageCost = packageCost();
        CostResolver resolver = resolver(range.to());
        int costedRevenue = 0;
        int costedAmount = 0;
        int costedOrderCount = 0;
        int missingCostOrderCount = 0;
        for (Order order : orders) {
            if (!MoneyCalc.counted(order)) {
                continue;
            }
            Integer cost = costOf(order, resolver, packageCost);
            if (cost == null) {
                missingCostOrderCount++;
                continue;
            }
            costedOrderCount++;
            // 分子分母同源：只把「有成本的单」的钱算进分母，缺成本的单两边都不进。
            // 只剔成本不剔收入，等于把缺失成本当 0，毛利率会被抬高近 10 个点
            costedRevenue += MoneyCalc.netReceived(order);
            costedAmount += cost;
        }

        Integer grossProfit = costedOrderCount == 0 ? null : costedRevenue - costedAmount;
        Integer grossMargin = costedRevenue <= 0 || grossProfit == null
                ? null : (int) Math.round(grossProfit * 10000.0 / costedRevenue);
        Integer avgOrderAmount = paidOrderCount == 0
                ? null : (int) Math.round((double) revenue / paidOrderCount);

        return new StatOverview(range.from(), range.to(), revenue, orderCount, paidOrderCount,
                avgOrderAmount, grossProfit, grossMargin, costedRevenue,
                costedOrderCount, missingCostOrderCount, snapshots.size(), discountAmount);
    }

    /* ==================== 二、趋势 ==================== */

    /**
     * 趋势序列，支持按日 / 按周 / 按月三档粒度。
     *
     * <p>三档只换分桶键，不重复查库：一次区间查询后按不同 key 累加。
     * 周以**周一**为界、月以**每月 1 日**为界，都是自然周期而不是「最近 7 天滑动」——
     * 滑动窗口会让同一批单在相邻两次刷新之间换桶，数字跳动，无法比较。
     *
     * <p>没有供餐的日子**不产出点**（不补 0）：画 0 会把一段停业读成「生意暴跌到零」，
     * 这是最容易让人误判的一种画法。
     */
    public List<TrendPoint> trend(LocalDate from, LocalDate to, String granularity) {
        Range range = requireRange(from, to);
        Granularity unit = Granularity.of(granularity);
        List<Order> orders = ordersInRange(range);
        Map<LocalDate, FinanceDailySnapshot> snapshots = snapshots(range);

        // X 轴候选 = 有发布菜单的供餐日 ∪ 有订单的供餐日
        Set<LocalDate> serveDates = new TreeSet<>(menuDates(range));
        for (Order order : orders) {
            if (order.getServeDate() != null) {
                serveDates.add(order.getServeDate());
            }
        }

        Map<LocalDate, Integer> liveRevenue = new HashMap<>();
        Map<LocalDate, Integer> orderCountByDate = new HashMap<>();
        for (Order order : orders) {
            LocalDate date = order.getServeDate();
            if (date == null) {
                continue;
            }
            liveRevenue.merge(date, MoneyCalc.netReceived(order), Integer::sum);
            if (MoneyCalc.counted(order)) {
                orderCountByDate.merge(date, 1, Integer::sum);
            }
        }

        // 桶起点 -> [营业额, 订单数]
        Map<LocalDate, int[]> buckets = new TreeMap<>();
        for (LocalDate date : serveDates) {
            LocalDate key = unit.startOf(date);
            int[] cell = buckets.computeIfAbsent(key, ignored -> new int[2]);
            FinanceDailySnapshot snapshot = snapshots.get(date);
            cell[0] += snapshot == null
                    ? liveRevenue.getOrDefault(date, 0)
                    : netReceivedOf(snapshot);
            cell[1] += orderCountByDate.getOrDefault(date, 0);
        }

        List<TrendPoint> points = new ArrayList<>();
        for (Map.Entry<LocalDate, int[]> entry : buckets.entrySet()) {
            LocalDate start = entry.getKey();
            LocalDate end = unit.endOf(start);
            // 首尾桶只含区间内的天数：不标出来，「首周比第二周矮 60%」会被读成生意掉了
            boolean partial = start.isBefore(range.from()) || end.isAfter(range.to());
            points.add(new TrendPoint(start, unit.label(start, end), partial,
                    entry.getValue()[0], entry.getValue()[1]));
        }
        return points;
    }

    /* ==================== 三、销量排行 ==================== */

    /**
     * 盒饭销量 Top N。
     *
     * <p>按 {@code comboId} 聚合而不是按名字：改名后历史销量不该裂成两行，
     * 否则「红烧肉饭」和「红烧肉盖饭」各占一半，看不出趋势。显示名取该 id
     * **最近一笔订单的快照名**（订单按供餐日升序遍历，后写覆盖先写）。
     *
     * <p>并列按名称升序：不给并列一个确定顺序，每次刷新条形顺序都在跳。
     *
     * <p>行毛利用**商品口径**（售价快照 + 规格差价）× 份数 − 成本，不等于该行贡献的
     * 净已收（退款、配送费在订单级拆不下来）。排行只回答「哪道菜卖得好、大概赚多少」，
     * 不要拿它对总账。
     */
    public List<ComboRankRow> comboRank(LocalDate from, LocalDate to, Integer limit) {
        Range range = requireRange(from, to);
        int size = rankLimit(limit);
        List<Order> orders = ordersInRange(range);
        int packageCost = packageCost();
        CostResolver resolver = resolver(range.to());

        Map<Long, ComboAcc> acc = new LinkedHashMap<>();
        for (Order order : orders) {
            if (!MoneyCalc.counted(order) || order.getItems() == null) {
                continue;
            }
            for (OrderItem item : order.getItems()) {
                if (item.comboId() == null) {
                    continue;
                }
                ComboAcc row = acc.computeIfAbsent(item.comboId(), ignored -> new ComboAcc());
                int qty = MoneyCalc.qtyOf(item);
                row.qty += qty;
                row.goodsAmount += MoneyCalc.lineGoodsAmount(item);
                if (item.name() != null && !item.name().isBlank()) {
                    row.name = item.name();
                }
                Integer unitCost = lineUnitCost(item, resolver, order.getServeDate(), packageCost);
                if (unitCost == null) {
                    row.missingCost = true;
                } else {
                    row.cost += unitCost * qty;
                }
            }
        }

        List<ComboRankRow> rows = new ArrayList<>();
        for (Map.Entry<Long, ComboAcc> entry : acc.entrySet()) {
            ComboAcc value = entry.getValue();
            // 缺成本的行整行不出毛利：把已知部分加起来当总成本，毛利会被算高
            Integer cost = value.missingCost ? null : value.cost;
            Integer profit = cost == null ? null : value.goodsAmount - cost;
            Integer margin = cost == null || value.goodsAmount <= 0
                    ? null : (int) Math.round(profit * 10000.0 / value.goodsAmount);
            rows.add(new ComboRankRow(entry.getKey(),
                    value.name == null ? "（未命名盒饭）" : value.name,
                    value.qty, value.goodsAmount, cost, profit, margin));
        }
        rows.sort(Comparator.comparingInt(ComboRankRow::qty).reversed()
                .thenComparing(ComboRankRow::name, Comparator.nullsLast(String::compareTo)));
        return rows.size() > size ? new ArrayList<>(rows.subList(0, size)) : rows;
    }

    /* ==================== 四、区域分布 ==================== */

    /**
     * 区域分布。按订单的**地址快照**归集，不按用户当前地址 —— 人搬家了，
     * 历史单仍该算在原区域，否则上个月的配送记录会跟着一个新地址跑。
     *
     * <p>「自取」与「未记录」各占一行，**不并入任何区域**：并进去会让某个区
     * 凭空多出一批不需要配送的单，看起来像那个区突然爆发。
     */
    public List<RegionRankRow> regionRank(LocalDate from, LocalDate to) {
        Range range = requireRange(from, to);
        List<Order> orders = ordersInRange(range);

        Map<String, RegionAcc> acc = new LinkedHashMap<>();
        for (Order order : orders) {
            if (!MoneyCalc.counted(order)) {
                continue;
            }
            String key;
            String name;
            if (OrderStatus.TYPE_PICKUP.equals(order.getDeliveryType())) {
                key = "pickup";
                name = "自取";
            } else {
                RegionSnapshot snapshot = order.getRegionSnapshot();
                if (snapshot != null && snapshot.regionId() != null) {
                    key = "r" + snapshot.regionId();
                    name = snapshot.regionName() == null ? "（未命名区域）" : snapshot.regionName();
                } else if (order.getRegionId() != null) {
                    key = "r" + order.getRegionId();
                    name = "区域 #" + order.getRegionId();
                } else {
                    key = "unknown";
                    name = "未记录";
                }
            }
            RegionAcc row = acc.computeIfAbsent(key, ignored -> new RegionAcc(name));
            row.orderCount++;
            row.qty += MoneyCalc.qty(order);
            row.revenue += MoneyCalc.netReceived(order);
        }

        List<RegionRankRow> rows = new ArrayList<>();
        for (Map.Entry<String, RegionAcc> entry : acc.entrySet()) {
            RegionAcc value = entry.getValue();
            rows.add(new RegionRankRow(entry.getKey(), value.name,
                    value.orderCount, value.qty, value.revenue));
        }
        rows.sort(Comparator.comparingInt(RegionRankRow::orderCount).reversed()
                .thenComparing(RegionRankRow::name, Comparator.nullsLast(String::compareTo)));
        return rows;
    }

    /* ==================== 内部 ==================== */

    private List<Order> ordersInRange(Range range) {
        return orderMapper.selectList(Wrappers.<Order>lambdaQuery()
                .between(Order::getServeDate, range.from(), range.to())
                .orderByAsc(Order::getServeDate)
                .orderByAsc(Order::getOrderNo));
    }

    private Map<LocalDate, FinanceDailySnapshot> snapshots(Range range) {
        return snapshotService.latestInRange(range.from(), range.to());
    }

    /** 区间内「有发布菜单」的供餐日。草稿不算 —— 用户端看不到，也就不会产生订单。 */
    private List<LocalDate> menuDates(Range range) {
        List<DailyMenu> menus = menuMapper.selectList(Wrappers.<DailyMenu>lambdaQuery()
                .between(DailyMenu::getServeDate, range.from(), range.to())
                .eq(DailyMenu::getStatus, MenuStatus.PUBLISHED)
                .select(DailyMenu::getServeDate));
        List<LocalDate> dates = new ArrayList<>();
        for (DailyMenu menu : menus) {
            if (menu.getServeDate() != null) {
                dates.add(menu.getServeDate());
            }
        }
        return dates;
    }

    /** 区间内需要出现在报表上的日子：有订单的 ∪ 已结账的（结账日可能当天没下单）。 */
    private Set<LocalDate> datesOf(List<Order> orders, Map<LocalDate, FinanceDailySnapshot> snapshots) {
        Set<LocalDate> dates = new TreeSet<>(snapshots.keySet());
        for (Order order : orders) {
            if (order.getServeDate() != null) {
                dates.add(order.getServeDate());
            }
        }
        return dates;
    }

    private static int netReceivedOf(FinanceDailySnapshot snapshot) {
        return snapshot.getCheckNetReceived() == null ? 0 : snapshot.getCheckNetReceived();
    }

    /**
     * 构建取价器：一次取回区间末尾之前的全部版本，再取全部菜品的当前价做兜底。
     *
     * <p>版本表一年只有几十行，全取比「先收集区间内出现的 dishId 再按 id 查」更简单，
     * 也少一次往返。菜品表几百行，一并取回做兜底，免得为缺基线版本的历史菜各查一次。
     */
    private CostResolver resolver(LocalDate to) {
        List<DishCostHistory> versions = costHistoryMapper.selectList(
                Wrappers.<DishCostHistory>lambdaQuery()
                        .le(DishCostHistory::getEffectiveFrom, to));
        Map<Long, Integer> fallback = new HashMap<>();
        List<Dish> dishes = dishMapper.selectList(null);
        if (dishes != null) {
            for (Dish dish : dishes) {
                fallback.put(dish.getId(), dish.getCostPrice());
            }
        }
        return CostResolver.load(versions, fallback);
    }

    private int packageCost() {
        return configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT);
    }

    private static Integer costOf(Order order, CostResolver resolver, int packageCost) {
        return MoneyCalc.orderCost(order,
                dishId -> resolver.on(dishId, order.getServeDate()), packageCost);
    }

    /** 单份盒饭成本（分）：Σ(组成菜 qty × 该日成本) + 包装；任一菜缺成本返回 null。 */
    private static Integer lineUnitCost(OrderItem item, CostResolver resolver,
                                        LocalDate serveDate, int packageCost) {
        List<ComboDish> dishes = item.dishes();
        if (dishes == null || dishes.isEmpty()) {
            return null;
        }
        int unit = packageCost;
        for (ComboDish dish : dishes) {
            Integer cost = resolver.on(dish.dishId(), serveDate);
            if (cost == null) {
                return null;
            }
            unit += cost * dish.qtyOrDefault();
        }
        return unit;
    }

    private static int rankLimit(Integer limit) {
        if (limit == null) {
            return DEFAULT_RANK_LIMIT;
        }
        if (limit < 1) {
            throw BizException.param("limit 必须大于 0");
        }
        return Math.min(limit, MAX_RANK_LIMIT);
    }

    /**
     * 区间守卫。三条都返回 400 而不是悄悄修正：
     * 修正过的区间与用户以为看到的区间不是一回事，而报表最怕「看错了还不知道」。
     */
    private Range requireRange(LocalDate from, LocalDate to) {
        if (from == null || to == null) {
            throw BizException.param("请选择开始与结束日期");
        }
        if (from.isAfter(to)) {
            throw BizException.param("开始日期不能晚于结束日期");
        }
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days > MAX_RANGE_DAYS) {
            throw BizException.param("区间最多 " + MAX_RANGE_DAYS + " 天，请缩小范围");
        }
        return new Range(from, to);
    }

    private record Range(LocalDate from, LocalDate to) {
    }

    private static final class ComboAcc {
        private String name;
        private int qty;
        private int goodsAmount;
        private int cost;
        private boolean missingCost;
    }

    private static final class RegionAcc {
        private final String name;
        private int orderCount;
        private int qty;
        private int revenue;

        private RegionAcc(String name) {
            this.name = name;
        }
    }

    /* ==================== 视图 ==================== */

    /**
     * 指标卡。
     *
     * @param revenue               营业额（净已收，分）
     * @param orderCount            订单数（{@code PREP_INCLUDED}）
     * @param paidOrderCount        净已收 > 0 的单数，客单价的分母
     * @param avgOrderAmount        客单价（分）；分母 0 时为 {@code null}
     * @param grossProfit           毛利额（分）；一单成本都没有时为 {@code null}
     * @param grossMargin           毛利率（万分比，6535 = 65.35%）；分母 0 时为 {@code null}
     * @param costedRevenue         有成本单的净已收（毛利率的分母）
     * @param costedOrderCount      有成本单数
     * @param missingCostOrderCount 缺成本的单数（页面写「另 N 单缺成本」）
     * @param closedDays            区间内已结账的天数（页面标「含 N 天已结账」）
     */
    public record StatOverview(LocalDate from, LocalDate to, int revenue, int orderCount,
                               int paidOrderCount, Integer avgOrderAmount,
                               Integer grossProfit, Integer grossMargin, int costedRevenue,
                               int costedOrderCount, int missingCostOrderCount, int closedDays,
                               /**
                                * 优惠让利（分）：区间内**有效单**的券优惠合计。
                                *
                                * <p>为什么要单列：营业额按券后实收算，比菜单价算出来的少一截。
                                * 有这一列，商家能把「本来能收多少 → 让了多少 → 实际收多少」串起来看；
                                * 没有它，第一反应永远是「系统算错了」。
                                *
                                * <p>取**实时**而不是快照：券额是下单那一刻就定死的快照，
                                * 改券模板不回写，所以实时与结账那一刻必然一致。
                                *
                                * <p>只算有效单：取消 / 拒单的券按 4.4 退回或作废，让利没有真的发生。
                                */
                               int discountAmount) {
    }

    /**
     * 趋势点。
     *
     * @param bucketStart 分桶起点（按日 = 当天；按周 = 周一；按月 = 1 日）
     * @param label       X 轴标签：{@code 12-03} / {@code 12-01~12-07} / {@code 2026-12}
     * @param partial     首尾不完整的周期（只含区间内天数），前端加 {@code *}
     */
    public record TrendPoint(LocalDate bucketStart, String label, boolean partial,
                             int revenue, int orderCount) {
    }

    /**
     * 销量排行行。毛利用商品口径（售价快照），与该行贡献的净已收不同。
     *
     * @param cost        行成本（分）；缺成本为 {@code null}
     * @param grossProfit 行毛利（分）；缺成本为 {@code null}
     * @param grossMargin 行毛利率（万分比）；缺成本或金额为 0 时为 {@code null}
     */
    public record ComboRankRow(Long comboId, String name, int qty, int goodsAmount,
                               Integer cost, Integer grossProfit, Integer grossMargin) {
    }

    /** 区域分布行。{@code key} 用于前端稳定渲染，{@code name} 用于显示。 */
    public record RegionRankRow(String key, String name, int orderCount, int qty, int revenue) {
    }

    /* ==================== 粒度 ==================== */

    /**
     * 趋势分桶粒度。**非法值抛 400，不回落 {@code day}**：
     * 回落会让人以为切换成功，看到的却是另一张图。
     */
    public enum Granularity {

        DAY, WEEK, MONTH;

        public static Granularity of(String raw) {
            String value = raw == null ? "" : raw.trim().toLowerCase();
            if (value.isEmpty()) {
                return DAY;
            }
            return switch (value) {
                case "day" -> DAY;
                case "week" -> WEEK;
                case "month" -> MONTH;
                default -> throw BizException.param("granularity 只能是 day / week / month");
            };
        }

        public LocalDate startOf(LocalDate date) {
            return switch (this) {
                case DAY -> date;
                // ISO 周一为界。不用「最近 7 天滑动」：那会让同一批单在相邻两次刷新间换桶
                case WEEK -> date.with(DayOfWeek.MONDAY);
                case MONTH -> date.withDayOfMonth(1);
            };
        }

        public LocalDate endOf(LocalDate start) {
            return switch (this) {
                case DAY -> start;
                case WEEK -> start.plusDays(6);
                case MONTH -> start.withDayOfMonth(start.lengthOfMonth());
            };
        }

        public String label(LocalDate start, LocalDate end) {
            return switch (this) {
                case DAY -> start.format(MONTH_DAY);
                case WEEK -> start.format(MONTH_DAY) + "~" + end.format(MONTH_DAY);
                case MONTH -> start.format(YEAR_MONTH);
            };
        }
    }
}
