package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderLogActions;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import com.xxxfhf.meal.print.service.PrintService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 拒单时的「钱收到没有」与收款状态回退（v3.69）。
 *
 * <p><b>为什么这组必须有测试</b>：{@code claimed} 是「用户说付了、商家还没核对」。
 * 以前一律当已收、转待退款，于是对账上「已收」和「待退款」同时虚增，差额再挂一条 −X，
 * 商家月底对着一笔从没到手的钱解释。现在的规则是：
 * <ul>
 *   <li>claimed 单拒单<b>必须</b>回答一次，没答就 400 —— 不允许系统替商家假定；</li>
 *   <li>选了「没收到」→ 销掉申报、按未收款结案，<b>待退款里不会多一笔</b>；</li>
 *   <li>选了具体渠道 → 转待退款并记下渠道，账上明确「这笔要退」；</li>
 *   <li>unpaid / paid 不追问：前者本来没钱可退，后者的钱一定在手上。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class OrderAdminServiceRejectTest {

    private static final long OPERATOR = 9L;
    private static final long ORDER_ID = 1L;
    private static final String REASON = "明天店面停业";

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderService orderService;
    @Mock
    private com.xxxfhf.meal.user.mapper.UserMapper userMapper;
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

    /**
     * 券结算必须能被 verify —— 内联 {@code mock(...)} 传进构造器就再也没法断言。
     * 「拒单了但券还是使用中」这类问题后台完全看不出来，只能靠这一条 verify 挡住。
     */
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
        order.setOrderNo("20261129-000001");
        order.setUserId(2L);
        order.setServeDate(LocalDate.of(2026, 11, 29));
        order.setTotalAmount(6000);
        order.setStatus(OrderStatus.PENDING_ACCEPT);
        order.setPayStatus(PayStatus.CLAIMED);
        // lenient：「拒单原因 / 收款核实缺参数」这类用例在读到订单之前就抛了，
        // 严格桩会把这次打桩判成「没用到」而报错 —— 那是测试写法的噪音，不是代码问题
        lenient().when(orderService.require(ORDER_ID)).thenReturn(order);
    }

    private void reject(String receiveMethod) {
        service.reject(OPERATOR, ORDER_ID, REASON, receiveMethod);
    }

    /* ==================== 用户声称已付款：必须回答 ==================== */

    @Test
    @DisplayName("claimed 单没回答「钱收到没有」：直接拒掉，一个字都不许动")
    void claimedWithoutReceiveMethodIsRejected() {
        assertThatThrownBy(() -> reject(null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请先确认钱收到没有");

        // 状态没改、钱没动：这类单一旦被「顺手拒掉」，账上就会多一笔要退的钱
        verify(orderMapper, never()).update(any(), any());
        verify(orderService, never()).voidClaim(any(), any());
        verify(orderService, never()).moveToRefunding(any(), any());
    }

    @Test
    @DisplayName("claimed + 没收到：销掉申报回未收款，不进待退款")
    void claimedNotReceivedVoidsClaim() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        reject(PayStatus.NO_RECEIPT);

        verify(orderService).voidClaim(eq(ORDER_ID), contains("没收到"));
        // 两条「进待退款」的路径都不该被碰：这正是之前虚增的根源
        verify(orderService, never()).moveToRefunding(any(), any());
        verify(orderService, never()).moveToRefundingIfPaid(any());
    }

    @Test
    @DisplayName("claimed + 收到了（微信）：转待退款并记下渠道")
    void claimedReceivedMovesToRefundingWithMethod() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(dictService.requireValue(anyString(), anyString(), anyString(), anyString()))
                .thenReturn("wechat");

        reject("wechat");

        verify(orderService).moveToRefunding(ORDER_ID, "wechat");
        verify(orderService, never()).voidClaim(any(), any());
    }

    @Test
    @DisplayName("claimed + 传了字典里没有的方式：拒绝（脏值不能进账）")
    void claimedWithUnknownMethodIsRejected() {
        when(dictService.requireValue(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(BizException.param("收款方式不存在"));

        assertThatThrownBy(() -> reject("bitcoin"))
                .isInstanceOf(BizException.class);

        verify(orderMapper, never()).update(any(), any());
    }

    /* ==================== 其余状态不追问 ==================== */

    @Test
    @DisplayName("unpaid 单不追问：本来就没钱可退")
    void unpaidDoesNotAskReceipt() {
        order.setPayStatus(PayStatus.UNPAID);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertThatCode(() -> reject(null)).doesNotThrowAnyException();

        verify(orderService).moveToRefundingIfPaid(ORDER_ID);
        verify(orderService, never()).voidClaim(any(), any());
    }

    @Test
    @DisplayName("拒单必须结算券：漏了这一处，用户那张券会永久卡在「使用中」")
    void rejectSettlesCoupon() {
        order.setPayStatus(PayStatus.UNPAID);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        reject(null);

        // 断言的是「谁调了它」，不是 settleOnTerminal 内部怎么算 —— 那部分由 CouponSettleServiceTest 钉
        verify(couponSettleService).settleOnTerminal(any());
    }

    @Test
    @DisplayName("paid 单不追问：钱一定在手上，直接转待退款")
    void paidMovesToRefunding() {
        order.setPayStatus(PayStatus.PAID);
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        assertThatCode(() -> reject(null)).doesNotThrowAnyException();

        verify(orderService).moveToRefundingIfPaid(ORDER_ID);
        verify(dictService, never()).requireValue(anyString(), anyString(), anyString(), anyString());
    }

    /* ==================== 确认收款：单子已经死了就要转待退款 ==================== */

    @Test
    @DisplayName("活单确认收款：记「已确认收款」")
    void confirmOnLiveOrderBecomesPaid() {
        order.setStatus(OrderStatus.ACCEPTED);
        order.setPayStatus(PayStatus.UNPAID);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(dictService.requireValue(anyString(), anyString(), anyString(), anyString()))
                .thenReturn("cash");

        service.confirmPayment(OPERATOR, ORDER_ID, "cash");

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_CONFIRM),
                eq(PayStatus.UNPAID), eq(PayStatus.PAID), isNull(), eq("cash"), any());
    }

    @Test
    @DisplayName("已拒单的单确认收款：转待退款，不能记成已收（否则这笔钱在账上消失）")
    void confirmOnDeadOrderGoesRefunding() {
        order.setStatus(OrderStatus.REJECTED);
        order.setPayStatus(PayStatus.CLAIMED);
        when(orderMapper.update(isNull(), any())).thenReturn(1);
        when(dictService.requireValue(anyString(), anyString(), anyString(), anyString()))
                .thenReturn("cash");

        service.confirmPayment(OPERATOR, ORDER_ID, "cash");

        // 「已确认收款」桶只统计有效单，死单记 paid 等于钱进了黑洞
        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_REFUNDING),
                eq(PayStatus.CLAIMED), eq(PayStatus.REFUNDING),
                contains("已关闭"), eq("cash"), any());
    }

    /* ==================== 回退：claimed 也要能改回去 ==================== */

    @Test
    @DisplayName("claimed 回退：记「核实未收款」，不是「收款回退」")
    void revertFromClaimedRecordsVoid() {
        when(orderMapper.update(isNull(), any())).thenReturn(1);

        service.revertPayment(OPERATOR, ORDER_ID, "微信账单里查不到这笔");

        verify(statusLogService).record(eq(ORDER_ID), eq(OrderLogActions.PAY_VOID),
                eq(PayStatus.CLAIMED), eq(PayStatus.UNPAID),
                eq("微信账单里查不到这笔"), any(LocalDateTime.class));
        verify(notifyService).payReverted(any(), eq("微信账单里查不到这笔"));
    }

    @Test
    @DisplayName("回退不填原因：拒绝（顾客只会看到「未收款」，不知道为什么）")
    void revertWithoutReasonIsRejected() {
        assertThatThrownBy(() -> service.revertPayment(OPERATOR, ORDER_ID, "  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须填写原因");

        verify(orderMapper, never()).update(any(), any());
    }
}
