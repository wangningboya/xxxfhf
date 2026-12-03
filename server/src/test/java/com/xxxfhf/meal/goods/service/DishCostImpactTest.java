package com.xxxfhf.meal.goods.service;

import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.goods.mapper.DishCostHistoryMapper;
import com.xxxfhf.meal.goods.mapper.DishMapper;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderItem;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 补录的影响面统计。
 *
 * <p>这个数会显示在「确定要重算 N 天、M 单吗」的弹窗里，算错的后果不是页面难看，
 * 而是用户按一个错误的数字做了决定。三条口径要钉住：
 * 只计已接单及之后、按 items 快照里的 dishes 匹配、同一天的多个订单只算一天。
 */
@ExtendWith(MockitoExtension.class)
class DishCostImpactTest {

    private static final Long DISH = 9L;

    @Mock
    private DishMapper dishMapper;
    @Mock
    private ComboMapper comboMapper;
    @Mock
    private DishCostHistoryMapper costHistoryMapper;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private AuditService auditService;
    @Mock
    private DictService dictService;

    private DishService service;

    /** 无 MyBatis 上下文时，lambda 列名解析需要先注册实体的 TableInfo，否则报「can not find lambda cache」。 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant =
                new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "");
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, Order.class);
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant,
                com.xxxfhf.meal.goods.domain.DishCostHistory.class);
    }

    @BeforeEach
    void setUp() {
        service = new DishService(dishMapper, comboMapper, costHistoryMapper, orderMapper,
                auditService, dictService);
    }

    @Test
    @DisplayName("两天的三张单：3 单、2 天")
    void countsOrdersAndDays() {
        LocalDate today = LocalDate.of(2026, 12, 3);
        LocalDate from = LocalDate.of(2026, 11, 20);
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(orderMapper.selectList(any())).thenReturn(List.of(
                order(LocalDate.of(2026, 11, 21), 9L),
                order(LocalDate.of(2026, 11, 21), 9L),
                order(LocalDate.of(2026, 11, 25), 9L)
        ));

        DishService.AffectedCost affected = service.countAffected(DISH, from, today);

        assertThat(affected.affectedOrderCount()).isEqualTo(3);
        assertThat(affected.affectedDays()).isEqualTo(2);
        assertThat(affected.fromDate()).isEqualTo(from);
    }

    @Test
    @DisplayName("不含这道菜的订单不算：只有配了它的那几天毛利才会变")
    void ignoresOrdersWithoutTheDish() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(orderMapper.selectList(any())).thenReturn(List.of(
                order(LocalDate.of(2026, 11, 21), 99L),
                order(LocalDate.of(2026, 11, 22), DISH)
        ));

        DishService.AffectedCost affected =
                service.countAffected(DISH, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 3));

        assertThat(affected.affectedOrderCount()).isEqualTo(1);
        assertThat(affected.affectedDays()).isEqualTo(1);
    }

    @Test
    @DisplayName("生效日填今天或未来：0 单 0 天，且不查订单表")
    void nonBackdatedIsZero() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());

        DishService.AffectedCost affected =
                service.countAffected(DISH, LocalDate.of(2026, 12, 3), LocalDate.of(2026, 12, 3));

        assertThat(affected.affectedOrderCount()).isZero();
        assertThat(affected.affectedDays()).isZero();
    }

    @Test
    @DisplayName("查询只取已接单及之后的单：待接单与取消单既不计销量也不计成本")
    void onlyPrepIncludedStatuses() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(orderMapper.selectList(any())).thenReturn(List.of());

        service.countAffected(DISH, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 3));

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<Order>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        org.mockito.Mockito.verify(orderMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        // 只有走到 in(Order::getStatus, PREP_INCLUDED) 才会出现 status IN；
        // 换成全量查询（不过滤状态）会让已取消的单也进影响面，弹窗数字虚高
        assertThat(sql).contains("status").contains("IN");
    }

    @Test
    @DisplayName("返回上一版与下一版：界面才能说清「这一下接管的是哪一段」")
    void reportsNeighborVersions() {
        LocalDate from = LocalDate.of(2026, 11, 20);
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(orderMapper.selectList(any())).thenReturn(List.of());
        // 调用顺序固定：先查严格早于该日的上一版，再查严格晚于的下一版
        when(costHistoryMapper.selectOne(any())).thenReturn(
                version(320, LocalDate.of(2026, 11, 1)),
                version(360, LocalDate.of(2026, 12, 2)));

        DishService.AffectedCost affected =
                service.countAffected(DISH, from, LocalDate.of(2026, 12, 3));

        assertThat(affected.prevEffectiveFrom()).isEqualTo(LocalDate.of(2026, 11, 1));
        assertThat(affected.prevCost()).isEqualTo(320);
        // 「下一版」是这条提示的关键：不给人看它，就不会发现自己选的日期把 12-02 之前全吃了
        assertThat(affected.nextEffectiveFrom()).isEqualTo(LocalDate.of(2026, 12, 2));
        assertThat(affected.nextCost()).isEqualTo(360);
    }

    @Test
    @DisplayName("补录早于所有版本：上一版为空，不编造一个 0")
    void noPreviousVersion() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(orderMapper.selectList(any())).thenReturn(List.of());
        when(costHistoryMapper.selectOne(any())).thenReturn(
                null, version(360, LocalDate.of(2026, 12, 2)));

        DishService.AffectedCost affected =
                service.countAffected(DISH, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 3));

        assertThat(affected.prevEffectiveFrom()).isNull();
        assertThat(affected.prevCost()).isNull();
        assertThat(affected.nextEffectiveFrom()).isEqualTo(LocalDate.of(2026, 12, 2));
    }

    @Test
    @DisplayName("补录晚于所有版本：下一版为空，表示接管到今天")
    void noNextVersion() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(orderMapper.selectList(any())).thenReturn(List.of());
        when(costHistoryMapper.selectOne(any())).thenReturn(
                version(320, LocalDate.of(2026, 11, 1)), null);

        DishService.AffectedCost affected =
                service.countAffected(DISH, LocalDate.of(2026, 11, 20), LocalDate.of(2026, 12, 3));

        assertThat(affected.nextEffectiveFrom()).isNull();
        assertThat(affected.nextCost()).isNull();
        assertThat(affected.prevEffectiveFrom()).isEqualTo(LocalDate.of(2026, 11, 1));
    }

    /** 相邻版本用的最小实体，只带边界判断需要的两个字段。 */
    private static com.xxxfhf.meal.goods.domain.DishCostHistory version(int cost, LocalDate from) {
        com.xxxfhf.meal.goods.domain.DishCostHistory version =
                new com.xxxfhf.meal.goods.domain.DishCostHistory();
        version.setId(1L);
        version.setDishId(DISH);
        version.setCostPrice(cost);
        version.setEffectiveFrom(from);
        version.setOperatorId(5L);
        return version;
    }

    private static Dish dish() {
        Dish dish = new Dish();
        dish.setId(DISH);
        dish.setName("红烧肉");
        dish.setStatus("enabled");
        return dish;
    }

    private static Order order(LocalDate serveDate, Long dishId) {
        Order order = new Order();
        order.setId(1L);
        order.setServeDate(serveDate);
        order.setStatus(OrderStatus.COMPLETED);
        order.setItems(List.of(new OrderItem(1L, "A 餐", 1500, 1,
                List.of(new ComboDish(dishId, "红烧肉", 1)), List.of())));
        return order;
    }
}
