package com.xxxfhf.meal.goods.service;

import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.domain.DishCostHistory;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.goods.mapper.DishCostHistoryMapper;
import com.xxxfhf.meal.goods.mapper.DishMapper;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 成本版本列表（集中版 8.7）。
 *
 * <p>这个面板存在的唯一理由：D 方案要求人「设计生效日」，而看不见已有版本就没法设计。
 * 因此钉住的不是"能查出数据"，而是四条会让人读错历史的规则：
 * 排序与取价同源、当前标记不是第一行、截断要显式告知、未录成本不能被渲染成 0。
 */
@ExtendWith(MockitoExtension.class)
class DishCostHistoryTest {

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

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant =
                new MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "");
        com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(assistant, DishCostHistory.class);
    }

    @BeforeEach
    void setUp() {
        service = new DishService(dishMapper, comboMapper, costHistoryMapper, orderMapper,
                auditService, dictService);
    }

    @Test
    @DisplayName("排序必须与取价同源：effective_from DESC, id DESC")
    void orderMatchesPriceLookup() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(costHistoryMapper.selectList(any())).thenReturn(List.of());

        service.costHistory(DISH);

        ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<DishCostHistory>> captor =
                ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        org.mockito.Mockito.verify(costHistoryMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        // 面板第一行与「实际生效那版」必须是同一个判定。只按 effective_from 排而不带 id，
        // 同日两版（纠错场景）的顺序就不确定，用户会看着旧值以为那才是当前价
        assertThat(sql).containsIgnoringCase("ORDER BY");
        assertThat(sql).containsIgnoringCase("effective_from DESC");
        assertThat(sql).containsIgnoringCase("id DESC");
    }

    @Test
    @DisplayName("「当前」标在 <= 今天 的首条，不是第一行")
    void currentIsFirstNotAfterToday() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        // 第一行是今天之后的日期（正常不会存在，但规则必须按「<= 今天」判，不能取巧写第一行）
        List<DishCostHistory> versions = new ArrayList<>(List.of(
                version(3L, 400, LocalDate.now().plusDays(2), 0L, null),
                version(2L, 360, LocalDate.now(), 5L, "调价"),
                version(1L, 320, LocalDate.now().minusDays(30), 5L, null)
        ));
        when(costHistoryMapper.selectList(any())).thenReturn(versions);
        when(auditService.operatorName(0L)).thenReturn("系统");
        when(auditService.operatorName(5L)).thenReturn("张三");

        DishService.DishCostHistoryView view = service.costHistory(DISH);

        assertThat(view.rows()).hasSize(3);
        assertThat(view.rows().get(0).current()).isFalse();
        assertThat(view.rows().get(1).current()).isTrue();
        assertThat(view.rows().get(2).current()).isFalse();
        // 同一份列表里只能有一个「当前」，两个都标会让用户不知道该信哪个价
        assertThat(view.rows().stream().filter(DishService.DishCostHistoryView.Row::current).count())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("超过 50 版：置 truncated 且只回 50 条")
    void truncatesAtFifty() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        List<DishCostHistory> versions = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            versions.add(version((long) i, 300 + i, LocalDate.now().minusDays(i), 0L, null));
        }
        when(costHistoryMapper.selectList(any())).thenReturn(versions);

        DishService.DishCostHistoryView view = service.costHistory(DISH);

        assertThat(view.rows()).hasSize(50);
        // 静默截断会让用户以为这就是全部版本，进而误判接管区间
        assertThat(view.truncated()).isTrue();
    }

    @Test
    @DisplayName("未录成本原样返回 null，不转成 0")
    void nullCostStaysNull() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(costHistoryMapper.selectList(any())).thenReturn(
                List.of(version(1L, null, LocalDate.now().minusDays(3), 0L, "清空成本")));

        DishService.DishCostHistoryView view = service.costHistory(DISH);

        // 转成 0 会被渲染成「¥0.00」，读作「这道菜免费」，而实际是「还没录」
        assertThat(view.rows().get(0).costPrice()).isNull();
        assertThat(view.rows().get(0).reason()).isEqualTo("清空成本");
    }

    @Test
    @DisplayName("操作人经用户表取名；系统写入显示「系统」")
    void operatorNameResolved() {
        when(dishMapper.selectById(DISH)).thenReturn(dish());
        when(costHistoryMapper.selectList(any())).thenReturn(List.of(
                version(2L, 360, LocalDate.now(), 0L, null),
                version(1L, 320, LocalDate.now().minusDays(9), 7L, null)
        ));
        when(auditService.operatorName(0L)).thenReturn("系统");
        when(auditService.operatorName(7L)).thenReturn("李四");

        DishService.DishCostHistoryView view = service.costHistory(DISH);

        assertThat(view.rows().get(0).operatorName()).isEqualTo("系统");
        assertThat(view.rows().get(1).operatorName()).isEqualTo("李四");
        assertThat(view.dishName()).isEqualTo("红烧肉");
    }

    @Test
    @DisplayName("菜品不存在：404，不返回空列表冒充「从没改过价」")
    void missingDishIsNotFound() {
        when(dishMapper.selectById(DISH)).thenReturn(null);

        assertThatThrownBy(() -> service.costHistory(DISH))
                .isInstanceOf(BizException.class);
    }

    private static Dish dish() {
        Dish dish = new Dish();
        dish.setId(DISH);
        dish.setName("红烧肉");
        dish.setCostPrice(360);
        dish.setStatus("enabled");
        return dish;
    }

    private static DishCostHistory version(Long id, Integer cost, LocalDate effectiveFrom,
                                           Long operatorId, String reason) {
        DishCostHistory version = new DishCostHistory();
        version.setId(id);
        version.setDishId(DISH);
        version.setCostPrice(cost);
        version.setEffectiveFrom(effectiveFrom);
        version.setOperatorId(operatorId);
        version.setReason(reason);
        version.setCreatedAt(LocalDateTime.of(2026, 11, 1, 9, 12));
        return version;
    }
}
