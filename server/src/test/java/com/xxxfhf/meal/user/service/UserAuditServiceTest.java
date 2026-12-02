package com.xxxfhf.meal.user.service;

import com.xxxfhf.meal.address.mapper.AddressMapper;
import com.xxxfhf.meal.audit.domain.AuditActions;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.invite.mapper.InviteUseMapper;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.user.domain.AuditAction;
import com.xxxfhf.meal.user.domain.AuditStatus;
import com.xxxfhf.meal.user.domain.User;
import com.xxxfhf.meal.user.domain.UserType;
import com.xxxfhf.meal.user.mapper.UserMapper;
import com.xxxfhf.meal.user.service.UserAuditService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 审核状态机。需求里的四条流转规则在这里逐条钉死：
 * approve（pending/rejected → approved）、reject（必填原因）、
 * disable（任意 → disabled）、enable（仅 disabled → approved）。
 */
@ExtendWith(MockitoExtension.class)
class UserAuditServiceTest {

    private static final Long OPERATOR = 1L;
    private static final Long TARGET = 2L;

    @Mock
    private UserMapper userMapper;

    @Mock
    private InviteUseMapper inviteUseMapper;

    @Mock
    private AddressMapper addressMapper;

    @Mock
    private OrderMapper orderMapper;

    /** 留痕是审核动作的副作用，这里 mock 掉；有专门一行断言确认它确实被调用了 */
    @Mock
    private AuditService auditService;

    /** 审核结果会写一条站内消息（v3.50）。这里 mock 掉：本用例只关心状态机与留痕 */
    @Mock
    private MessageService messageService;

    @InjectMocks
    private UserAuditService service;

    @Test
    @DisplayName("待审核 → 通过：写入 approvedAt")
    void approveFromPending() {
        User user = customer(AuditStatus.PENDING);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        UserAuditService.UserRow row = service.audit(OPERATOR, TARGET, AuditAction.APPROVE, null);

        assertThat(row.auditStatus()).isEqualTo(AuditStatus.APPROVED);
        // canAudit 的真实含义是「有没有昵称、列表里还能不能继续操作」，与审核状态无关：
        // 已通过的用户仍可停用，所以这里应为 true。原先的描述「按钮不再显示」与断言相反。
        assertThat(row.canAudit()).as("昵称已填，列表里仍可继续操作（停用）").isTrue();
        assertThat(user.getApprovedAt()).as("通过时间必须落库").isNotNull();
        assertThat(user.getRejectReason()).as("通过后不应残留驳回原因").isNull();
        verify(userMapper).updateById(user);
    }

    @Test
    @DisplayName("没填昵称不能通过：商家认不出是谁")
    void approveRequiresNickName() {
        User user = customer(AuditStatus.PENDING);
        user.setNickName("  ");
        when(userMapper.selectById(TARGET)).thenReturn(user);

        assertThatThrownBy(() -> service.audit(OPERATOR, TARGET, AuditAction.APPROVE, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("还没填昵称");

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("没填昵称也不能驳回：先让对方把昵称补上")
    void rejectRequiresNickName() {
        User user = customer(AuditStatus.PENDING);
        user.setNickName(null);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        assertThatThrownBy(() -> service.audit(OPERATOR, TARGET, AuditAction.REJECT, "不认识"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("还没填昵称");

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("审核动作必须留痕：动作码与对象都对")
    void auditWritesAuditLog() {
        User user = customer(AuditStatus.PENDING);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        service.audit(OPERATOR, TARGET, AuditAction.APPROVE, null);

        verify(auditService).record(
                org.mockito.ArgumentMatchers.eq(AuditActions.TABLE_USER),
                org.mockito.ArgumentMatchers.eq(TARGET),
                org.mockito.ArgumentMatchers.eq(AuditActions.USER_APPROVE),
                org.mockito.ArgumentMatchers.contains("审核通过用户"));
    }

    @Test
    @DisplayName("已驳回 → 通过：允许商家改判")
    void approveFromRejected() {
        User user = customer(AuditStatus.REJECTED);
        user.setRejectReason("不是本群成员");
        when(userMapper.selectById(TARGET)).thenReturn(user);

        UserAuditService.UserRow row = service.audit(OPERATOR, TARGET, AuditAction.APPROVE, null);

        assertThat(row.auditStatus()).isEqualTo(AuditStatus.APPROVED);
        assertThat(user.getRejectReason()).isNull();
    }

    @Test
    @DisplayName("驳回不填原因直接拒绝")
    void rejectRequiresReason() {
        User user = customer(AuditStatus.PENDING);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        assertThatThrownBy(() -> service.audit(OPERATOR, TARGET, AuditAction.REJECT, "  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("驳回必须填写原因");

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("已通过的单不能再驳回，要收回权限请用停用")
    void cannotRejectApproved() {
        User user = customer(AuditStatus.APPROVED);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        assertThatThrownBy(() -> service.audit(OPERATOR, TARGET, AuditAction.REJECT, "改主意了"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已通过");

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("已通过 → 停用")
    void disableApproved() {
        User user = customer(AuditStatus.APPROVED);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        UserAuditService.UserRow row = service.audit(OPERATOR, TARGET, AuditAction.DISABLE, null);

        assertThat(row.auditStatus()).isEqualTo(AuditStatus.DISABLED);
    }

    @Test
    @DisplayName("待审核不能「恢复」，恢复只对已停用有效")
    void cannotEnablePending() {
        User user = customer(AuditStatus.PENDING);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        assertThatThrownBy(() -> service.audit(OPERATOR, TARGET, AuditAction.ENABLE, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("待审核");
    }

    @Test
    @DisplayName("停用 → 恢复为已通过")
    void enableDisabled() {
        User user = customer(AuditStatus.DISABLED);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        UserAuditService.UserRow row = service.audit(OPERATOR, TARGET, AuditAction.ENABLE, null);

        assertThat(row.auditStatus()).isEqualTo(AuditStatus.APPROVED);
    }

    @Test
    @DisplayName("不能审核商家账号")
    void cannotAuditMerchant() {
        User merchant = new User();
        merchant.setId(TARGET);
        merchant.setUserType(UserType.MERCHANT);
        merchant.setAuditStatus(AuditStatus.APPROVED);
        when(userMapper.selectById(TARGET)).thenReturn(merchant);

        assertThatThrownBy(() -> service.audit(OPERATOR, TARGET, AuditAction.DISABLE, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只能操作群成员");
    }

    @Test
    @DisplayName("未知动作报参数错误，不改库")
    void unknownActionRejected() {
        User user = customer(AuditStatus.PENDING);
        when(userMapper.selectById(TARGET)).thenReturn(user);

        assertThatThrownBy(() -> service.audit(OPERATOR, TARGET, "activate", null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("未知的审核动作");

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("有订单的用户不能删，只能停用")
    void cannotDeleteUserWithOrders() {
        User user = customer(AuditStatus.APPROVED);
        when(userMapper.selectById(TARGET)).thenReturn(user);
        when(orderMapper.selectCount(any())).thenReturn(2L);

        assertThatThrownBy(() -> service.delete(OPERATOR, TARGET))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("2 笔订单");

        // 拒删时不能动任何数据：用户和地址都得原样留着
        verify(userMapper, never()).deleteById(anyLong());
        verify(addressMapper, never()).delete(any());
    }

    @Test
    @DisplayName("无订单时一并删掉用户与名下地址")
    void deleteRemovesUserAndAddresses() {
        User user = customer(AuditStatus.REJECTED);
        when(userMapper.selectById(TARGET)).thenReturn(user);
        when(orderMapper.selectCount(any())).thenReturn(0L);
        when(addressMapper.delete(any())).thenReturn(3);

        int removed = service.delete(OPERATOR, TARGET);

        assertThat(removed).as("返回连带删除的地址条数").isEqualTo(3);
        verify(userMapper).deleteById(TARGET);
    }

    @Test
    @DisplayName("商家账号即使直接调接口也删不掉")
    void cannotDeleteMerchant() {
        User merchant = new User();
        merchant.setId(TARGET);
        merchant.setUserType(UserType.MERCHANT);
        when(userMapper.selectById(TARGET)).thenReturn(merchant);

        assertThatThrownBy(() -> service.delete(OPERATOR, TARGET))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只能操作群成员");

        verify(userMapper, never()).deleteById(anyLong());
    }

    private static User customer(String auditStatus) {
        User user = new User();
        user.setId(TARGET);
        user.setUserType(UserType.CUSTOMER);
        user.setAuditStatus(auditStatus);
        // 审核前置要求先填昵称；测「没昵称」的用例自己清空
        user.setNickName("张三");
        return user;
    }
}
