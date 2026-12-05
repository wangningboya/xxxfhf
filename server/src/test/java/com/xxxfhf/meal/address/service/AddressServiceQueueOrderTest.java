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
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.region.service.RegionService;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 地址队列的排序口径（v3.82）。
 *
 * <p>起因：小程序接队列页时把「待确认」的排序从 `created_at ASC`（先来先审）
 * 改成了 `created_at DESC`（最新在前），两端同口径。这条规则只存在于一行
 * `orderBy` 字符串里，没有测试盯着的话，谁顺手把 `pendingQueue` 分支加回去
 * 都不会有人发现 —— 而表现只是「顺序变了」，不会报错。
 *
 * <p>断言的取法是 {@code getSqlSegment()}：MP 的 {@code last()} 拼在 SQL 片段尾部，
 * 这里要验的正是那段常量片段，不是参数表（参数表对常量排序没有记录）。
 */
@ExtendWith(MockitoExtension.class)
class AddressServiceQueueOrderTest {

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
    }

    @BeforeEach
    void setUp() {
        service = new AddressService(addressMapper, regionService, userMapper,
                auditService, contentSecurity, messageService);
        lenient().when(regionService.statusesOf(any())).thenReturn(Map.of());

        IPage<Address> empty = new Page<>(1, 20);
        empty.setRecords(List.of());
        lenient().when(addressMapper.selectPage(any(), any())).thenReturn(empty);
        lenient().when(userMapper.selectBatchIds(any())).thenReturn(List.of());
    }

    /** 取最后一次 selectPage 用的 wrapper 里的 SQL 片段（含 last 拼进去的 ORDER BY） */
    @SuppressWarnings("unchecked")
    private String lastSqlSegment() {
        ArgumentCaptor<Wrapper<Address>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(addressMapper).selectPage(any(), captor.capture());
        return captor.getValue().getSqlSegment();
    }

    @Test
    @DisplayName("待确认队列：按提交时间倒序，不再用 ASC（v3.82 口径）")
    void pendingQueueOrderedDesc() {
        service.page("pending", null, null, null, null, 1, 20);

        String sql = lastSqlSegment();
        assertTrue(sql.contains("created_at DESC"), "待确认队列应为最新在前，实际 SQL：" + sql);
        assertFalse(sql.contains("created_at ASC"),
                "不能回退成「先来先审」的正序，小程序与网页后台已统一倒序，实际 SQL：" + sql);
    }

    @Test
    @DisplayName("全部页签：待确认排在驳回与可用之前，同类内按时间倒序")
    void allTabsKeepStatusPriority() {
        service.page(null, null, null, null, null, 1, 20);

        String sql = lastSqlSegment();
        assertTrue(sql.contains("FIELD(status, 'pending', 'rejected', 'active')"),
                "「全部」页签要保留状态优先级，实际 SQL：" + sql);
        assertTrue(sql.contains("created_at DESC"), "同类内应为最新在前，实际 SQL：" + sql);
    }

    @Test
    @DisplayName("分页参数夹紧：pageSize 上限 100，page 至少 1")
    void pageParamsClamped() {
        service.page("pending", null, null, null, null, 0, 500);

        ArgumentCaptor<Wrapper<Address>> wrapperCaptor = ArgumentCaptor.forClass(Wrapper.class);
        ArgumentCaptor<IPage<Address>> pageCaptor = ArgumentCaptor.forClass(IPage.class);
        verify(addressMapper).selectPage(pageCaptor.capture(), wrapperCaptor.capture());

        assertEquals(1L, pageCaptor.getValue().getCurrent(), "page 0 应被抬到第 1 页");
        assertEquals(100L, pageCaptor.getValue().getSize(), "pageSize 500 应被夹到 100");
    }
}
