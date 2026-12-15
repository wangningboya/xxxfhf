package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.Update;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.CancelRequest;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import com.xxxfhf.meal.print.service.PrintService;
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

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 商家审批「取消申请」写库（v3.89 修复回归）。
 *
 * <p>与 {@link OrderServiceCancelRequestTest} 同一根因：{@code cancel_request} 是 JSON 列，
 * 用 wrapper 的 {@code set()} 写它必须显式带 typeHandler，否则
 * {@code CancelRequest}（record，未实现 Serializable）会被 MySQL 驱动当 Serializable 序列化而报错。
 *
 * <p>审批这一路比申请更值得钉住：申请写不进去时审批根本走不到，
 * 等于这两条 update 从上线起就没被执行过一次 —— 参数绑定错误只有真跑才现形。
 */
@ExtendWith(MockitoExtension.class)
class OrderAdminServiceCancelRequestTest {

    private static final long OPERATOR = 9L;
    private static final long ORDER_ID = 1L;
    private static final String APPLY_REASON = "临时加班，来不及取";
    private static final LocalDateTime APPLIED_AT = LocalDateTime.of(2026, 11, 29, 17, 30);

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderService orderService;
    @Mock
    private UserMapper userMapper;
    @Mock
    private ServeDateClock clock;
    @Mock
    private NotifyService notifyService;
    @Mock
    private OrderStatusLogService statusLogService;
    @Mock
    private OrderStatusLogMapper statusLogMapper;
    @Mock
    private DictService dictService;
    @Mock
    private PrintService printService;
    @Mock
    private ConfigService configService;
    @Mock
    private AppProperties appProperties;
    @Mock
    private FinanceSnapshotService snapshotService;

    private OrderAdminService service;
    private Order order;

    /** 提成字段才能 verify：同意取消是六个券结算入口之一（见技术文档 4.20.10） */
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
        service = new OrderAdminService(orderMapper, orderService, userMapper, clock,
                notifyService, statusLogService, statusLogMapper, dictService, printService,
                configService, appProperties, snapshotService, couponSettleService,
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponService.class));

        order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo("20261129-000002");
        order.setUserId(2L);
        order.setServeDate(LocalDate.of(2026, 11, 29));
        order.setDeliveryType("pickup");
        order.setTotalAmount(1800);
        order.setStatus(OrderStatus.ACCEPTED);
        order.setPayStatus(PayStatus.UNPAID);
        order.setCancelRequested(true);
        order.setCancelRequestedAt(APPLIED_AT);
        order.setCancelRequest(new CancelRequest(APPLY_REASON, APPLIED_AT, null, null, null, null));

        lenient().when(orderService.require(ORDER_ID)).thenReturn(order);
    }

    @Test
    @DisplayName("同意取消：cancel_request 带 typeHandler，且 cancel_requested_at 一并清空")
    void approveCarriesTypeHandler() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.handleCancelRequest(OPERATOR, ORDER_ID, true, "路上堵车，同意");

        Update<?, ?> wrapper = singleUpdate();
        assertThat(wrapper.getSqlSet())
                .contains("cancel_request=#{")
                .contains(Order.JSON_TYPE_HANDLER);
        // 清不掉这一列，超时任务会把已处理的单再扫一遍
        assertThat(wrapper.getSqlSet()).contains("cancel_requested_at=#{");
        verify(notifyService).cancelApproved(any(Order.class));
        // 同意取消 = 这单没了，券要退回；漏了它用户那张券永远卡在「使用中」
        verify(couponSettleService).settleOnTerminal(any());
    }

    @Test
    @DisplayName("驳回取消：同样带 typeHandler，订单状态不动，只记一条驳回事件")
    void rejectCarriesTypeHandler() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.handleCancelRequest(OPERATOR, ORDER_ID, false, "已经下锅了");

        Update<?, ?> wrapper = singleUpdate();
        assertThat(wrapper.getSqlSet())
                .contains("cancel_request=#{")
                .contains(Order.JSON_TYPE_HANDLER);
        assertThat(wrapper.getSqlSet()).contains("cancel_requested_at=#{");
        // 驳回不改订单状态：SET 段里不能出现 status=
        assertThat(wrapper.getSqlSet()).doesNotContain("status=#{");
        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.EVENT_CANCEL_DENY),
                isNull(), isNull(), eq("已经下锅了"), any(Long.class), any(String.class),
                any(LocalDateTime.class));
    }

    @Test
    @DisplayName("没有待处理申请：409，不写库")
    void withoutPendingRequestIsRejected() {
        order.setCancelRequested(false);

        assertThatThrownBy(() -> service.handleCancelRequest(OPERATOR, ORDER_ID, true, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("没有待处理的取消申请");

        verify(orderMapper, org.mockito.Mockito.never()).update(any(), any());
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
}
