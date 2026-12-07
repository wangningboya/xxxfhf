package com.xxxfhf.meal.address.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.address.domain.Address;
import com.xxxfhf.meal.address.mapper.AddressMapper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.common.PageResult;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.region.service.RegionService;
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
 * 小程序「用户与地址」页的用户列表口径（v3.89）。
 *
 * <p>这个列表最容易出的事，是有人觉得「用户审核列表也只出顾客」就顺手把
 * `user_type = customer` 加回来 —— 那一下被「指定为商家」就地升级（D-26）的人
 * 连同他名下地址会一起从地址维护里消失，而页面只会显示「还没有符合条件的用户」，
 * 不报错、不告警。所以这条用 SQL 片段钉住。
 */
@ExtendWith(MockitoExtension.class)
class AddressServiceMiniUsersTest {

    @Mock
    private AddressMapper addressMapper;
    @Mock
    private RegionService regionService;
    @Mock
    private UserMapper userMapper;
    @Mock
    private AuditService auditService;
    @Mock
    private ContentSecurityService contentSecurity;
    @Mock
    private MessageService messageService;

    private AddressService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Address.class);
        TableInfoHelper.initTableInfo(assistant, User.class);
    }

    @BeforeEach
    void setUp() {
        service = new AddressService(addressMapper, regionService, userMapper,
                auditService, contentSecurity, messageService);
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
        service.pageMiniUsers(null, null, 1, 20);

        String sql = lastSqlSegment();
        assertFalse(sql.contains("user_type"),
                "商家也会下单、也有地址，加回 user_type 过滤会让升级成商家的人连同地址一起消失，"
                        + "实际 SQL：" + sql);
    }

    @Test
    @DisplayName("排序沿用 /admin/user/list：待审核最前，同状态内最新在前")
    void keepsAuditOrder() {
        service.pageMiniUsers(null, null, 1, 20);

        String sql = lastSqlSegment();
        assertTrue(sql.contains("FIELD(audit_status, 'pending', 'rejected', 'disabled', 'approved')"),
                "状态优先级要保留（字母序会把 approved 排到最前），实际 SQL：" + sql);
        assertTrue(sql.contains("created_at DESC"), "同状态内应为最新在前，实际 SQL：" + sql);
    }

    @Test
    @DisplayName("不传 auditStatus 时不加等值条件")
    void noAuditStatusFilterWhenAbsent() {
        service.pageMiniUsers(null, null, 1, 20);

        assertFalse(lastSqlSegment().contains("audit_status ="), "不传状态不该出现等值条件");
    }

    @Test
    @DisplayName("传了 auditStatus 就按状态筛")
    void filtersByAuditStatusWhenGiven() {
        service.pageMiniUsers("pending", null, 1, 20);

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

        PageResult<AddressService.MiniUserRow> result = service.pageMiniUsers(null, null, 1, 20);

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
        service.pageMiniUsers(null, null, 0, 500);

        ArgumentCaptor<IPage<User>> pageCaptor = ArgumentCaptor.forClass(IPage.class);
        verify(userMapper).selectPage(pageCaptor.capture(), any());

        assertEquals(1L, pageCaptor.getValue().getCurrent(), "page 0 应被抬到第 1 页");
        assertEquals(100L, pageCaptor.getValue().getSize(), "pageSize 500 应被夹到 100");
    }
}
