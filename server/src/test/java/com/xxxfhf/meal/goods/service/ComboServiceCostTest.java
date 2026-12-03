package com.xxxfhf.meal.goods.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.config.ConfigKey;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.goods.domain.Combo;
import com.xxxfhf.meal.goods.domain.ComboDish;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.goods.mapper.DishMapper;
import com.xxxfhf.meal.goods.mapper.SpecGroupMapper;
import com.xxxfhf.meal.order.domain.OrderUsageQuery;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 盒饭成本与毛利的计算口径。
 *
 * <p>这里守的核心不是「加法对不对」，而是**缺成本时绝不按 0 算**：
 * 把没录成本的菜当 0，算出来的毛利率会漂亮到 100%，而商家正是拿这个数决定要不要涨价。
 */
@ExtendWith(MockitoExtension.class)
class ComboServiceCostTest {

    @Mock
    private ComboMapper comboMapper;
    @Mock
    private DishMapper dishMapper;
    @Mock
    private SpecGroupMapper specGroupMapper;
    @Mock
    private OrderUsageQuery orderUsageQuery;
    @Mock
    private AuditService auditService;
    @Mock
    private DictService dictService;
    @Mock
    private ConfigService configService;

    private ComboService service;

    @BeforeAll
    static void initLambdaCache() {
        // listForAdmin 走 LambdaQueryWrapper，没注册表信息会抛「can not find lambda cache」
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), Combo.class);
    }

    @BeforeEach
    void setUp() {
        service = new ComboService(comboMapper, dishMapper, specGroupMapper, orderUsageQuery,
                auditService, dictService, configService);
    }

    @Test
    @DisplayName("成本 = Σ(单份成本 × 份数) + 每份包装成本")
    void sumsDishCostTimesQtyPlusPackage() {
        when(comboMapper.selectById(1L)).thenReturn(combo(1500, dish(101L, "红烧肉", 1), dish(102L, "例汤", 2)));
        when(configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT)).thenReturn(80);
        when(dishMapper.selectBatchIds(any())).thenReturn(List.of(dishRow(101L, 300), dishRow(102L, 200)));

        ComboService.ComboCost cost = service.detailForAdmin(1L).cost();

        // 300×1 + 200×2 + 80 = 780，毛利 720，毛利率 48%
        assertThat(cost.cost()).isEqualTo(780);
        assertThat(cost.grossProfit()).isEqualTo(720);
        assertThat(cost.grossMargin()).isEqualTo(4800);
        assertThat(cost.missingDishNames()).isEmpty();
    }

    @Test
    @DisplayName("一道菜没录成本：整份成本为 null，并点名是哪道菜")
    void missingDishCostMakesWholeComboUnknown() {
        when(comboMapper.selectById(1L)).thenReturn(combo(1500, dish(101L, "红烧肉", 1), dish(102L, "绿色蔬菜", 1)));
        when(configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT)).thenReturn(80);
        when(dishMapper.selectBatchIds(any())).thenReturn(List.of(dishRow(101L, 300)));

        ComboService.ComboCost cost = service.detailForAdmin(1L).cost();

        assertThat(cost.cost()).isNull();
        assertThat(cost.grossProfit()).isNull();
        assertThat(cost.grossMargin()).isNull();
        assertThat(cost.missingDishNames()).containsExactly("绿色蔬菜");
    }

    @Test
    @DisplayName("菜品被删（查不到）：用盒饭里的名字快照点名，不静默当 0")
    void deletedDishIsReportedBySnapshotName() {
        when(comboMapper.selectById(1L)).thenReturn(combo(1500, dish(999L, "已下架的卤味", 1)));
        when(configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT)).thenReturn(80);
        when(dishMapper.selectBatchIds(any())).thenReturn(List.of());

        ComboService.ComboCost cost = service.detailForAdmin(1L).cost();

        assertThat(cost.cost()).isNull();
        assertThat(cost.missingDishNames()).containsExactly("已下架的卤味");
    }

    @Test
    @DisplayName("没配菜品：成本为 null 且缺失名单为空——这是「没有依据」，不是「缺某道菜」")
    void emptyDishesHasNoCostAndNoMissingNames() {
        when(comboMapper.selectById(1L)).thenReturn(combo(1500));

        ComboService.ComboCost cost = service.detailForAdmin(1L).cost();

        assertThat(cost.cost()).isNull();
        assertThat(cost.missingDishNames()).isEmpty();
        verifyNoInteractions(dishMapper);
    }

    @Test
    @DisplayName("成本为 0 是合法值：真的不要钱的菜，毛利就等于售价")
    void zeroCostIsAllowed() {
        when(comboMapper.selectById(1L)).thenReturn(combo(1000, dish(101L, "自制咸菜", 1)));
        when(configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT)).thenReturn(0);
        when(dishMapper.selectBatchIds(any())).thenReturn(List.of(dishRow(101L, 0)));

        ComboService.ComboCost cost = service.detailForAdmin(1L).cost();

        assertThat(cost.cost()).isZero();
        assertThat(cost.grossProfit()).isEqualTo(1000);
        assertThat(cost.grossMargin()).isEqualTo(10000);
    }

    @Test
    @DisplayName("卖一份亏一份：毛利与毛利率都是负数，不夹到 0")
    void lossIsReportedAsNegative() {
        when(comboMapper.selectById(1L)).thenReturn(combo(1000, dish(101L, "红烧虾", 2)));
        when(configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT)).thenReturn(80);
        when(dishMapper.selectBatchIds(any())).thenReturn(List.of(dishRow(101L, 600)));

        ComboService.ComboCost cost = service.detailForAdmin(1L).cost();

        assertThat(cost.cost()).isEqualTo(1280);
        assertThat(cost.grossProfit()).isEqualTo(-280);
        assertThat(cost.grossMargin()).isEqualTo(-2800);
    }

    @Test
    @DisplayName("售价为 0 时毛利率无意义，给 null 而不是 0：0% 会被当成「一分不赚」")
    void zeroPriceHasNoMargin() {
        when(comboMapper.selectById(1L)).thenReturn(combo(0, dish(101L, "红烧肉", 1)));
        when(configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT)).thenReturn(80);
        when(dishMapper.selectBatchIds(any())).thenReturn(List.of(dishRow(101L, 300)));

        ComboService.ComboCost cost = service.detailForAdmin(1L).cost();

        assertThat(cost.cost()).isEqualTo(380);
        assertThat(cost.grossMargin()).isNull();
    }

    @Test
    @DisplayName("列表只查一次菜品表：N 个盒饭不能变成 N 次查询")
    void batchLookupRunsOnce() {
        when(comboMapper.selectList(any(Wrapper.class))).thenReturn(List.of(
                combo(1500, dish(101L, "红烧肉", 1)),
                combo(1300, dish(101L, "红烧肉", 1), dish(102L, "例汤", 1))));
        when(configService.getInt(ConfigKey.PACKAGE_COST, ConfigKey.PACKAGE_COST_DEFAULT)).thenReturn(80);
        when(dishMapper.selectBatchIds(any())).thenReturn(List.of(dishRow(101L, 300), dishRow(102L, 200)));

        List<ComboService.ComboAdminView> rows = service.listForAdmin(null, null, null);

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).cost().cost()).isEqualTo(380);
        assertThat(rows.get(1).cost().cost()).isEqualTo(580);
        verify(dishMapper, times(1)).selectBatchIds(any());
    }

    @Test
    @DisplayName("成本字段不许挂到 Combo 实体上：那个实体也走用户端接口")
    void costFieldsStayOutOfTheSharedEntity() {
        List<String> fields = Arrays.stream(Combo.class.getDeclaredFields())
                .map(Field::getName)
                .collect(Collectors.toList());

        assertThat(fields).doesNotContain("cost", "costPrice", "grossProfit", "grossMargin");
    }

    /* ---------------- 夹具 ---------------- */

    private static Combo combo(int price, ComboDish... dishes) {
        Combo combo = new Combo();
        combo.setId(1L);
        combo.setName("A 餐");
        combo.setPrice(price);
        combo.setDishes(List.of(dishes));
        return combo;
    }

    private static ComboDish dish(Long dishId, String name, int qty) {
        return new ComboDish(dishId, name, qty);
    }

    /** 库存里的菜品行，只用到 id 与成本 */
    private static Dish dishRow(Long id, Integer costPrice) {
        Dish dish = new Dish();
        dish.setId(id);
        dish.setCostPrice(costPrice);
        return dish;
    }
}
