package com.xxxfhf.meal.address.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.update.Update;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.address.domain.Address;
import com.xxxfhf.meal.address.mapper.AddressMapper;
import com.xxxfhf.meal.audit.domain.AuditActions;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.region.domain.Region;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 商家保存地址时的审核口径（v3.86 定稿）。
 *
 * <p>两条路必须分开看：
 * <ul>
 *   <li>商家存（录入 / 编辑）→ <b>一律 active</b>：商家动手改本身就是「我看过、我确认」；</li>
 *   <li>用户存（新增 / 修改）→ <b>pending</b>：地址是配送依据，商家要先过一眼。</li>
 * </ul>
 *
 * <p>编辑把「待确认 / 已驳回」变成可用，等同一次确认通过，所以要补记一条
 * {@code address.approve}：只记「修改地址」的话，事后查不到谁放行的。
 * 这里钉住三条：驳回的编辑后变 active 且有通过记录；本来就 active 的不重复记；
 * 新建的更不该记通过。
 */
@ExtendWith(MockitoExtension.class)
class AddressServiceMerchantSaveTest {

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
        Region region = new Region();
        region.setId(1L);
        region.setName("幸福小区");
        region.setStatus("enabled");
        lenient().when(regionService.require(1L)).thenReturn(region);
        lenient().when(contentSecurity.pass(any(), any(), any())).thenReturn(true);
    }

    private static Address existing(long id, String status, String rejectReason) {
        Address address = new Address();
        address.setId(id);
        address.setUserId(7L);
        address.setRegionId(1L);
        address.setRegionName("幸福小区");
        address.setContactName("张三");
        address.setPhone("13812345678");
        address.setDetail("3 栋 501");
        address.setStatus(status);
        address.setRejectReason(rejectReason);
        address.setEnabled(true);
        return address;
    }

    private static AddressService.AddressCommand command(Long id) {
        return new AddressService.AddressCommand(id, 7L, 1L, "张三", "13812345678", "3 栋 501", "家");
    }

    @Test
    @DisplayName("编辑一条已驳回地址：状态变已通过、清掉驳回原因、补记一条地址通过")
    void editRejectedAddressApproves() {
        lenient().when(addressMapper.selectById(1L)).thenReturn(existing(1L, "rejected", "门牌号看不清"));

        Address saved = service.saveByMerchant(command(1L));

        assertEquals("active", saved.getStatus(), "商家动手改过就等于确认过，落库必须是可用");
        verify(auditService).record(eq(AuditActions.TABLE_ADDRESS), eq(1L),
                eq(AuditActions.ADDRESS_APPROVE), anyString());

        // 驳回原因必须清掉：只改 status 的话，用户端会一直挂着一句过期的驳回说明。
        // SET 段在 getSqlSet() 上，getSqlSegment() 只有 WHERE —— 别拿错方法。
        ArgumentCaptor<Wrapper<Address>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(addressMapper).update(isNull(), captor.capture());
        Update<?, ?> update = (Update<?, ?>) captor.getValue();
        assertTrue(update.getSqlSet().contains("reject_reason"), "清驳回原因走的就是这条条件更新");
    }

    @Test
    @DisplayName("编辑一条本来就可用的地址：不重复记“地址通过”")
    void editActiveAddressDoesNotApproveAgain() {
        lenient().when(addressMapper.selectById(1L)).thenReturn(existing(1L, "active", null));

        Address saved = service.saveByMerchant(command(1L));

        assertEquals("active", saved.getStatus());
        verify(auditService, never()).record(anyString(), any(), eq(AuditActions.ADDRESS_APPROVE), anyString());
    }

    @Test
    @DisplayName("商家新建地址：直接可用，但不算“通过”，只记新增")
    void createAddressDoesNotApprove() {
        Address saved = service.saveByMerchant(command(null));

        assertEquals("active", saved.getStatus());
        verify(auditService).record(eq(AuditActions.TABLE_ADDRESS), any(), eq(AuditActions.ADDRESS_CREATE), anyString());
        verify(auditService, never()).record(anyString(), any(), eq(AuditActions.ADDRESS_APPROVE), anyString());
    }
}
