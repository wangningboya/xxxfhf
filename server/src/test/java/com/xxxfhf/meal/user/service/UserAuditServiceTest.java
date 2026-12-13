package com.xxxfhf.meal.user.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.update.Update;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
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
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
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

    /**
     * 纯单测里没有 MyBatis 上下文，lambda 列引用（{@code User::getPasswordHash} 这类）需要先建表信息，
     * 否则「踢出商家」那条条件更新会抛 can not find lambda cache。
     */
    @BeforeAll
    static void initTableInfo() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), User.class);
    }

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

    /* ==================== 踢出商家（v3.115） ==================== */

    @Test
    @DisplayName("踢出商家：四样后台身份在一条 SQL 里显式清空，不等 NOT_NULL 策略去猜")
    void demoteClearsBackendIdentity() {
        User merchant = merchant("openid-abc");
        when(userMapper.selectById(TARGET)).thenReturn(merchant);

        service.demote(OPERATOR, TARGET);

        ArgumentCaptor<Wrapper<User>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(userMapper).update(isNull(), captor.capture());
        // SET 段在 getSqlSet() 上，getSqlSegment() 只有 WHERE
        LambdaUpdateWrapper<User> update = (LambdaUpdateWrapper<User>) captor.getValue();
        assertThat(update.getSqlSet())
                .as("用 updateById 写实体的话，null 会被 NOT_NULL 策略跳过，密码还在、后台照样登得进")
                .contains("user_type=", "username=", "password_hash=", "role_ids=",
                        "lock_until=", "login_fail_count=", "audit_status=", "reject_reason=");
        assertThat(update.getSqlSet())
                .as("role_ids 是 JSON 列，wrapper 的 set 不认实体上的 typeHandler；"
                        + "漏了映射串就被驱动按 binary 传，MySQL 当场报 "
                        + "Cannot create a JSON value from a string with CHARACTER SET 'binary'")
                .containsPattern("role_ids=#\\{[^}]*typeHandler=com\\.baomidou\\.mybatisplus\\.extension"
                        + "\\.handlers\\.Jackson3TypeHandler");
        assertThat(update.getParamNameValuePairs().values())
                .as("降级后的身份必须是顾客，不然他从本页签消失却还进得去后台")
                .contains(UserType.CUSTOMER);
    }

    @Test
    @DisplayName("踢出商家不动令牌版本：他还要用同一个令牌当顾客下单")
    void demoteKeepsTokenVersion() {
        User merchant = merchant("openid-abc");
        when(userMapper.selectById(TARGET)).thenReturn(merchant);

        service.demote(OPERATOR, TARGET);

        ArgumentCaptor<Wrapper<User>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(userMapper).update(isNull(), captor.capture());
        String sqlSet = ((Update<?, ?>) captor.getValue()).getSqlSet();
        assertThat(sqlSet)
                .as("+1 会把他丢回登录流程，看着像「账号被删了」；后台权限本来就靠拦截器每次读库失效")
                .doesNotContain("token_version");
    }

    @Test
    @DisplayName("踢出商家必须留痕：动作码 user.demote，摘要带原后台账号")
    void demoteWritesAuditLog() {
        User merchant = merchant("openid-abc");
        when(userMapper.selectById(TARGET)).thenReturn(merchant);

        service.demote(OPERATOR, TARGET);

        ArgumentCaptor<String> summary = ArgumentCaptor.forClass(String.class);
        verify(auditService).record(
                org.mockito.ArgumentMatchers.eq(AuditActions.TABLE_USER),
                org.mockito.ArgumentMatchers.eq(TARGET),
                org.mockito.ArgumentMatchers.eq(AuditActions.USER_DEMOTE),
                summary.capture());
        assertThat(summary.getValue())
                .as("事后要能看出当时踢的是哪个后台账号、几个角色")
                .contains("踢出商家", "boss", "密码与角色清空");
    }

    @Test
    @DisplayName("不能踢自己：与「分配角色」防自锁同一口径")
    void cannotDemoteSelf() {
        assertThatThrownBy(() -> service.demote(OPERATOR, OPERATOR))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能踢出自己");

        verify(userMapper, never()).update(isNull(), any());
    }

    @Test
    @DisplayName("没有微信身份的账号拒踢：踢完既不能微信登录、也没有后台密码")
    void cannotDemoteWithoutOpenid() {
        when(userMapper.selectById(TARGET)).thenReturn(merchant(" "));

        assertThatThrownBy(() -> service.demote(OPERATOR, TARGET))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("没有微信身份");

        verify(userMapper, never()).update(isNull(), any());
    }

    @Test
    @DisplayName("顾客账号不能「踢出商家」：降级的对象只能是商家")
    void cannotDemoteCustomer() {
        when(userMapper.selectById(TARGET)).thenReturn(customer(AuditStatus.APPROVED));

        assertThatThrownBy(() -> service.demote(OPERATOR, TARGET))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只有商家账号");

        verify(userMapper, never()).update(isNull(), any());
    }

    @Test
    @DisplayName("已注销的账号不能指定为商家：它也是 customer，不显式拦就会被升级成后台账号")
    void cannotPromoteDeleted() {
        when(userMapper.selectById(TARGET)).thenReturn(customer(AuditStatus.DELETED));

        assertThatThrownBy(() -> service.promote(OPERATOR, TARGET, "boss", "123456", List.of(7L)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已注销");

        verify(userMapper, never()).updateById(any(User.class));
    }

    @Test
    @DisplayName("列表「全部状态」排除已注销：要看必须显式筛，排序也把它放最后")
    void listExcludesDeletedByDefault() {
        when(userMapper.selectPage(any(), any())).thenReturn(new Page<>(1, 20));

        service.list(null, null, 1, 20);

        ArgumentCaptor<Wrapper<User>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(userMapper).selectPage(any(), captor.capture());
        String where = captor.getValue().getSqlSegment();
        assertThat(where)
                .as("不排除的话，注销过的人仍会出现在默认列表里——用户反馈的就是这个")
                .contains("audit_status <>");
        assertThat(where)
                .as("排序末尾必须有 deleted，否则已注销会插在「已通过」前面")
                .contains("'deleted'");
    }

    @Test
    @DisplayName("显式筛「已注销」时不能再排除它，否则永远查不到")
    void listCanFilterDeletedExplicitly() {
        when(userMapper.selectPage(any(), any())).thenReturn(new Page<>(1, 20));

        service.list(AuditStatus.DELETED, null, 1, 20);

        ArgumentCaptor<Wrapper<User>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(userMapper).selectPage(any(), captor.capture());
        assertThat(captor.getValue().getSqlSegment())
                .as("筛已注销还带排除条件，这个页签永远是空的")
                .doesNotContain("<>");
        assertThat(((LambdaQueryWrapper<User>) captor.getValue()).getParamNameValuePairs().values())
                .contains(AuditStatus.DELETED);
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

    /** 商家账号：账密登录、有后台角色、绑了微信（openid 有值才允许踢） */
    private static User merchant(String openid) {
        User user = new User();
        user.setId(TARGET);
        user.setUserType(UserType.MERCHANT);
        user.setUsername("boss");
        user.setPasswordHash("$2a$10$abcdefghijklmnopqrstuv");
        user.setRoleIds(List.of(7L));
        user.setAuditStatus(AuditStatus.APPROVED);
        user.setOpenid(openid);
        return user;
    }
}
