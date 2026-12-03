package com.xxxfhf.meal.goods.service;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.domain.DishCostHistory;
import com.xxxfhf.meal.goods.mapper.ComboMapper;
import com.xxxfhf.meal.goods.mapper.DishCostHistoryMapper;
import com.xxxfhf.meal.goods.mapper.DishMapper;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 菜品成本录入的口径。
 *
 * <p>两条线要钉住：{@code null}（未录入）与 {@code 0}（真的不要钱）是两件事；
 * 以及「清空成本」必须真的写进库 —— MyBatis-Plus 默认会把 null 字段从 UPDATE 里剔除。
 */
@ExtendWith(MockitoExtension.class)
class DishServiceCostTest {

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

    @BeforeEach
    void setUp() {
        service = new DishService(dishMapper, comboMapper, costHistoryMapper, orderMapper,
                auditService, dictService);
    }

    @Test
    @DisplayName("新增时带上成本，原样落库（单位分）")
    void createsWithCost() {
        Dish saved = service.save(new DishService.DishCommand(null, "红烧肉", null, 1, 350));

        assertThat(saved.getCostPrice()).isEqualTo(350);
        assertThat(captureInsert().getCostPrice()).isEqualTo(350);
    }

    @Test
    @DisplayName("不填成本就存 null，不是 0：0 会被算成零成本，毛利率直接 100%")
    void createsWithoutCostAsNull() {
        Dish saved = service.save(new DishService.DishCommand(null, "红烧肉", null, 1, null));

        assertThat(saved.getCostPrice()).isNull();
        assertThat(captureInsert().getCostPrice()).isNull();
    }

    @Test
    @DisplayName("成本可以清空：编辑时传 null 覆盖掉原来的 350")
    void clearsCostOnEdit() {
        when(dishMapper.selectById(1L)).thenReturn(existing(350));
        // 第一次：判断「有没有变化」（今天生效的是 350）；第二次：写完 null 版本后重算投影
        when(costHistoryMapper.selectOne(any())).thenReturn(version(350)).thenReturn(null);

        Dish saved = service.save(new DishService.DishCommand(1L, "红烧肉", null, null, null));

        assertThat(saved.getCostPrice()).isNull();
        assertThat(captureUpdate().getCostPrice()).isNull();
        assertThat(captureVersion().getCostPrice()).isNull();
    }

    @Test
    @DisplayName("0 是合法成本：自制、赠品这类真的不花钱")
    void zeroIsAccepted() {
        Dish saved = service.save(new DishService.DishCommand(null, "自制咸菜", null, 1, 0));

        assertThat(saved.getCostPrice()).isZero();
    }

    @Test
    @DisplayName("负数拒掉：负成本会让毛利高过售价，比缺数据更容易误导")
    void rejectsNegative() {
        assertThatThrownBy(() -> service.save(
                new DishService.DishCommand(null, "红烧肉", null, 1, -1)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("成本不能为负数");
    }

    @Test
    @DisplayName("超过 999.99 元拒掉：防手滑把 8 元填成 800 元")
    void rejectsTooLarge() {
        assertThatThrownBy(() -> service.save(
                new DishService.DishCommand(null, "红烧肉", null, 1, 100000)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("最多 999.99 元");
    }

    @Test
    @DisplayName("成本列的更新策略必须是 ALWAYS，否则清空后再查还是旧值")
    void costColumnAlwaysWritesNull() throws NoSuchFieldException {
        TableField field = Dish.class.getDeclaredField("costPrice").getAnnotation(TableField.class);

        assertThat(field).isNotNull();
        assertThat(field.updateStrategy()).isEqualTo(FieldStrategy.ALWAYS);
    }

    /* ==================== 成本版本（D 方案） ==================== */

    @Test
    @DisplayName("日常改价：写一行生效日 = 今天的版本，投影跟着变")
    void writesTodayVersionOnDailyChange() {
        LocalDate today = LocalDate.now();
        when(dishMapper.selectById(1L)).thenReturn(existing(350));
        when(costHistoryMapper.selectOne(any()))
                .thenReturn(version(350))
                .thenReturn(version(360));

        Dish saved = service.save(new DishService.DishCommand(1L, "红烧肉", null, null, 360));

        DishCostHistory written = captureVersion();
        assertThat(written.getDishId()).isEqualTo(1L);
        assertThat(written.getEffectiveFrom()).isEqualTo(today);
        assertThat(written.getCostPrice()).isEqualTo(360);
        assertThat(written.getReason()).isNull();
        assertThat(saved.getCostPrice()).isEqualTo(360);
    }

    @Test
    @DisplayName("补录历史：生效日按填的算，投影不回退（今天仍是 350）")
    void backdateKeepsProjection() {
        LocalDate back = LocalDate.now().minusDays(13);
        when(dishMapper.selectById(1L)).thenReturn(existing(350));
        when(costHistoryMapper.selectOne(any()))
                .thenReturn(version(350))
                .thenReturn(version(350));

        Dish saved = service.save(new DishService.DishCommand(
                1L, "红烧肉", null, null, 320, back, "补录当时采购价"));

        DishCostHistory written = captureVersion();
        assertThat(written.getEffectiveFrom()).isEqualTo(back);
        assertThat(written.getCostPrice()).isEqualTo(320);
        assertThat(written.getReason()).isEqualTo("补录当时采购价");
        // 今天真正生效的还是后面那版 350，不能被历史补录带偏
        assertThat(saved.getCostPrice()).isEqualTo(350);
    }

    @Test
    @DisplayName("补录成为最新一版时，投影跟着变")
    void backdateBecomesProjectionWhenLatest() {
        LocalDate back = LocalDate.now().minusDays(13);
        when(dishMapper.selectById(1L)).thenReturn(existing(350));
        when(costHistoryMapper.selectOne(any()))
                .thenReturn(null)
                .thenReturn(version(320));

        Dish saved = service.save(new DishService.DishCommand(
                1L, "红烧肉", null, null, 320, back, "首次补录"));

        assertThat(saved.getCostPrice()).isEqualTo(320);
    }

    @Test
    @DisplayName("补录没写原因：400，不留痕也不改数据")
    void backdateWithoutReasonRejected() {
        assertThatThrownBy(() -> service.save(new DishService.DishCommand(
                1L, "红烧肉", null, null, 320, LocalDate.now().minusDays(1), null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须填写原因");

        verify(costHistoryMapper, never()).insert(any(DishCostHistory.class));
        verify(dishMapper, never()).updateById(any(Dish.class));
    }

    @Test
    @DisplayName("生效日晚于今天：400，不制造「今天录、下周生效」的空白")
    void futureEffectiveDateRejected() {
        assertThatThrownBy(() -> service.save(new DishService.DishCommand(
                1L, "红烧肉", null, null, 320, LocalDate.now().plusDays(1), "明天")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能晚于今天");
    }

    @Test
    @DisplayName("只改名称、成本没变：不写版本，成本一点不动")
    void skipsVersionWhenCostUnchanged() {
        when(dishMapper.selectById(1L)).thenReturn(existing(350));
        when(costHistoryMapper.selectOne(any()))
                .thenReturn(version(350))
                .thenReturn(version(350));

        service.save(new DishService.DishCommand(1L, "红烧肉（大）", null, null, 350));

        verify(costHistoryMapper, never()).insert(any(DishCostHistory.class));
        assertThat(captureUpdate().getCostPrice()).isEqualTo(350);
    }

    @Test
    @DisplayName("补录即使值相同也留一行：显式知情动作值得留痕")
    void backdateAlwaysLeavesTrace() {
        LocalDate back = LocalDate.now().minusDays(5);
        when(dishMapper.selectById(1L)).thenReturn(existing(350));
        when(costHistoryMapper.selectOne(any()))
                .thenReturn(version(350))
                .thenReturn(version(350));

        service.save(new DishService.DishCommand(
                1L, "红烧肉", null, null, 350, back, "确认那段时间就是这个价"));

        assertThat(captureVersion().getEffectiveFrom()).isEqualTo(back);
    }

    private DishCostHistory captureVersion() {
        ArgumentCaptor<DishCostHistory> captor = ArgumentCaptor.forClass(DishCostHistory.class);
        verify(costHistoryMapper).insert(captor.capture());
        return captor.getValue();
    }

    private static DishCostHistory version(Integer cost) {
        DishCostHistory version = new DishCostHistory();
        version.setId(1L);
        version.setDishId(1L);
        version.setCostPrice(cost);
        version.setEffectiveFrom(LocalDate.now().minusDays(1));
        return version;
    }

    private Dish captureInsert() {
        ArgumentCaptor<Dish> captor = ArgumentCaptor.forClass(Dish.class);
        verify(dishMapper).insert(captor.capture());
        return captor.getValue();
    }

    private Dish captureUpdate() {
        ArgumentCaptor<Dish> captor = ArgumentCaptor.forClass(Dish.class);
        verify(dishMapper).updateById(captor.capture());
        return captor.getValue();
    }

    private static Dish existing(Integer cost) {
        Dish dish = new Dish();
        dish.setId(1L);
        dish.setName("红烧肉");
        dish.setStatus("enabled");
        dish.setSort(1);
        dish.setCostPrice(cost);
        return dish;
    }
}
