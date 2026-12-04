package com.xxxfhf.meal.address.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.address.domain.Address;
import com.xxxfhf.meal.address.mapper.AddressMapper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.ContentSecurityService;
import com.xxxfhf.meal.common.ErrorCode;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.region.service.RegionService;
import com.xxxfhf.meal.user.mapper.UserMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * 地址手机号的出口口径（v3.81）。
 *
 * <p>两个出口，两种场景，不能合并：
 * <ul>
 *   <li>列表 / 确认订单页 = <b>展示</b> → 必须掩码，隐私政策承诺「列表不出现完整号码」；</li>
 *   <li>编辑页 = <b>更正</b> → 必须明文，否则回填进去的是掩码，保存被前端正则拦死。</li>
 * </ul>
 *
 * <p>钉死的三条：列表拿不到完整号；本人取单条能拿到完整号；取别人的地址直接 403
 * （而不是「返回掩码」——返回掩码等于告诉调用方「这条地址存在」）。
 */
@ExtendWith(MockitoExtension.class)
class AddressServiceMaskTest {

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
        lenient().when(regionService.statusesOf(any())).thenReturn(Map.of(1L, "enabled"));
    }

    private static Address address(long id, long userId) {
        Address address = new Address();
        address.setId(id);
        address.setUserId(userId);
        address.setRegionId(1L);
        address.setRegionName("幸福小区");
        address.setContactName("张三");
        address.setPhone("13812345678");
        address.setDetail("3 栋 501");
        address.setStatus("active");
        address.setEnabled(true);
        return address;
    }

    @Test
    @DisplayName("列表返回掩码：前 3 后 2，抓包也拿不到完整号")
    void listMasksPhone() {
        lenient().when(addressMapper.selectList(any())).thenReturn(List.of(address(1L, 7L)));

        List<AddressService.AddressView> views = service.listViewsByUser(7L);

        assertEquals(1, views.size());
        assertEquals("138******78", views.get(0).phone(), "列表必须是掩码，不能下发完整号码");
    }

    @Test
    @DisplayName("编辑页取本人单条：返回明文，才能回填表单")
    void detailReturnsPlainPhoneForOwner() {
        lenient().when(addressMapper.selectById(1L)).thenReturn(address(1L, 7L));

        AddressService.AddressView view = service.viewOfOwned(1L, 7L);

        assertEquals("13812345678", view.phone(), "编辑页要明文，否则存回去会被正则拦死");
    }

    @Test
    @DisplayName("取别人的地址：403，不返回掩码（掩码等于承认这条地址存在）")
    void detailRejectsOthersAddress() {
        lenient().when(addressMapper.selectById(1L)).thenReturn(address(1L, 7L));

        BizException ex = assertThrows(BizException.class, () -> service.viewOfOwned(1L, 8L));

        assertEquals(ErrorCode.FORBIDDEN, ex.errorCode());
        assertEquals("只能查看自己的地址", ex.getMessage());
    }

    @Test
    @DisplayName("地址不存在：404")
    void detailNotFound() {
        lenient().when(addressMapper.selectById(99L)).thenReturn(null);

        BizException ex = assertThrows(BizException.class, () -> service.viewOfOwned(99L, 7L));

        assertEquals(ErrorCode.NOT_FOUND, ex.errorCode());
    }

    @Test
    @DisplayName("userId 为空：一律拒绝，不能当成「内部调用」放行")
    void detailRejectsNullUser() {
        lenient().when(addressMapper.selectById(1L)).thenReturn(address(1L, 7L));

        BizException ex = assertThrows(BizException.class, () -> service.viewOfOwned(1L, null));

        assertEquals(ErrorCode.FORBIDDEN, ex.errorCode(),
                "fail-closed：没有登录人就是无权，不能因为「没传人」而跳过归属校验");
    }
}
