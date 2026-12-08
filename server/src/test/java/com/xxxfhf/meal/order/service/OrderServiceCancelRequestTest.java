package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.Update;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.handlers.Jackson3TypeHandler;
import com.xxxfhf.meal.address.service.AddressService;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.auth.AccessGuard;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.menu.mapper.DailyMenuMapper;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.CancelRequest;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.print.service.QrCodeService;
import com.xxxfhf.meal.user.mapper.UserMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.type.TypeHandler;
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
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户「申请取消」写库（v3.89 修复回归）。
 *
 * <p><b>这一组守的是一个真实事故</b>：截单后已接单的单，用户点「申请取消」直接 500 ——
 * {@code Wrappers.lambdaUpdate().set(Order::getCancelRequest, request)} 不带 typeHandler，
 * MySQL 驱动拿 {@code CancelRequest}（record，未实现 Serializable）去序列化，
 * 抛 {@code NotSerializableException}。实体字段上的 {@code @TableField(typeHandler=...)}
 * 只管 insert / update(entity)，管不到 wrapper 的 set。
 *
 * <p>所以断言落在**生成的 SET 段带没带 typeHandler** 上：纯单测跑不了 JDBC，
 * 而 `set` 少一个参数在编译期完全合法，只有 SQL 片段能把它钉住。
 */
@ExtendWith(MockitoExtension.class)
class OrderServiceCancelRequestTest {

    private static final long USER_ID = 2L;
    private static final long ORDER_ID = 1L;
    private static final LocalDate SERVE_DATE = LocalDate.of(2026, 11, 29);
    private static final String REASON = "临时加班，来不及取";
    private static final LocalDateTime APPLIED_AT = LocalDateTime.of(2026, 11, 29, 17, 30);

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private DailyMenuMapper menuMapper;
    @Mock
    private AddressService addressService;
    @Mock
    private UserMapper userMapper;
    @Mock
    private ServeDateClock clock;
    @Mock
    private ConfigService configService;
    @Mock
    private OrderNumberService numberService;
    @Mock
    private AccessGuard accessGuard;
    @Mock
    private NotifyService notifyService;
    @Mock
    private DictService dictService;
    @Mock
    private OrderStatusLogService statusLogService;
    @Mock
    private ContentSecurityService contentSecurity;
    @Mock
    private QrCodeService qrCodeService;
    @Mock
    private FinanceSnapshotService snapshotService;
    @Mock
    private AuditService auditService;

    private OrderService service;
    private Order order;

    /** 提成字段才能 verify：用户自行取消是六个券结算入口之一（见技术文档 4.20.10） */
    private final com.xxxfhf.meal.coupon.service.CouponSettleService couponSettleService =
            org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponSettleService.class);

    /** 纯单元测试没有 MyBatis 上下文，lambda 列名需要先有实体列缓存 */
    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
    }

    @BeforeEach
    void setUp() {
        service = new OrderService(orderMapper, menuMapper, addressService, userMapper, clock,
                configService, numberService, accessGuard, notifyService, dictService,
                statusLogService, contentSecurity, qrCodeService, snapshotService, auditService,
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponService.class),
                couponSettleService,
                comboMapperStub());

        order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo("20261129-000001");
        order.setUserId(USER_ID);
        order.setServeDate(SERVE_DATE);
        order.setDeliveryType("pickup");
        order.setStatus(OrderStatus.ACCEPTED);
        order.setPayStatus(PayStatus.UNPAID);
        order.setCancelRequested(false);
        order.setTotalAmount(1800);

        // 用户查自己的单：两次 require（校验 + 返回前重读）都返回同一对象
        lenient().when(orderMapper.selectById(ORDER_ID)).thenReturn(order);
        // 内容安全接口默认放行，只有专门的用例才让它拦（默认 mock 返回 false 会当成违规）
        lenient().when(contentSecurity.pass(any(), any(), any())).thenReturn(true);
    }

    @Test
    @DisplayName("截单后申请取消：cancel_request 的 SET 段必须带 JSON typeHandler")
    void applyAfterCutoffCarriesTypeHandler() {
        when(clock.isCutoff(SERVE_DATE)).thenReturn(true);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.cancel(USER_ID, ORDER_ID, REASON);

        Update<?, ?> wrapper = singleUpdate();
        assertThat(wrapper.getSqlSet())
                .as("wrapper 写 JSON 列少了 typeHandler，CancellationRequest 就会被当 Serializable 序列化")
                .contains("cancel_request=#{")
                .contains(Order.JSON_TYPE_HANDLER);
        // 参数是 CancelRequest 本身；若哪天有人「顺手」先转成字符串，这里会红
        assertThat(paramValues(wrapper))
                .anyMatch(v -> v instanceof CancelRequest c && REASON.equals(c.reason()));
        // 申请记录与通知不能丢：没有这两条，商家根本不知道有人在等
        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.EVENT_CANCEL_APPLY),
                isNull(), isNull(), eq(REASON), any(LocalDateTime.class));
        verify(notifyService).cancelRequested(any(Order.class));
    }

    @Test
    @DisplayName("已提交过申请：409，不会重复写库")
    void duplicateApplyIsRejected() {
        order.setCancelRequested(true);
        lenient().when(clock.isCutoff(SERVE_DATE)).thenReturn(true);
        lenient().when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertThatThrownBy(() -> service.cancel(USER_ID, ORDER_ID, REASON))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已提交取消申请");

        verify(orderMapper, never()).update(any(), any());
    }

    @Test
    @DisplayName("截单前已接单：直接取消，不写 cancel_request（那条留给申请）")
    void beforeCutoffCancelsDirectlyWithoutJson() {
        lenient().when(clock.isCutoff(SERVE_DATE)).thenReturn(false);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.cancel(USER_ID, ORDER_ID, REASON);

        // 两条 update：取消状态 + 抢释放份数；只有状态那条属于本用例
        ArgumentCaptor<Wrapper<Order>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper, atLeastOnce()).update(isNull(), captor.capture());
        List<String> sets = captor.getAllValues().stream()
                .map(w -> updateOf(w).getSqlSet())
                .toList();
        assertThat(sets)
                .anySatisfy(sql -> assertThat(sql).contains("status=#{"))
                .allSatisfy(sql -> assertThat(sql).doesNotContain("cancel_request=#{"));
        // 直接取消走的是状态流转动作码，不是申请
        verify(statusLogService, never()).record(eq(ORDER_ID), eq(OrderLogActions.EVENT_CANCEL_APPLY),
                any(), any(), any(), any(LocalDateTime.class));
        // 取消 = 这单没了，券必须退回（顺延被锁时长 / 固定期已过节置过期）
        verify(couponSettleService).settleOnTerminal(any());
    }

    @Test
    @DisplayName("这段 mapping 能被 MyBatis 真解析，并落成 JSON 文本（证明不会走到 Java 序列化那条路）")
    void mappingResolvesIntoJsonStringWrite() throws Exception {
        MybatisConfiguration configuration = new MybatisConfiguration();
        SqlSource sqlSource = new XMLLanguageDriver().createSqlSource(configuration,
                "UPDATE `order` SET cancel_request=#{v," + Order.JSON_TYPE_HANDLER + "}", Object.class);
        CancelRequest request = new CancelRequest(REASON, APPLIED_AT, null, null, null, null);

        BoundSql boundSql = sqlSource.getBoundSql(Map.of("v", request));
        // TypeHandler 的泛型是占位类型，这里只关心它把值写成什么，统一按 Object 处理
        @SuppressWarnings("unchecked")
        TypeHandler<Object> handler = (TypeHandler<Object>) boundSql.getParameterMappings().get(0).getTypeHandler();
        assertThat(handler).isInstanceOf(Jackson3TypeHandler.class);

        // 关键：写出去的是 JSON 字符串（setString），不是 setObject(Serializable)
        PreparedStatement ps = mock(PreparedStatement.class);
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        handler.setParameter(ps, 1, request, null);
        verify(ps).setString(eq(1), json.capture());
        assertThat(json.getValue())
                .contains("\"reason\":\"" + REASON + "\"")
                .contains("appliedAt");
    }

    private Update<?, ?> singleUpdate() {
        ArgumentCaptor<Wrapper<Order>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).update(isNull(), captor.capture());
        return updateOf(captor.getValue());
    }

    @SuppressWarnings("unchecked")
    private static Update<?, ?> updateOf(Wrapper<Order> wrapper) {
        return (Update<?, ?>) wrapper;
    }

    @SuppressWarnings("unchecked")
    private static java.util.Collection<Object> paramValues(Update<?, ?> wrapper) {
        return ((AbstractWrapper<?, ?, ?>) wrapper).getParamNameValuePairs().values();
    }

    /**
     * 盒饭分类查询的桩。
     *
     * <p>下单要把 {@code category_code} 落进 {@code items[].category}（分类券靠它判适用范围），
     * 这些用例都不关心具体分类，返回空表即可 —— 目录里查不到就落 null，
     * 归入「未分类」，与历史订单没有分类快照是同一种语义。
     */
    @SuppressWarnings("unchecked")
    private static com.xxxfhf.meal.goods.mapper.ComboMapper comboMapperStub() {
        com.xxxfhf.meal.goods.mapper.ComboMapper mapper =
                org.mockito.Mockito.mock(com.xxxfhf.meal.goods.mapper.ComboMapper.class);
        org.mockito.Mockito.lenient()
                .when(mapper.selectBatchIds(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Collections.emptyList());
        return mapper;
    }
}
