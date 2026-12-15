package com.xxxfhf.meal.order.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.config.AppProperties;
import com.xxxfhf.meal.config.ConfigService;
import com.xxxfhf.meal.coupon.service.CouponSettleService;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.notify.service.NotifyService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import com.xxxfhf.meal.print.service.PrintService;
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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 「用户订单」查询台与选人候选（`F-J19` / 需求 4.29）。
 *
 * <p>这一页最容易出的错**不在页面上，在查询口径上**：
 * ① 加个 `sort` 参数让调用方决定排序 → 静默拿到排产队列的顺序；
 * ② 两套 SQL 各写一遍 → 一边加了筛选条件另一边没加，同一批单两个页面数量不同；
 * ③ 候选被做成「只列下过单的人」→ 从没订过的人搜不到，操作人只会以为「没这个人」。
 *
 * <p>所以这里断的是「共用了什么、没共用什么、候选的范围」，不是「页面好不好看」。
 */
@ExtendWith(MockitoExtension.class)
class OrderAdminServiceUserListTest {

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

    private final CouponSettleService couponSettleService = mock(CouponSettleService.class);
    private final AtomicReference<String> lastWhere = new AtomicReference<>();
    private final AtomicReference<String> lastUserWhere = new AtomicReference<>();

    /** 选人候选这一页返回的人；用例里按需替换 */
    private List<User> pickerUsers = List.of();

    private OrderAdminService service;

    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), Order.class);
        // User 也要初始化：选人候选与关键词反查都会走 User 的 lambda 列名，
        // 只注册 Order 会抛 can not find lambda cache
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), User.class);
    }

    @BeforeEach
    void setUp() {
        service = new OrderAdminService(orderMapper, orderService, userMapper, clock,
                notifyService, statusLogService, statusLogMapper, dictService, printService,
                configService, appProperties, snapshotService, couponSettleService,
                org.mockito.Mockito.mock(com.xxxfhf.meal.coupon.service.CouponService.class));

        // lenient：起止颠倒那条用例根本走不到订单表，
        // 严格桩会把「我压根没打算让它被调用」判成失败
        lenient().when(orderMapper.selectPage(any(), any())).thenAnswer(inv -> {
            Wrapper<Order> wrapper = inv.getArgument(1);
            lastWhere.set(wrapper.getSqlSegment());
            IPage<Order> pager = inv.getArgument(0);
            pager.setTotal(0);
            pager.setRecords(List.of());
            return pager;
        });
        lenient().when(userMapper.selectPage(any(), any())).thenAnswer(inv -> {
            Wrapper<User> wrapper = inv.getArgument(1);
            lastUserWhere.set(wrapper.getSqlSegment());
            IPage<User> pager = inv.getArgument(0);
            pager.setTotal(pickerUsers.size());
            pager.setRecords(pickerUsers);
            return pager;
        });
        lenient().when(orderMapper.selectMaps(any())).thenReturn(List.of());
    }

    /** 只留 WHERE 段：`getSqlSegment()` 把 `.last()` 的内容也带进来了 */
    private static String whereOnly(String sql) {
        int index = sql.indexOf("ORDER BY");
        return (index < 0 ? sql : sql.substring(0, index)).trim();
    }

    private static User user(long id, String nickName, String phone, String userType) {
        User user = new User();
        user.setId(id);
        user.setNickName(nickName);
        user.setPhone(phone);
        user.setUserType(userType);
        return user;
    }

    /* ==================== 查询台 ==================== */

    @Test
    @DisplayName("排序是 created_at DESC，且**不含** stock_released —— 这一条是它与排产队列的分界")
    void ordersByCreatedAtOnly() {
        service.userList(null, null, null, null, null, 1, 20);

        assertThat(lastWhere.get())
                .contains("ORDER BY created_at DESC")
                // 排产队列那串一旦漏进来，查账时最该看的最近单会被压到最后
                .doesNotContain("stock_released DESC")
                .doesNotContain("FIELD(status");
    }

    @Test
    @DisplayName("where 与 /admin/order/list 完全一致（筛什么可以共）")
    void sharesWhereWithList() {
        // list：单日；user-list：起止同一天 —— 这是两个视图唯一等价的输入方式
        service.list("2026-12-11", "accepted", null, null, 1, 20);
        String listWhere = whereOnly(lastWhere.get());

        service.userList(null, "2026-12-11", "2026-12-11", "accepted", null, 1, 20);
        String userWhere = whereOnly(lastWhere.get());

        assertThat(userWhere).isEqualTo(listWhere);
    }

    @Test
    @DisplayName("没选人：不加用户条件（不限）")
    void blankUserIdsAddsNoUserFilter() {
        service.userList(List.of(), null, null, null, null, 1, 20);

        assertThat(lastWhere.get()).doesNotContain("user_id");
    }

    @Test
    @DisplayName("多选：按 IN 收窄，不是按 eq —— 传 3 个人只能查这 3 个人")
    void multipleUserIdsNarrowByIn() {
        service.userList(List.of(7L, 8L, 9L), null, null, null, null, 1, 20);

        assertThat(lastWhere.get()).contains("user_id IN");
    }

    @Test
    @DisplayName("重复 id 去重：前端跨页勾选很容易把同一个人带两遍")
    void dedupesUserIds() {
        service.userList(List.of(7L, 7L, 8L), null, null, null, null, 1, 20);

        // 去重后 IN 里是 2 个占位符；不去重会变成 3 个 —— 结果一样，但说明没做归一
        String in = lastWhere.get().split("user_id IN", -1)[1];
        assertThat(in.split("#\\{", -1).length - 1).isEqualTo(2);
    }

    @Test
    @DisplayName("供餐日起晚于止：直接报错，不给一张空表让人以为这段时间没单")
    void rejectsReversedRange() {
        assertThatThrownBy(() -> service.userList(null, "2026-12-12", "2026-12-11",
                null, null, 1, 20))
                .isInstanceOf(BizException.class);
        verify(orderMapper, never()).selectPage(any(), any());
    }

    /* ==================== 选人候选 ==================== */

    @Test
    @DisplayName("候选查的是用户表，不是订单表 —— 「所有用户」不能退化成「下过单的人」")
    void pickerReadsUserTableNotOrders() {
        pickerUsers = List.of(user(1L, "张三", "13800138000", "customer"));

        service.usersForPicker(null, 1, 20);

        verify(userMapper).selectPage(any(), any());
        // 候选范围一旦改成「从订单里分组取人」，没下过单的人就永远搜不到
        assertThat(lastUserWhere.get()).doesNotContain("order");
    }

    @Test
    @DisplayName("关键词是可选过滤：留空不加 LIKE，填了才按昵称 / 手机号收窄")
    void pickerKeywordIsOptional() {
        service.usersForPicker("  ", 1, 20);
        assertThat(lastUserWhere.get()).doesNotContain("LIKE");

        service.usersForPicker("13800", 1, 20);
        assertThat(lastUserWhere.get()).contains("LIKE");
    }

    @Test
    @DisplayName("从没下过单的人也出现在候选里，订单数为 0 —— 那本身就是答案")
    void pickerKeepsUsersWithoutOrders() {
        pickerUsers = List.of(
                user(1L, "张三", "13800138000", "customer"),
                user(2L, "李四", null, "merchant"));

        var result = service.usersForPicker(null, 1, 20);

        assertThat(result.getRecords()).hasSize(2);
        // 没有任何聚合行 → 两个人都该是 0 单、无最近下单日，而不是被过滤掉
        assertThat(result.getRecords()).allSatisfy(row -> {
            assertThat(row.orderCount()).isZero();
            assertThat(row.lastOrderAt()).isNull();
        });
    }

    @Test
    @DisplayName("手机号掩码后再返回：本接口挂 order.view，不因为「选人」多露一位")
    void pickerMasksPhone() {
        pickerUsers = List.of(user(1L, "张三", "13800138000", "customer"));

        var result = service.usersForPicker(null, 1, 20);

        assertThat(result.getRecords().get(0).phone()).isEqualTo("138******00");
    }

    @Test
    @DisplayName("订单数按当前页这批人聚合：一次 IN 查询，不逐人 count")
    void pickerAggregatesOnlyCurrentPage() {
        pickerUsers = List.of(user(1L, "张三", "13800138000", "customer"),
                user(2L, "李四", "13900139000", "customer"));
        Map<String, Object> stat = new HashMap<>();
        stat.put("uid", 1L);
        stat.put("cnt", 5L);
        stat.put("last_at", "2026-12-09 12:30");
        when(orderMapper.selectMaps(any())).thenReturn(List.of(stat));

        var result = service.usersForPicker(null, 1, 20);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<Order>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(orderMapper).selectMaps(captor.capture());
        assertThat(captor.getValue().getSqlSegment()).contains("user_id IN").contains("GROUP BY");
        // 有聚合行的那个有单，另一个 0 单 —— 不能把「没查到」和「没订过」混成一个
        assertThat(result.getRecords().get(0).orderCount()).isEqualTo(5L);
        assertThat(result.getRecords().get(0).lastOrderAt()).isEqualTo("2026-12-09 12:30");
        assertThat(result.getRecords().get(1).orderCount()).isZero();
    }

    @Test
    @DisplayName("候选为空时不发聚合查询：一页 0 人还去 group by 是白跑")
    void pickerSkipsAggregateWhenPageEmpty() {
        pickerUsers = List.of();

        service.usersForPicker("查无此人", 1, 20);

        verify(orderMapper, never()).selectMaps(any());
    }
}
