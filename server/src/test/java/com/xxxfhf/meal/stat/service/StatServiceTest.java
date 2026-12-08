package com.xxxfhf.meal.stat.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.finance.domain.FinanceDailySnapshot;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.domain.DishCostHistory;
import com.xxxfhf.meal.goods.mapper.DishCostHistoryMapper;
import com.xxxfhf.meal.goods.mapper.DishMapper;
import com.xxxfhf.meal.menu.domain.DailyMenu;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.domain.RegionSnapshot;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * 经营分析的聚合口径（P1-1）。
 *
 * <p>这页的数字会被直接拿去做定价决定，所以每条用例都在钉一个「错了不会报错、
 * 只会让人看错生意」的地方：
 * <ul>
 *   <li><b>订单数不读快照的 {@code order_count}</b> —— 那一列是「当天提交的全部订单数」，
 *       含待接单与取消，和这里的「接单及之后」能差好几单；</li>
 *   <li><b>客单价的分母是「净已收 &gt; 0 的单数」</b>，不是订单数；</li>
 *   <li><b>毛利率的分子分母同源</b>：缺成本的单两边都不进，只剔成本会把毛利率抬高近 10 个点；</li>
 *   <li><b>周以周一为界、月以 1 日为界</b>，首尾不完整周期标 {@code partial}；</li>
 *   <li><b>没有供餐的日子不产出点</b>（不补 0）——补 0 会把停业说成暴跌。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class StatServiceTest {

    /** 2026-12-01 是周二；它所在的自然周从 11-30（周一）开始。 */
    private static final LocalDate TUE = LocalDate.of(2026, 12, 1);
    private static final LocalDate WED = LocalDate.of(2026, 12, 2);
    private static final LocalDate THU = LocalDate.of(2026, 12, 3);
    private static final LocalDate SUN = LocalDate.of(2026, 12, 6);
    private static final LocalDate NEXT_MON = LocalDate.of(2026, 12, 7);

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private FinanceSnapshotService snapshotService;
    @Mock
    private DishCostHistoryMapper costHistoryMapper;
    @Mock
    private DishMapper dishMapper;
    @Mock
    private DailyMenuMapper menuMapper;
    @Mock
    private ConfigService configService;

    private StatService service;

    /** 无 MyBatis 上下文时，lambda 列名解析需要先注册实体的 TableInfo。 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Order.class);
        TableInfoHelper.initTableInfo(assistant, Dish.class);
        TableInfoHelper.initTableInfo(assistant, DishCostHistory.class);
        TableInfoHelper.initTableInfo(assistant, DailyMenu.class);
    }

    @BeforeEach
    void setUp() {
        service = new StatService(orderMapper, snapshotService, costHistoryMapper,
                dishMapper, menuMapper, configService);
        // 默认：没有历史版本，所有菜回落当前价；菜单表为空；没有已结账日
        lenient().when(configService.getInt(anyString(), anyInt())).thenReturn(80);
        lenient().when(dishMapper.selectList(any())).thenReturn(List.of());
        lenient().when(costHistoryMapper.selectList(any())).thenReturn(List.of());
        lenient().when(menuMapper.selectList(any())).thenReturn(List.of());
        lenient().when(snapshotService.latestInRange(any(), any())).thenReturn(Map.of());
    }

    /* ==================== 指标卡 ==================== */

    @Test
    @DisplayName("优惠让利只算有效单：取消单的券已经退回，那笔让利没有真的发生")
    void discountCountsValidOrdersOnly() {
        Order used = paid(THU, 1200, List.of(item(1L, "饭", 1500, 1, List.of(dish(11L, 1)))));
        used.setDiscountAmount(300);
        Order noCoupon = paid(THU, 1500, List.of(item(1L, "饭", 1500, 1, List.of(dish(11L, 1)))));
        // 取消单：券按 4.4 退回，discount_amount 还留在订单上，但让利不该计入
        Order cancelled = order(THU, OrderStatus.CANCELLED, PayStatus.UNPAID, 1200,
                List.of(item(1L, "饭", 1500, 1, List.of(dish(11L, 1)))));
        cancelled.setDiscountAmount(300);
        when(orderMapper.selectList(any())).thenReturn(List.of(used, noCoupon, cancelled));

        StatService.StatOverview view = service.overview(THU, THU);

        assertThat(view.discountAmount()).isEqualTo(300);
        // 营业额是券后实收：1200 + 1500
        assertThat(view.revenue()).isEqualTo(2700);
    }


    @Test
    @DisplayName("空区间：四个数全 0 或「—」，不抛异常")
    void emptyRange() {
        when(orderMapper.selectList(any())).thenReturn(List.of());

        StatService.StatOverview view = service.overview(TUE, THU);

        assertThat(view.revenue()).isZero();
        assertThat(view.orderCount()).isZero();
        assertThat(view.avgOrderAmount()).isNull();
        assertThat(view.grossProfit()).isNull();
        assertThat(view.grossMargin()).isNull();
        assertThat(view.closedDays()).isZero();
    }

    @Test
    @DisplayName("17 单里 15 单收到钱：订单数 17、营业额 900、客单价 60（不是 52.9）")
    void averageUsesPaidOrderCount() {
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            orders.add(paid(THU, 6000, List.of(item(1L, "红烧肉饭", 6000, 1, List.of(dish(11L, 1))))));
        }
        for (int i = 0; i < 2; i++) {
            orders.add(order(THU, OrderStatus.ACCEPTED, PayStatus.UNPAID, 6000,
                    List.of(item(1L, "红烧肉饭", 6000, 1, List.of(dish(11L, 1))))));
        }
        when(orderMapper.selectList(any())).thenReturn(orders);

        StatService.StatOverview view = service.overview(THU, THU);

        assertThat(view.orderCount()).isEqualTo(17);
        assertThat(view.revenue()).isEqualTo(90000);
        assertThat(view.paidOrderCount()).isEqualTo(15);
        assertThat(view.avgOrderAmount()).isEqualTo(6000);
    }

    @Test
    @DisplayName("已结账日：营业额读快照，但订单数必须是实时的接单数，不能用快照的 order_count")
    void orderCountIsNeverTakenFromSnapshot() {
        // 快照记的是「当天提交 21 单、净已收 900 元」
        when(snapshotService.latestInRange(any(), any()))
                .thenReturn(Map.of(THU, snapshot(THU, 90000, 21)));
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            orders.add(paid(THU, 5000, List.of(item(1L, "饭", 5000, 1, List.of(dish(11L, 1))))));
        }
        when(orderMapper.selectList(any())).thenReturn(orders);

        StatService.StatOverview view = service.overview(THU, THU);

        assertThat(view.revenue()).isEqualTo(90000);
        // 21 是「提交单数」，17 才是「接单及之后」——混用会让客单价凭空变小
        assertThat(view.orderCount()).isEqualTo(17);
        assertThat(view.closedDays()).isEqualTo(1);
    }

    @Test
    @DisplayName("缺成本的单：分子分母都不进，毛利 240 元、毛利率 30.8%（不是 360 元 / 40%）")
    void missingCostExcludedFromBothSides() {
        when(dishMapper.selectList(any())).thenReturn(List.of(dishMaster(11L, 3520)));

        List<Order> orders = new ArrayList<>();
        // 15 单有成本：每单 52 元，单份成本 = 红烧肉 35.20 + 包装 0.80 = 36.00
        for (int i = 0; i < 15; i++) {
            orders.add(paid(THU, 5200, List.of(item(1L, "红烧肉饭", 5200, 1, List.of(dish(11L, 1))))));
        }
        // 2 单缺成本（这道菜没有成本）：每单 60 元
        for (int i = 0; i < 2; i++) {
            orders.add(paid(THU, 6000, List.of(item(2L, "青菜饭", 6000, 1, List.of(dish(12L, 1))))));
        }
        when(orderMapper.selectList(any())).thenReturn(orders);

        StatService.StatOverview view = service.overview(THU, THU);

        assertThat(view.revenue()).isEqualTo(90000);
        assertThat(view.costedRevenue()).isEqualTo(78000);
        assertThat(view.grossProfit()).isEqualTo(24000);
        // 24000 / 78000 = 30.77%
        assertThat(view.grossMargin()).isEqualTo(3077);
        assertThat(view.missingCostOrderCount()).isEqualTo(2);
        assertThat(view.costedOrderCount()).isEqualTo(15);
    }

    @Test
    @DisplayName("全额退款单：营业额 0、成本照算 → 毛利为负，保留不修正")
    void refundedOrderKeepsNegativeMargin() {
        when(dishMapper.selectList(any())).thenReturn(List.of(dishMaster(11L, 300)));

        Order refunded = order(THU, OrderStatus.COMPLETED, PayStatus.REFUNDED, 3600,
                List.of(item(1L, "红烧肉饭", 1200, 3, List.of(dish(11L, 1)))));
        refunded.setRefundAmount(3600);
        when(orderMapper.selectList(any())).thenReturn(List.of(refunded));

        StatService.StatOverview view = service.overview(THU, THU);

        assertThat(view.revenue()).isZero();
        assertThat(view.grossProfit()).isEqualTo(-1140);  // (300 + 80) × 3
        assertThat(view.grossMargin()).isNull();          // 分母 0 显示「—」
    }

    /* ==================== 趋势分桶 ==================== */

    @Test
    @DisplayName("按周：周二与周日落在同一桶，桶起点是周一")
    void weekStartsOnMonday() {
        when(orderMapper.selectList(any()))
                .thenReturn(List.of(paid(TUE, 1000, List.of()), paid(SUN, 2000, List.of())));

        List<StatService.TrendPoint> points = service.trend(TUE, SUN, "week");

        assertThat(points).hasSize(1);
        assertThat(points.get(0).bucketStart()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(points.get(0).label()).isEqualTo("11-30~12-06");
        assertThat(points.get(0).revenue()).isEqualTo(3000);
        assertThat(points.get(0).orderCount()).isEqualTo(2);
        assertThat(points.get(0).partial()).isTrue();  // 区间从周二开始，首周不完整
    }

    @Test
    @DisplayName("按周：跨周的订单进不同的桶，周一那单单独成桶")
    void weekSplitsAtMonday() {
        when(orderMapper.selectList(any()))
                .thenReturn(List.of(paid(SUN, 1000, List.of()), paid(NEXT_MON, 2000, List.of())));

        List<StatService.TrendPoint> points = service.trend(SUN, NEXT_MON, "week");

        assertThat(points).hasSize(2);
        assertThat(points.get(0).bucketStart()).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(points.get(1).bucketStart()).isEqualTo(NEXT_MON);
    }

    @Test
    @DisplayName("按月：同月多天合成一个点，标签是 yyyy-MM")
    void monthBuckets() {
        when(orderMapper.selectList(any()))
                .thenReturn(List.of(paid(TUE, 1000, List.of()), paid(SUN, 2000, List.of())));

        List<StatService.TrendPoint> points = service.trend(TUE, SUN, "month");

        assertThat(points).hasSize(1);
        assertThat(points.get(0).label()).isEqualTo("2026-12");
        assertThat(points.get(0).revenue()).isEqualTo(3000);
    }

    @Test
    @DisplayName("按周：整周没有供餐就跳过该点，不补 0")
    void emptyWeekSkipped() {
        // 12-01 与 12-15 之间隔了一整周（12-07 ~ 12-13），那周没有单也没有菜单
        when(orderMapper.selectList(any()))
                .thenReturn(List.of(paid(TUE, 1000, List.of()),
                        paid(LocalDate.of(2026, 12, 15), 2000, List.of())));

        List<StatService.TrendPoint> points = service.trend(TUE, LocalDate.of(2026, 12, 20), "week");

        assertThat(points).hasSize(2);
        assertThat(points).extracting(StatService.TrendPoint::bucketStart)
                .containsExactly(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 14));
    }

    @Test
    @DisplayName("按日：没有订单也没有菜单的日子不出现，不是 0")
    void daySkipsEmptyDates() {
        when(orderMapper.selectList(any()))
                .thenReturn(List.of(paid(TUE, 1000, List.of()), paid(THU, 2000, List.of())));

        List<StatService.TrendPoint> points = service.trend(TUE, THU, "day");

        assertThat(points).hasSize(2);
        assertThat(points).extracting(StatService.TrendPoint::label)
                .containsExactly("12-01", "12-03");
    }

    @Test
    @DisplayName("有发布菜单但没有订单的日子仍然出点（营收 0）：那天开了张，只是没人下单")
    void menuOnlyDateStillAppears() {
        DailyMenu menu = new DailyMenu();
        menu.setServeDate(WED);
        when(menuMapper.selectList(any())).thenReturn(List.of(menu));
        when(orderMapper.selectList(any())).thenReturn(List.of());

        List<StatService.TrendPoint> points = service.trend(TUE, THU, "day");

        assertThat(points).hasSize(1);
        assertThat(points.get(0).label()).isEqualTo("12-02");
        assertThat(points.get(0).revenue()).isZero();
    }

    @Test
    @DisplayName("首尾都切在周中间：两个点都标 partial")
    void bothEndsPartial() {
        when(orderMapper.selectList(any()))
                .thenReturn(List.of(paid(THU, 1000, List.of()),
                        paid(LocalDate.of(2026, 12, 16), 1000, List.of())));

        List<StatService.TrendPoint> points = service.trend(THU, LocalDate.of(2026, 12, 19), "week");

        assertThat(points).hasSize(2);
        assertThat(points).allMatch(StatService.TrendPoint::partial);
    }

    /* ==================== 排行 ==================== */

    @Test
    @DisplayName("同一盒饭改名后销量仍聚成一行，显示最近一笔订单的快照名")
    void renamedComboStaysOneRow() {
        when(dishMapper.selectList(any())).thenReturn(List.of(dishMaster(11L, 300)));
        when(orderMapper.selectList(any())).thenReturn(List.of(
                paid(TUE, 1000, List.of(item(1L, "红烧肉饭", 1000, 2, List.of(dish(11L, 1))))),
                paid(SUN, 1000, List.of(item(1L, "红烧肉盖饭", 1000, 3, List.of(dish(11L, 1)))))));

        List<StatService.ComboRankRow> rows = service.comboRank(TUE, SUN, null);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).name()).isEqualTo("红烧肉盖饭");
        assertThat(rows.get(0).qty()).isEqualTo(5);
    }

    @Test
    @DisplayName("销量并列时按名称升序：每次刷新顺序不能跳")
    void tieBreaksByName() {
        when(orderMapper.selectList(any())).thenReturn(List.of(
                paid(TUE, 1000, List.of(item(2L, "B 餐", 500, 2, List.of()))),
                paid(TUE, 1000, List.of(item(1L, "A 餐", 500, 2, List.of())))));

        List<StatService.ComboRankRow> rows = service.comboRank(TUE, TUE, null);

        assertThat(rows).extracting(StatService.ComboRankRow::name).containsExactly("A 餐", "B 餐");
    }

    @Test
    @DisplayName("取消单不进排行：没做的饭不算销量")
    void cancelledOrderNotRanked() {
        when(orderMapper.selectList(any())).thenReturn(List.of(
                order(TUE, OrderStatus.CANCELLED, PayStatus.UNPAID, 1000,
                        List.of(item(1L, "A 餐", 1000, 2, List.of())))));

        assertThat(service.comboRank(TUE, TUE, null)).isEmpty();
    }

    @Test
    @DisplayName("行毛利缺成本为 null，不把已知部分加起来")
    void comboRowMarginNullWhenCostMissing() {
        when(dishMapper.selectList(any())).thenReturn(List.of());
        when(orderMapper.selectList(any())).thenReturn(List.of(
                paid(TUE, 1500, List.of(item(1L, "A 餐", 1500, 1, List.of(dish(11L, 1)))))));

        List<StatService.ComboRankRow> rows = service.comboRank(TUE, TUE, null);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).cost()).isNull();
        assertThat(rows.get(0).grossProfit()).isNull();
        assertThat(rows.get(0).grossMargin()).isNull();
    }

    /* ==================== 区域 ==================== */

    @Test
    @DisplayName("区域按地址快照归集；自取与未记录各占一行，不并入任何区域")
    void regionSplitsPickupAndUnknown() {
        Order pickup = paid(TUE, 1000, List.of());
        pickup.setDeliveryType(OrderStatus.TYPE_PICKUP);

        Order noRegion = paid(TUE, 2000, List.of());
        noRegion.setRegionId(null);

        Order a = paid(TUE, 3000, List.of());
        a.setRegionSnapshot(new RegionSnapshot(7L, "A 区"));

        when(orderMapper.selectList(any())).thenReturn(List.of(pickup, noRegion, a));

        List<StatService.RegionRankRow> rows = service.regionRank(TUE, TUE);

        assertThat(rows).extracting(StatService.RegionRankRow::name)
                .containsExactlyInAnyOrder("自取", "未记录", "A 区");
        assertThat(rows).filteredOn(row -> "A 区".equals(row.name()))
                .singleElement()
                .satisfies(row -> assertThat(row.revenue()).isEqualTo(3000));
    }

    @Test
    @DisplayName("区域按订单快照而不是用户当前地址：改名后历史单仍显示当时的区名")
    void regionUsesSnapshotName() {
        Order order = paid(TUE, 1000, List.of());
        order.setRegionId(7L);
        order.setRegionSnapshot(new RegionSnapshot(7L, "老区名"));
        when(orderMapper.selectList(any())).thenReturn(List.of(order));

        assertThat(service.regionRank(TUE, TUE)).extracting(StatService.RegionRankRow::name)
                .containsExactly("老区名");
    }

    /* ==================== 守卫 ==================== */

    @Test
    @DisplayName("366 天直接拒绝，不静默截断")
    void rejectsRangeOver365Days() {
        LocalDate from = LocalDate.of(2025, 1, 1);
        LocalDate to = from.plusDays(365);

        assertThatThrownBy(() -> service.overview(from, to))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("365");
    }

    @Test
    @DisplayName("刚好 365 天仍然放行")
    void allowsExactly365Days() {
        LocalDate from = LocalDate.of(2025, 1, 1);
        when(orderMapper.selectList(any())).thenReturn(List.of());

        assertThat(service.overview(from, from.plusDays(364)).revenue()).isZero();
    }

    @Test
    @DisplayName("开始晚于结束：400")
    void rejectsReversedRange() {
        assertThatThrownBy(() -> service.overview(THU, TUE))
                .isInstanceOf(BizException.class);
    }

    @Test
    @DisplayName("granularity 非法：400，不回落成按日")
    void rejectsUnknownGranularity() {
        assertThatThrownBy(() -> service.trend(TUE, THU, "quarter"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("granularity");
    }

    @Test
    @DisplayName("granularity 传空按日")
    void emptyGranularityMeansDay() {
        when(orderMapper.selectList(any())).thenReturn(List.of(paid(TUE, 1000, List.of())));

        assertThat(service.trend(TUE, TUE, null)).hasSize(1);
    }

    /* ==================== 夹具 ==================== */

    private static Order paid(LocalDate date, int total, List<OrderItem> items) {
        return order(date, OrderStatus.COMPLETED, PayStatus.PAID, total, items);
    }

    private static Order order(LocalDate date, String status, String payStatus, int total,
                               List<OrderItem> items) {
        Order order = new Order();
        order.setServeDate(date);
        order.setOrderNo("NO-" + System.nanoTime());
        order.setDeliveryType(OrderStatus.TYPE_DELIVERY);
        order.setStatus(status);
        order.setPayStatus(payStatus);
        order.setTotalAmount(total);
        order.setItems(items);
        return order;
    }

    private static OrderItem item(Long comboId, String name, Integer price, Integer qty,
                                  List<ComboDish> dishes) {
        return new OrderItem(comboId, name, price, qty, dishes, List.of());
    }

    private static ComboDish dish(Long dishId, Integer qty) {
        return new ComboDish(dishId, "菜 " + dishId, qty);
    }

    private static Dish dishMaster(Long id, Integer costPrice) {
        Dish dish = new Dish();
        dish.setId(id);
        dish.setName("菜 " + id);
        dish.setCostPrice(costPrice);
        return dish;
    }

    private static FinanceDailySnapshot snapshot(LocalDate date, int netReceived, int orderCount) {
        FinanceDailySnapshot snapshot = new FinanceDailySnapshot();
        snapshot.setServeDate(date);
        snapshot.setVersion(1);
        snapshot.setCheckNetReceived(netReceived);
        snapshot.setOrderCount(orderCount);
        return snapshot;
    }
}
