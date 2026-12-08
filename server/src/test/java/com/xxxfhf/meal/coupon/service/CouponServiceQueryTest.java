package com.xxxfhf.meal.coupon.service;

import com.alibaba.excel.EasyExcel;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.ScopeType;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.mapper.CouponMapper;
import com.xxxfhf.meal.coupon.mapper.UserCouponMapper;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.user.domain.User;
import com.xxxfhf.meal.user.mapper.UserMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.io.ByteArrayInputStream;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 券的三个「只读」接口：核销明细、效果统计、Excel 导出（优惠券需求 3.5 / 6.3）。
 *
 * <p><b>为什么这三个要单开一个测试类</b>：它们算错了不会抛异常、也不会有人当场发现 ——
 * 商家的核销率一直偏 0.3%、导出的表比页面少一行，这类问题靠人眼是发现不了的，
 * 只能靠断言把口径钉住。
 *
 * <p>其中 {@code exportRecords} 有一条**真实缺陷回归**：{@code orderNos} 在
 * 「这批券一张都没用过」时是 {@code Map.of()}，而不可变 Map 的
 * {@code getOrDefault(null, "")} 直接抛 NPE。触发条件是券刚发下去、还没人下单时点「导出」，
 * 也就是商家第一次用这个功能的那一下。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CouponServiceQueryTest {

    private static final long COUPON_ID = 7L;
    private static final LocalDateTime RECEIVED = LocalDateTime.of(2026, 12, 8, 10, 0);

    @Mock
    private CouponMapper couponMapper;
    @Mock
    private UserCouponMapper userCouponMapper;
    @Mock
    private UserMapper userMapper;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private DictService dictService;
    @Mock
    private AuditService auditService;
    @Mock
    private MessageService messageService;

    private CouponService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        service = new CouponService(couponMapper, userCouponMapper, userMapper,
                orderMapper, dictService, auditService, messageService);
        lenient().when(couponMapper.selectById(COUPON_ID)).thenReturn(coupon());
    }

    /* ==================== 造数据 ==================== */

    private static Coupon coupon() {
        Coupon coupon = new Coupon();
        coupon.setId(COUPON_ID);
        coupon.setName("满 20 减 3");
        coupon.setDeductionMode(DeductionMode.AMOUNT);
        coupon.setDiscountAmount(300);
        coupon.setScopeType(ScopeType.ALL);
        return coupon;
    }

    private static UserCoupon item(long id, String status, Long usedOrderId, Long lockOrderId) {
        UserCoupon item = new UserCoupon();
        item.setId(id);
        item.setCouponId(COUPON_ID);
        item.setUserId(11L);
        item.setStatus(status);
        item.setReceivedAt(RECEIVED);
        item.setExpireAt(RECEIVED.plusDays(7));
        item.setUsedOrderId(usedOrderId);
        item.setLockOrderId(lockOrderId);
        item.setBatchNo("B1");
        item.setOperatorId(5L);
        item.setReleasedCount(0);
        return item;
    }

    private static User user() {
        User user = new User();
        user.setId(11L);
        user.setNickName("张三");
        user.setPhone("13800138000");
        return user;
    }

    private static Map<String, Object> count(String status, int cnt) {
        Map<String, Object> row = new HashMap<>();
        row.put("status", status);
        row.put("cnt", cnt);
        return row;
    }

    private void givenPage(UserCoupon... items) {
        Page<UserCoupon> page = new Page<>(1, 20);
        page.setRecords(List.of(items));
        page.setTotal(items.length);
        when(userCouponMapper.selectPage(any(), any())).thenReturn(page);
    }

    /* ==================== 效果统计 ==================== */

    @Test
    @DisplayName("统计：GROUP BY 里缺哪个状态就当 0 张，不是 null 也不是报错")
    void statsFillsMissingStatesWithZero() {
        when(userCouponMapper.countByStatus(COUPON_ID))
                .thenReturn(List.of(count(CouponState.UNUSED, 3)));
        when(userCouponMapper.sumUsedDiscount(COUPON_ID)).thenReturn(null);

        CouponService.CouponStats stats = service.stats(COUPON_ID);

        assertThat(stats.issued()).isEqualTo(3);
        assertThat(stats.unused()).isEqualTo(3);
        assertThat(stats.used()).isZero();
        assertThat(stats.locked()).isZero();
        assertThat(stats.expired()).isZero();
        assertThat(stats.revoked()).isZero();
        assertThat(stats.discountTotal()).isZero();
    }

    @Test
    @DisplayName("已发张数 = 全状态之和（含已撤回）：按 UNUSED+USED 算会让「发过多少」少一截")
    void statsIssuedIncludesRevoked() {
        when(userCouponMapper.countByStatus(COUPON_ID)).thenReturn(List.of(
                count(CouponState.UNUSED, 2),
                count(CouponState.USED, 3),
                count(CouponState.REVOKED, 1)));
        Map<String, Object> discount = new HashMap<>();
        discount.put("discountTotal", 4500);
        when(userCouponMapper.sumUsedDiscount(COUPON_ID)).thenReturn(discount);

        CouponService.CouponStats stats = service.stats(COUPON_ID);

        assertThat(stats.issued()).isEqualTo(6);
        assertThat(stats.revoked()).isEqualTo(1);
        // 让利额取 SUM(order.discount_amount)，不是「张数 × 面额」
        assertThat(stats.discountTotal()).isEqualTo(4500);
    }

    /* ==================== 核销明细 ==================== */

    @Test
    @DisplayName("明细：手机号掩码、经办人翻成姓名、未使用的券没有订单号")
    void recordsMasksPhoneAndResolvesOperator() {
        givenPage(item(1L, CouponState.UNUSED, null, null));
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(user()));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of(coupon()));
        when(auditService.operatorName(5L)).thenReturn("王老板");

        List<CouponService.RecordRow> rows = service.records(COUPON_ID, null, null, null, 1, 20)
                .list();

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).phone()).isEqualTo("138****8000");
        assertThat(rows.get(0).operatorName()).isEqualTo("王老板");
        assertThat(rows.get(0).orderNo()).isNull();
        // 一张都没用过时 orderNosOf 直接返回 Map.of()，不该白查一次订单表
        verify(orderMapper, never()).selectBatchIds(any());
    }

    @Test
    @DisplayName("明细：券模板被删了也要能列表，显示「（券已删除）」而不是空指针")
    void recordsTolerateDeletedCoupon() {
        givenPage(item(1L, CouponState.USED, 500L, null));
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(user()));
        when(couponMapper.selectBatchIds(any())).thenReturn(List.of());

        List<CouponService.RecordRow> rows = service.records(COUPON_ID, null, null, null, 1, 20)
                .list();

        assertThat(rows.get(0).couponName()).isEqualTo("（券已删除）");
    }

    @Test
    @DisplayName("明细：状态参数小写也能查到（入库是 UNUSED，前端传 unused 不该漏数据）")
    void recordsNormalizesStatusToUpperCase() {
        givenPage();
        when(userMapper.selectBatchIds(any())).thenReturn(List.of());

        service.records(COUPON_ID, "unused", LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 8),
                1, 20);

        ArgumentCaptor<Wrapper<UserCoupon>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(userCouponMapper).selectPage(any(), captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertThat(sql).contains("status");
        // 取参数表前必须先 getSqlSegment()（MP 懒填充）；小写入参要归一成库里的 UNUSED
        assertThat(((com.baomidou.mybatisplus.core.conditions.AbstractWrapper<?, ?, ?>) captor.getValue())
                .getParamNameValuePairs().values())
                .contains(CouponState.UNUSED);
    }

    /* ==================== 导出 ==================== */

    @Test
    @DisplayName("导出空列表：出一个只有骨架的文件，不抛异常")
    void exportEmptyListWorks() {
        when(userCouponMapper.selectList(any())).thenReturn(List.of());

        byte[] bytes = service.exportRecords(COUPON_ID, null, null, null);

        assertThat(bytes).isNotEmpty();
    }

    @Test
    @DisplayName("回归：券发下去还没人用过时导出，不能 NPE（Map.of().getOrDefault(null) 会炸）")
    void exportUnusedCouponDoesNotThrow() {
        when(userCouponMapper.selectList(any()))
                .thenReturn(List.of(item(1L, CouponState.UNUSED, null, null)));
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(user()));

        assertThatCode(() -> service.exportRecords(COUPON_ID, null, null, null))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("导出「使用中」的券：订单号取 lock_order_id，不能空着（商家要按单号对账）")
    void exportLockedCouponCarriesLockOrderNo() {
        when(userCouponMapper.selectList(any()))
                .thenReturn(List.of(item(1L, CouponState.LOCKED, null, 500L)));
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(user()));
        Order order = new Order();
        order.setId(500L);
        order.setOrderNo("20261208-000001");
        when(orderMapper.selectBatchIds(any())).thenReturn(List.of(order));

        List<Map<Integer, String>> rows = read(service.exportRecords(COUPON_ID, null, null, null));

        assertThat(rows).hasSize(1);
        // 第 8 列（下标 7）是「订单号」
        assertThat(rows.get(0).get(7)).isEqualTo("20261208-000001");
        // 手机号列必须是掩码：这张表常在店里传阅
        assertThat(rows.get(0).get(2)).isEqualTo("138****8000");
    }

    @Test
    @DisplayName("导出已使用的券：订单号取 used_order_id")
    void exportUsedCouponCarriesUsedOrderNo() {
        when(userCouponMapper.selectList(any()))
                .thenReturn(List.of(item(1L, CouponState.USED, 500L, null)));
        when(userMapper.selectBatchIds(any())).thenReturn(List.of(user()));
        Order order = new Order();
        order.setId(500L);
        order.setOrderNo("20261208-000002");
        when(orderMapper.selectBatchIds(any())).thenReturn(List.of(order));

        List<Map<Integer, String>> rows = read(service.exportRecords(COUPON_ID, null, null, null));

        assertThat(rows.get(0).get(7)).isEqualTo("20261208-000002");
        assertThat(rows.get(0).get(0)).isEqualTo("满 20 减 3");
        assertThat(rows.get(0).get(1)).isEqualTo("张三");
    }

    /** 把导出的字节读回成「行 → 列」；表头占一行，数据从第二行起 */
    private static List<Map<Integer, String>> read(byte[] bytes) {
        return EasyExcel.read(new ByteArrayInputStream(bytes)).sheet().headRowNumber(1).doReadSync();
    }
}
