package com.xxxfhf.meal.user.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.common.PageResult;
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

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全量用户名录的口径（v3.123 / `N-119`；v3.89 建、v3.122 补 `deleted` 口径，本轮随接口从
 * 地址域迁到用户域，断言内容一字未改）。
 *
 * <p>这个列表最容易出的事，是有人觉得「用户审核列表也只出顾客」就顺手把
 * `user_type = customer` 加回来 —— 那一下被「指定为商家」就地升级（D-26）的人
 * 连同他名下地址会一起从地址维护里消失，而页面只会显示「还没有符合条件的用户」，
 * 不报错、不告警。所以这条用 SQL 片段钉住。
 *
 * <p>**两个出口共用这一个实现**（`/admin/user/all` 与 `/admin/coupon/users`），
 * 所以这里的断言同时管住发券选人：口径只改一处，两条路径一起变。
 */
@ExtendWith(MockitoExtension.class)
class UserDirectoryServiceTest {

    @Mock
    private UserMapper userMapper;

    private UserDirectoryService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, User.class);
    }

    @BeforeEach
    void setUp() {
        service = new UserDirectoryService(userMapper);
        lenient().when(userMapper.selectPage(any(), any())).thenReturn(new Page<>(1, 20));
    }

    /** 取最后一次 selectPage 用的 wrapper SQL 片段（含 last 拼进去的 ORDER BY） */
    @SuppressWarnings("unchecked")
    private String lastSqlSegment() {
        ArgumentCaptor<Wrapper<User>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(userMapper).selectPage(any(), captor.capture());
        return captor.getValue().getSqlSegment();
    }

    @Test
    @DisplayName("不按 user_type 过滤：顾客与商家账号一起出")
    void doesNotFilterUserType() {
        service.pageAll(null, null, 1, 20);

        String sql = lastSqlSegment();
        assertFalse(sql.contains("user_type"),
                "商家也会下单、也有地址，加回 user_type 过滤会让升级成商家的人连同地址一起消失，"
                        + "实际 SQL：" + sql);
    }

    @Test
    @DisplayName("排序沿用 /admin/user/list：待审核最前，同状态内最新在前，已注销垫底")
    void keepsAuditOrder() {
        service.pageAll(null, null, 1, 20);

        String sql = lastSqlSegment();
        assertTrue(sql.contains(
                        "FIELD(audit_status, 'pending', 'rejected', 'disabled', 'approved', 'deleted')"),
                "状态优先级要保留（字母序会把 approved 排到最前），实际 SQL：" + sql);
        assertTrue(sql.contains("created_at DESC"), "同状态内应为最新在前，实际 SQL：" + sql);
    }

    @Test
    @DisplayName("不传 auditStatus 时不加等值条件")
    void noAuditStatusFilterWhenAbsent() {
        service.pageAll(null, null, 1, 20);

        assertFalse(lastSqlSegment().contains("audit_status ="), "不传状态不该出现等值条件");
    }

    @Test
    @DisplayName("不传状态时排除「已注销」：发券选人不能把删号的空壳当成可发放对象")
    void excludesDeletedByDefault() {
        service.pageAll(null, null, 1, 20);

        String sql = lastSqlSegment();
        assertTrue(sql.contains("audit_status <>"),
                "已注销是终态，不选状态时不该出现。它昵称「已注销」、手机号与 openid 都已清空，"
                        + "列进发券选人只会被服务端一个个跳过，实际 SQL：" + sql);
    }

    @Test
    @DisplayName("显式筛「已注销」时不能再排除它，否则那一页永远空")
    void canFilterDeletedExplicitly() {
        service.pageAll("deleted", null, 1, 20);

        String sql = lastSqlSegment();
        assertFalse(sql.contains("<>"),
                "同时带等值与不等值条件会永远查不到（deleted <> deleted），实际 SQL：" + sql);
        assertTrue(sql.contains("audit_status ="), "应当只留等值条件，实际 SQL：" + sql);
    }

    @Test
    @DisplayName("传了 auditStatus 就按状态筛")
    void filtersByAuditStatusWhenGiven() {
        service.pageAll("pending", null, 1, 20);

        assertTrue(lastSqlSegment().contains("audit_status ="), "传了状态就要筛");
    }

    @Test
    @DisplayName("行内带 userType 与掩码手机号，供前端打「商家」标签、决定给不给改号入口")
    void rowsCarryUserTypeAndMaskedPhone() {
        User customer = new User();
        customer.setId(1L);
        customer.setNickName("张三");
        customer.setPhone("13812341234");
        customer.setUserType("customer");
        customer.setAuditStatus("approved");

        User merchant = new User();
        merchant.setId(2L);
        merchant.setNickName("李四");
        merchant.setPhone("13900001234");
        merchant.setUserType("merchant");
        merchant.setAuditStatus("approved");

        Page<User> page = new Page<>(1, 20);
        page.setRecords(List.of(customer, merchant));
        when(userMapper.selectPage(any(), any())).thenReturn(page);

        PageResult<UserDirectoryService.UserRow> result = service.pageAll(null, null, 1, 20);

        assertEquals(2, result.list().size());
        assertEquals("customer", result.list().get(0).userType());
        assertEquals("merchant", result.list().get(1).userType());
        assertEquals("approved", result.list().get(1).auditStatus());
        assertEquals("138****1234", result.list().get(0).phone(),
                "列表一律前 3 后 4 掩码，与 /admin/user/list 同一口径");
    }

    @Test
    @DisplayName("分页参数夹紧：page 至少 1，pageSize 上限 100")
    void pageParamsClamped() {
        service.pageAll(null, null, 0, 500);

        ArgumentCaptor<IPage<User>> pageCaptor = ArgumentCaptor.forClass(IPage.class);
        verify(userMapper).selectPage(pageCaptor.capture(), any());

        assertEquals(1L, pageCaptor.getValue().getCurrent(), "page 0 应被抬到第 1 页");
        assertEquals(100L, pageCaptor.getValue().getSize(), "pageSize 500 应被夹到 100");
    }
}
