package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.CouponStatus;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.GrantType;
import com.xxxfhf.meal.coupon.domain.ScopeType;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import com.xxxfhf.meal.coupon.domain.ValidType;
import com.xxxfhf.meal.coupon.mapper.CouponMapper;
import com.xxxfhf.meal.coupon.mapper.UserCouponMapper;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.message.domain.NoticeType;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.user.domain.AuditStatus;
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
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.xxxfhf.meal.order.mapper.OrderMapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 手动发券与撤回的规则（优惠券需求 3.1 / 3.2 / 3.5）。
 *
 * <p>这一层的每条规则对应一个「商家会在群里问」的场景，所以错误信息本身就是需求：
 * <ul>
 *   <li>草稿 / 已停发的券不能发 —— 提示里要说清「怎么才能发」；</li>
 *   <li>发行总量不够时<b>整批拒绝</b>，不做部分发放 —— 部分发放没法对账；</li>
 *   <li>同批同人重复发只落一行，且<b>要把总量还回去</b>，否则双击一次就白吃额度；</li>
 *   <li>撤回原因必填、只有未使用可撤回。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CouponServiceGrantTest {

    @Mock
    private CouponMapper couponMapper;
    @Mock
    private UserCouponMapper userCouponMapper;
    @Mock
    private UserMapper userMapper;
    @Mock
    private DictService dictService;
    @Mock
    private AuditService auditService;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private MessageService messageService;

    private CouponService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Coupon.class);
        TableInfoHelper.initTableInfo(assistant, UserCoupon.class);
    }

    @BeforeEach
    void setUp() {
        service = new CouponService(couponMapper, userCouponMapper, userMapper,
                orderMapper, dictService, auditService, messageService);
        // 默认：总量占位成功、每人手里 0 张、字典查得到
        lenient().when(userCouponMapper.occupyIssueQty(anyLong(), anyInt())).thenReturn(1);
        lenient().when(userCouponMapper.selectCount(any())).thenReturn(0L);
        lenient().when(userCouponMapper.insert(any(UserCoupon.class))).thenReturn(1);
        lenient().when(dictService.label(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
    }

    /* ==================== 造数据 ==================== */

    private static Coupon coupon(String status, int totalQty, int perUserLimit) {
        Coupon coupon = new Coupon();
        coupon.setId(7L);
        coupon.setName("满 20 减 3");
        coupon.setDeductionMode(DeductionMode.AMOUNT);
        coupon.setThresholdAmount(2000);
        coupon.setDiscountAmount(300);
        coupon.setScopeType(ScopeType.ALL);
        coupon.setTotalQty(totalQty);
        coupon.setIssuedQty(0);
        coupon.setPerUserLimit(perUserLimit);
        coupon.setValidType(ValidType.RELATIVE);
        coupon.setValidDays(7);
        coupon.setGrantType(GrantType.MANUAL);
        coupon.setStatus(status);
        return coupon;
    }

    private static User user(long id, String auditStatus) {
        User user = new User();
        user.setId(id);
        user.setNickName("用户" + id);
        user.setAuditStatus(auditStatus);
        return user;
    }

    private void givenCoupon(Coupon coupon) {
        when(couponMapper.selectById(coupon.getId())).thenReturn(coupon);
    }

    private void givenUser(long id, String auditStatus) {
        when(userMapper.selectById(id)).thenReturn(user(id, auditStatus));
    }

    private List<UserCoupon> captureInserted(int expected) {
        ArgumentCaptor<UserCoupon> captor = ArgumentCaptor.forClass(UserCoupon.class);
        verify(userCouponMapper, times(expected)).insert(captor.capture());
        return captor.getAllValues();
    }

    /* ==================== 发放入口 ==================== */

    @Test
    @DisplayName("草稿券不能发：提示要先启用，而不是一句「操作失败」")
    void draftCannotBeGranted() {
        givenCoupon(coupon(CouponStatus.DRAFT, 100, 1));

        assertThatThrownBy(() -> service.grant(1L, 7L, List.of(11L), null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("草稿")
                .hasMessageContaining("启用");
    }

    @Test
    @DisplayName("已停发的券不能发，但措辞要说明「已发出去的不受影响」")
    void stoppedCannotBeGranted() {
        givenCoupon(coupon(CouponStatus.STOPPED, 100, 1));

        assertThatThrownBy(() -> service.grant(1L, 7L, List.of(11L), null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("停发")
                .hasMessageContaining("不受影响");
    }

    @Test
    @DisplayName("一次最多 200 人：超了直接拒，不静默截断")
    void tooManyUsersRejected() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        List<Long> users = new java.util.ArrayList<>();
        for (long id = 1; id <= CouponService.MAX_GRANT_USERS + 1; id++) {
            users.add(id);
        }

        assertThatThrownBy(() -> service.grant(1L, 7L, users, null))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("200");
        verify(userCouponMapper, never()).occupyIssueQty(anyLong(), anyInt());
    }

    /* ==================== 逐人校验 ==================== */

    @Test
    @DisplayName("待审核用户跳过并列出名单，已通过的正常发")
    void pendingUsersAreSkippedWithReason() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);
        givenUser(12L, AuditStatus.PENDING);

        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L, 12L), "B1");

        assertThat(result.granted()).isEqualTo(1);
        assertThat(result.skipped()).isEqualTo(1);
        // 「待审核」这三个字必须出现：否则商家只会看到「跳过 1 人」，然后去群里一个个问
        assertThat(result.skippedDetail()).anyMatch(name -> name.contains("待审核"));
        assertThat(captureInserted(1).get(0).getUserId()).isEqualTo(11L);
    }

    @Test
    @DisplayName("每人限领：已持有 1 张、限领 1 张时跳过，不发第二张")
    void perUserLimitBlocks() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);
        when(userCouponMapper.selectCount(any())).thenReturn(1L);

        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L), "B1");

        assertThat(result.granted()).isZero();
        assertThat(result.skippedDetail()).anyMatch(name -> name.contains("每人限领"));
        verify(userCouponMapper, never()).occupyIssueQty(anyLong(), anyInt());
    }

    @Test
    @DisplayName("每人限领 0 表示不限：已持有 9 张也照发")
    void zeroLimitMeansUnlimited() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 0));
        givenUser(11L, AuditStatus.APPROVED);
        when(userCouponMapper.selectCount(any())).thenReturn(9L);

        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L), "B1");

        assertThat(result.granted()).isEqualTo(1);
    }

    @Test
    @DisplayName("同一个用户勾两次只算一个人：不去重会先占两份总量")
    void duplicateUserIdsCollapse() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);

        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L, 11L), "B1");

        assertThat(result.granted()).isEqualTo(1);
        verify(userCouponMapper).occupyIssueQty(7L, 1);
    }

    /* ==================== 发行总量 ==================== */

    @Test
    @DisplayName("总量不够整批拒绝，提示里给出「总量 / 已发 / 本次要发」三个数")
    void totalQtyShortageRejectsWholeBatch() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 100, 1);
        coupon.setIssuedQty(98);
        givenCoupon(coupon);
        givenUser(11L, AuditStatus.APPROVED);
        givenUser(12L, AuditStatus.APPROVED);
        givenUser(13L, AuditStatus.APPROVED);
        when(userCouponMapper.occupyIssueQty(anyLong(), anyInt())).thenReturn(0);

        assertThatThrownBy(() -> service.grant(1L, 7L, List.of(11L, 12L, 13L), "B1"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("100")
                .hasMessageContaining("98")
                .hasMessageContaining("3");
        // 一张都没落库：不做部分发放
        verify(userCouponMapper, never()).insert(any(UserCoupon.class));
    }

    @Test
    @DisplayName("撞幂等键（同批同人已发过）计跳过，并把占用的总量还回去")
    void duplicateGrantReturnsQuota() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 0));
        givenUser(11L, AuditStatus.APPROVED);
        when(userCouponMapper.insert(any(UserCoupon.class)))
                .thenThrow(new DuplicateKeyException("uk_grant_key"));

        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L), "B1");

        assertThat(result.granted()).isZero();
        assertThat(result.skippedDetail()).anyMatch(name -> name.contains("这一批已经发过了"));
        // 不还回去的话，商家双击一次「发放」就白吃掉一份发行总量
        verify(userCouponMapper).giveBackIssueQty(7L, 1);
    }

    /* ==================== 落库内容 ==================== */

    @Test
    @DisplayName("幂等键前缀是 manual：来源由发起者决定，与模板的发放方式无关")
    void grantKeyUsesManualPrefix() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);

        service.grant(5L, 7L, List.of(11L), "B1");

        UserCoupon item = captureInserted(1).get(0);
        assertThat(item.getGrantKey()).isEqualTo("manual:7:B1:11");
        assertThat(item.getBatchNo()).isEqualTo("B1");
        // operator_id 就是「谁发的」：非 0 = 商家，将来系统自动发才是 0
        assertThat(item.getOperatorId()).isEqualTo(5L);
        assertThat(item.getStatus()).isEqualTo(CouponState.UNUSED);
        assertThat(item.getReleasedCount()).isZero();
    }

    @Test
    @DisplayName("延迟生效券落库：start_at 与 expire_at 都写死，两者相差正好 N 天")
    void grantWritesStartAndExpireForDelayedCoupon() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setValidDays(5);
        coupon.setDelayDays(2);
        givenCoupon(coupon);
        givenUser(11L, AuditStatus.APPROVED);

        service.grant(5L, 7L, List.of(11L), "B1");

        UserCoupon item = captureInserted(1).get(0);
        assertThat(item.getStartAt()).isEqualTo(item.getReceivedAt().plusDays(2));
        assertThat(item.getExpireAt()).isEqualTo(item.getStartAt().plusDays(5));
        // 终点不能是「领取 + 5」：那会让用户少 2 天，而账面上看不出任何异常
        assertThat(item.getExpireAt()).isNotEqualTo(item.getReceivedAt().plusDays(5));
    }

    @Test
    @DisplayName("相对期券（不延迟）：生效 = 领取时刻，到期 = 领取时刻 + N 天（不按自然日切）")
    void relativeCouponExpireIsDurationBased() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        LocalDateTime received = LocalDateTime.of(2026, 12, 1, 23, 0);

        assertThat(service.startAtOf(coupon, received)).isEqualTo(received);
        assertThat(service.expireAtOf(coupon, received))
                .isEqualTo(received.plusDays(7));
    }

    @Test
    @DisplayName("延迟生效：生效 = 领取 + D 天，到期 = **生效** + N 天（延迟不吃可用时长）")
    void delayedCouponKeepsFullDuration() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setValidDays(5);
        coupon.setDelayDays(2);
        LocalDateTime received = LocalDateTime.of(2026, 12, 8, 14, 0);

        assertThat(service.startAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 10, 14, 0));
        // 若写成「领取 + N」，这里会是 12-13，用户只拿到 3 天
        assertThat(service.expireAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 15, 14, 0));
    }

    @Test
    @DisplayName("固定期券的到期时刻 = 结束日当天 23:59:59，几点领都一样")
    void fixedCouponExpireIsEndOfDay() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setValidType(ValidType.FIXED);
        coupon.setValidStart(LocalDate.of(2026, 12, 1));
        coupon.setValidEnd(LocalDate.of(2026, 12, 12));

        assertThat(service.expireAtOf(coupon, LocalDateTime.of(2026, 12, 5, 9, 0)))
                .isEqualTo(LocalDateTime.of(2026, 12, 12, 23, 59, 59));
    }

    /* ==================== 发券通知 ==================== */

    @Test
    @DisplayName("发券成功后给每个收券人写一条站内消息，正文写清券名、减免与日期段")
    void grantNotifiesEachRecipient() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);
        givenUser(12L, AuditStatus.APPROVED);

        service.grant(5L, 7L, List.of(11L, 12L), "B1");

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService, times(2)).recordToUser(anyLong(),
                eq(NoticeType.COUPON_GRANTED), eq("收到一张优惠券"), content.capture());
        assertThat(content.getAllValues()).allSatisfy(text -> assertThat(text)
                .contains("满 20 减 3")
                .contains("减 ¥3")
                .contains("可用"));
        // 逐人各一条，不是一条群发
        verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_GRANTED),
                anyString(), anyString());
        verify(messageService).recordToUser(eq(12L), eq(NoticeType.COUPON_GRANTED),
                anyString(), anyString());
    }

    @Test
    @DisplayName("被跳过的人收不到通知：没拿到券就别说「你有一张券」")
    void skippedUsersAreNotNotified() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);
        givenUser(12L, AuditStatus.PENDING);

        service.grant(5L, 7L, List.of(11L, 12L), "B1");

        verify(messageService).recordToUser(eq(11L), any(), anyString(), anyString());
        verify(messageService, never()).recordToUser(eq(12L), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("双击提交（撞幂等键）不发第二条：券没多一张，消息也不该多一条")
    void duplicatedGrantNotifiesNothing() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 0));
        givenUser(11L, AuditStatus.APPROVED);
        when(userCouponMapper.insert(any(UserCoupon.class)))
                .thenThrow(new DuplicateKeyException("uk_grant_key"));

        service.grant(5L, 7L, List.of(11L), "B1");

        verify(messageService, never()).recordToUser(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("通知写在事务提交之后：提交前一条都不写，提交后才落")
    void messageIsWrittenOnlyAfterCommit() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);

        TransactionSynchronizationManager.initSynchronization();
        try {
            service.grant(5L, 7L, List.of(11L), "B1");
            // 此刻券还没提交：若这里已经写消息，回滚时用户手机上就留下一条「你有一张券」
            verify(messageService, never()).recordToUser(anyLong(), any(), anyString(), anyString());

            TransactionSynchronizationManager.getSynchronizations()
                    .forEach(TransactionSynchronization::afterCommit);

            verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_GRANTED),
                    anyString(), anyString());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    @DisplayName("延迟生效的券：正文写「X 起可用」，否则用户当天收到就去下单、被拦在门外")
    void delayedCouponMessageSaysNotYetAvailable() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setValidDays(5);
        coupon.setDelayDays(2);
        givenCoupon(coupon);
        givenUser(11L, AuditStatus.APPROVED);

        service.grant(5L, 7L, List.of(11L), "B1");

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_GRANTED),
                anyString(), content.capture());
        assertThat(content.getValue())
                .contains("起可用")
                .contains("有效期到")
                // 只写区间会让用户以为现在就能用
                .doesNotContain(" 至 ");
    }

    @Test
    @DisplayName("已生效的券写区间「A 至 B 可用」，不写成「A 起可用」")
    void effectiveCouponMessageUsesRange() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));
        givenUser(11L, AuditStatus.APPROVED);

        service.grant(5L, 7L, List.of(11L), "B1");

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_GRANTED),
                anyString(), content.capture());
        assertThat(content.getValue()).contains(" 至 ").contains(" 可用").doesNotContain("起可用");
    }

    /* ==================== 撤回 ==================== */

    @Test
    @DisplayName("撤回原因必填，且说明「内部可见，不会发给用户」")
    void revokeNeedsReason() {
        assertThatThrownBy(() -> service.revoke(1L, 99L, "  "))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("原因")
                .hasMessageContaining("不会发给用户");
    }

    @Test
    @DisplayName("使用中的券不能撤回：提示要说明为什么、什么时候能撤")
    void revokeLockedIsRejected() {
        UserCoupon item = new UserCoupon();
        item.setId(99L);
        item.setCouponId(7L);
        item.setUserId(11L);
        item.setStatus(CouponState.LOCKED);
        when(userCouponMapper.selectById(99L)).thenReturn(item);
        when(userCouponMapper.revokeUnused(99L, 1L, "发错了")).thenReturn(0);

        assertThatThrownBy(() -> service.revoke(1L, 99L, "发错了"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("占用")
                .hasMessageContaining("取消后才能撤回");
    }

    @Test
    @DisplayName("撤回成功：状态置 REVOKED 并归还 1 份发行总量")
    void revokeReturnsQuota() {
        UserCoupon item = new UserCoupon();
        item.setId(99L);
        item.setCouponId(7L);
        item.setUserId(11L);
        item.setStatus(CouponState.UNUSED);
        when(userCouponMapper.selectById(99L)).thenReturn(item);
        when(userCouponMapper.revokeUnused(99L, 1L, "发错了")).thenReturn(1);
        when(couponMapper.selectById(7L)).thenReturn(coupon(CouponStatus.ACTIVE, 100, 1));

        service.revoke(1L, 99L, "发错了");

        verify(userCouponMapper).giveBackIssueQty(7L, 1);
    }

    /* ==================== 券面校验 ==================== */

    private CouponService.SaveCommand amountCmd() {
        return new CouponService.SaveCommand("满 20 减 3", DeductionMode.AMOUNT, 2000,
                300, null, null, ScopeType.ALL, null, 100, 1,
                ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);
    }

    @Test
    @DisplayName("新建即草稿：草稿能存半成品，但券面基础校验必须过")
    void createStartsAsDraft() {
        CouponService.CouponView view = service.create(1L, amountCmd());

        assertThat(view.status()).isEqualTo(CouponStatus.DRAFT);
        assertThat(view.issuedQty()).isZero();
    }

    @Test
    @DisplayName("满减券必须填减免金额")
    void amountCouponNeedsDiscount() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("空券",
                DeductionMode.AMOUNT, 2000, null, null, null, ScopeType.ALL, null,
                0, 0, ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.create(1L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("减免金额");
    }

    @Test
    @DisplayName("折扣率填 100 报错：90 表示 9 折，100 折等于没打折")
    void discountPercentOutOfRange() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("9 折",
                DeductionMode.RATE, 0, null, 100, null, ScopeType.ALL, null,
                0, 0, ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.create(1L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("1~99");
    }

    @Test
    @DisplayName("固定额券会把折扣率与封顶清掉：留着它们会让「按哪个算」变成猜谜")
    void amountCouponClearsRateFields() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("满 20 减 3",
                DeductionMode.AMOUNT, 2000, 300, 90, 500, ScopeType.ALL, null,
                0, 0, ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);

        CouponService.CouponView view = service.create(1L, cmd);

        assertThat(view.discountPercent()).isNull();
        assertThat(view.maxDiscountAmount()).isNull();
        assertThat(view.discountAmount()).isEqualTo(300);
    }

    @Test
    @DisplayName("指定分类但一个都没勾：报错，不是存一张「谁也减不了」的券")
    void categoryScopeNeedsValues() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("盒饭券",
                DeductionMode.AMOUNT, 2000, 300, null, null, ScopeType.CATEGORY, "  ",
                0, 0, ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.create(1L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("至少勾一个分类");
    }

    @Test
    @DisplayName("分类存值在字典里不存在：直接拒，别让脏值流进订单抵扣链路")
    void unknownCategoryRejected() {
        when(dictService.label("combo_category", "ghost", CouponServiceTestSupport.MISSING))
                .thenReturn(CouponServiceTestSupport.MISSING);
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("盒饭券",
                DeductionMode.AMOUNT, 2000, 300, null, null, ScopeType.CATEGORY, "ghost",
                0, 0, ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.create(1L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("ghost");
    }

    @Test
    @DisplayName("固定有效期结束日已过：发出去就是过期的，直接拒")
    void fixedValidityInPastRejected() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("过期券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDate.now().minusDays(10),
                LocalDate.now().minusDays(1), null, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.create(1L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已经过去");
    }

    @Test
    @DisplayName("延迟天数只能在 0~365：负数与 366 都拒，不静默截断")
    void delayDaysOutOfRange() {
        CouponService.SaveCommand negative = new CouponService.SaveCommand("延迟券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.RELATIVE, null, null, 7, -1, GrantType.MANUAL, null);
        assertThatThrownBy(() -> service.create(1L, negative))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0~365");

        CouponService.SaveCommand tooLong = new CouponService.SaveCommand("延迟券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.RELATIVE, null, null, 7, 366, GrantType.MANUAL, null);
        assertThatThrownBy(() -> service.create(1L, tooLong))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("0~365");
    }

    @Test
    @DisplayName("固定期券的延迟天数被归零：起点只能是 valid_start，不允许两个答案")
    void fixedCouponClearsDelay() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("春节券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDate.now(), LocalDate.now().plusDays(10), null,
                3, GrantType.MANUAL, null);

        CouponService.CouponView view = service.create(1L, cmd);

        assertThat(view.delayDays()).isZero();
    }

    @Test
    @DisplayName("不传延迟天数（v1.92 的调用方）：按 0 处理，不 400")
    void missingDelayMeansImmediate() {
        CouponService.CouponView view = service.create(1L, amountCmd());

        assertThat(view.delayDays()).isZero();
        assertThat(view.validRangeText()).isEqualTo("领取后 7 天内有效");
    }

    @Test
    @DisplayName("已发过券的模板不许改券面参数：改了等于把用户手上那张券的金额也改了")
    void issuedCouponFaceIsFrozen() {
        Coupon existing = coupon(CouponStatus.ACTIVE, 100, 1);
        when(couponMapper.selectById(7L)).thenReturn(existing);
        when(userCouponMapper.selectCount(any())).thenReturn(5L);

        CouponService.SaveCommand changed = new CouponService.SaveCommand("满 20 减 5",
                DeductionMode.AMOUNT, 2000, 500, null, null, ScopeType.ALL, null,
                100, 1, ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.update(1L, 7L, changed))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("减免值")
                .hasMessageContaining("新建一张");
    }

    @Test
    @DisplayName("已发过券仍可改名与加总量：只影响展示与以后的新发放")
    void nameAndTotalQtyAreStillEditable() {
        Coupon existing = coupon(CouponStatus.ACTIVE, 100, 1);
        when(couponMapper.selectById(7L)).thenReturn(existing);
        when(userCouponMapper.selectCount(any())).thenReturn(5L);

        CouponService.SaveCommand renamed = new CouponService.SaveCommand("满 20 减 3（补发）",
                DeductionMode.AMOUNT, 2000, 300, null, null, ScopeType.ALL, null,
                200, 1, ValidType.RELATIVE, null, null, 7, GrantType.MANUAL, null);

        CouponService.CouponView view = service.update(1L, 7L, renamed);

        assertThat(view.name()).isEqualTo("满 20 减 3（补发）");
        assertThat(view.totalQty()).isEqualTo(200);
    }

    /* ==================== 边界与状态机（v2.00 补齐） ==================== */

    @Test
    @DisplayName("选了但一行都没选中（[null, null]）：报「请选择用户」，不能返回「成功 0 张」")
    void nullOnlyUserIdsRejected() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 1));

        assertThatThrownBy(() -> service.grant(1L, 7L,
                java.util.Arrays.asList((Long) null, (Long) null), "B1"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("请选择要发放的用户");
        // 走到「成功 0 张」的话，商家以为发完了，群里一张券都没有
        verify(userCouponMapper, never()).occupyIssueQty(anyLong(), anyInt());
    }

    @Test
    @DisplayName("批次号边界：正好 32 字符放行，33 字符拒（列宽就是 32）")
    void batchNoBoundary() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 0));
        givenUser(11L, AuditStatus.APPROVED);

        String exactly32 = "B".repeat(32);
        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L), exactly32);
        assertThat(result.batchNo()).hasSize(32);

        assertThatThrownBy(() -> service.grant(1L, 7L, List.of(11L), "B".repeat(33)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("批次号过长");
    }

    @Test
    @DisplayName("发行总量恰好等于本次人数：可以发（不是「必须留余量」）")
    void totalQtyExactlyEqualsCount() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 2, 0));
        givenUser(11L, AuditStatus.APPROVED);
        givenUser(12L, AuditStatus.APPROVED);

        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L, 12L), "B1");

        assertThat(result.granted()).isEqualTo(2);
        verify(userCouponMapper).occupyIssueQty(7L, 2);
    }

    @Test
    @DisplayName("已持有「限领 − 1」张：还能再发一张（差一张才是边界）")
    void heldOneLessThanLimitStillGranted() {
        givenCoupon(coupon(CouponStatus.ACTIVE, 0, 2));
        givenUser(11L, AuditStatus.APPROVED);
        when(userCouponMapper.selectCount(any())).thenReturn(1L);

        CouponService.GrantResult result = service.grant(1L, 7L, List.of(11L), "B1");

        assertThat(result.granted()).isEqualTo(1);
    }

    @Test
    @DisplayName("结束日期就是今天：合法（当天 23:59:59 才到期），只有早于今天才算过去")
    void validEndTodayIsLegal() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("今天到期券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDate.now().minusDays(3), LocalDate.now(), null,
                0, GrantType.MANUAL, null);

        CouponService.CouponView view = service.create(1L, cmd);

        assertThat(view.validEnd()).isEqualTo(LocalDate.now());
    }

    @Test
    @DisplayName("单日券：开始日与结束日同一天，合法")
    void singleDayCouponIsLegal() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("单日券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDate.now(), LocalDate.now(), null,
                0, GrantType.MANUAL, null);

        assertThat(service.create(1L, cmd).validEnd()).isEqualTo(LocalDate.now());
    }

    @Test
    @DisplayName("结束日早于开始日：拒，别存一张永远用不了的券")
    void startAfterEndRejected() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("反着填",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDate.now().plusDays(5), LocalDate.now().plusDays(2),
                null, 0, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.create(1L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能早于");
    }

    @Test
    @DisplayName("有效天数边界：1 与 365 放行，0 与 366 拒")
    void validDaysBoundary() {
        assertThat(service.create(1L, relativeCmd(1)).validDays()).isEqualTo(1);
        assertThat(service.create(1L, relativeCmd(365)).validDays()).isEqualTo(365);

        assertThatThrownBy(() -> service.create(1L, relativeCmd(0)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~365");
        assertThatThrownBy(() -> service.create(1L, relativeCmd(366)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~365");
    }

    @Test
    @DisplayName("停发后可以再启用：启停是开关，不是单向闸门")
    void stoppedCanBeReactivated() {
        Coupon stopped = coupon(CouponStatus.STOPPED, 100, 1);
        when(couponMapper.selectById(7L)).thenReturn(stopped);

        CouponService.CouponView view = service.changeStatus(1L, 7L, "ACTIVE");

        assertThat(view.status()).isEqualTo(CouponStatus.ACTIVE);
    }

    @Test
    @DisplayName("草稿里的半成品启用时被拦：有效期没填全，发出去就是一张废券")
    void halfBakedDraftCannotBeActivated() {
        Coupon draft = coupon(CouponStatus.DRAFT, 100, 1);
        draft.setValidType(ValidType.FIXED);
        draft.setValidStart(null);
        draft.setValidEnd(null);
        when(couponMapper.selectById(7L)).thenReturn(draft);

        assertThatThrownBy(() -> service.changeStatus(1L, 7L, "ACTIVE"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("必须填起止日期");
    }

    @Test
    @DisplayName("撤回已使用的券：文案要说清当前是「已使用」，不是一句「操作失败」")
    void revokeUsedCouponExplainsStatus() {
        UserCoupon item = new UserCoupon();
        item.setId(99L);
        item.setCouponId(7L);
        item.setUserId(11L);
        item.setStatus(CouponState.USED);
        when(userCouponMapper.selectById(99L)).thenReturn(item);
        when(userCouponMapper.revokeUnused(99L, 1L, "发错了")).thenReturn(0);

        assertThatThrownBy(() -> service.revoke(1L, 99L, "发错了"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已使用")
                .hasMessageContaining("只有未使用");
    }

    @Test
    @DisplayName("重复撤回：第二次打不到行，报「只有未使用」，且不再还量")
    void revokeTwiceExplainsStatus() {
        UserCoupon item = new UserCoupon();
        item.setId(99L);
        item.setCouponId(7L);
        item.setUserId(11L);
        item.setStatus(CouponState.UNUSED);
        when(userCouponMapper.selectById(99L)).thenReturn(item);
        when(userCouponMapper.revokeUnused(99L, 1L, "发错了")).thenReturn(0);

        assertThatThrownBy(() -> service.revoke(1L, 99L, "发错了"))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("只有未使用");
        verify(userCouponMapper, never()).giveBackIssueQty(anyLong(), anyInt());
    }

    /** 相对期券，只关心有效天数 */
    private CouponService.SaveCommand relativeCmd(int validDays) {
        return new CouponService.SaveCommand("天数券", DeductionMode.AMOUNT, 0, 300,
                null, null, ScopeType.ALL, null, 0, 0, ValidType.RELATIVE,
                null, null, validDays, 0, GrantType.MANUAL, null);
    }

    /** 供上面那个用例传哨兵值；与实现里同一个常量 */
    private static final class CouponServiceTestSupport {
        private static final String MISSING = "__MISSING_DICT_ITEM__";
    }
}
