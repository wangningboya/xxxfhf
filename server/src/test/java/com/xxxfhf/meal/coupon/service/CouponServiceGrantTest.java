package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.coupon.domain.Coupon;
import com.xxxfhf.meal.coupon.domain.CouponState;
import com.xxxfhf.meal.coupon.domain.CouponStatus;
import com.xxxfhf.meal.coupon.domain.DeductionMode;
import com.xxxfhf.meal.coupon.domain.DurationUnit;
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
        coupon.setDurationValue(7);
        coupon.setDurationUnit(DurationUnit.DAY);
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
    @DisplayName("延迟生效券落库：start_at 落在领取日后第 D 天的 00:00，expire_at 是生效后第 N 天的 23:59:59")
    void grantWritesStartAndExpireForDelayedCoupon() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationValue(5);
        coupon.setDelayDays(2);
        givenCoupon(coupon);
        givenUser(11L, AuditStatus.APPROVED);

        service.grant(5L, 7L, List.of(11L), "B1");

        UserCoupon item = captureInserted(1).get(0);
        // 起点归零，不带领取时刻的时分秒 —— 卡片只写日期，判定就必须按日期
        assertThat(item.getStartAt())
                .isEqualTo(item.getReceivedAt().toLocalDate().plusDays(2).atStartOfDay());
        // 终点 = 起点 + 5 天 - 1 秒，正好 5 个自然日
        assertThat(item.getExpireAt()).isEqualTo(item.getStartAt().plusDays(5).minusSeconds(1));
        // 终点不能是「领取 + 5」：那会让用户少 2 天，而账面上看不出任何异常
        assertThat(item.getExpireAt()).isNotEqualTo(item.getReceivedAt().plusDays(5));
    }

    @Test
    @DisplayName("相对期券（不延迟）：生效 = 领取当天 00:00，到期 = 第 N 天的 23:59:59")
    void relativeCouponExpireIsEndOfDay() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        // 23:00 领的券：起点仍是**当天** 00:00，不是 23:00 —— 否则卡片写「今天生效」
        // 而用户在 22:00 下单会被拦，就是这次修的那个问题
        LocalDateTime received = LocalDateTime.of(2026, 12, 1, 23, 0);

        assertThat(service.startAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 1, 0, 0));
        assertThat(service.expireAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 7, 23, 59, 59));
    }

    @Test
    @DisplayName("延迟生效：生效 = 领取日 + D 天的 00:00，到期 = 生效后第 N 天的 23:59:59（延迟不吃可用时长）")
    void delayedCouponKeepsFullDuration() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationValue(5);
        coupon.setDelayDays(2);
        LocalDateTime received = LocalDateTime.of(2026, 12, 8, 14, 0);

        assertThat(service.startAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 10, 0, 0));
        // 若写成「领取 + N」，这里会是 12-13，用户只拿到 3 天
        // 12-10 到 12-14 是 5 个自然日，终点是 12-14 23:59:59
        assertThat(service.expireAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 14, 23, 59, 59));
    }

    @Test
    @DisplayName("边界：N = 1 时只有落地那一个自然日，终点是当天 23:59:59、不是次日 00:00")
    void singleDayCouponEndsSameDay() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationValue(1);
        coupon.setDelayDays(0);
        LocalDateTime received = LocalDateTime.of(2026, 12, 8, 20, 43);

        assertThat(service.startAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 8, 0, 0));
        // start + 1 天 = 12-09 00:00，减 1 秒才是 12-08 23:59:59。
        // 少了这个 minusSeconds，用户会白得一个零点的「一天」—— 而这一秒在库里看得见、界面上看不见
        assertThat(service.expireAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 8, 23, 59, 59));
    }

    @Test
    @DisplayName("边界：跨年发放，D = 1 时生效落在次年 01-01 00:00")
    void delayedCouponCrossesYear() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationValue(3);
        coupon.setDelayDays(1);

        assertThat(service.startAtOf(coupon, LocalDateTime.of(2026, 12, 31, 22, 0)))
                .isEqualTo(LocalDateTime.of(2027, 1, 1, 0, 0));
        assertThat(service.expireAtOf(coupon, LocalDateTime.of(2026, 12, 31, 22, 0)))
                .isEqualTo(LocalDateTime.of(2027, 1, 3, 23, 59, 59));
    }

    @Test
    @DisplayName("固定期券的到期时刻原样落 valid_end，几点领都一样")
    void fixedCouponExpireIsEndOfDay() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setValidType(ValidType.FIXED);
        coupon.setValidStart(LocalDateTime.of(2026, 12, 1, 0, 0, 0));
        coupon.setValidEnd(LocalDateTime.of(2026, 12, 12, 23, 59, 59));

        assertThat(service.expireAtOf(coupon, LocalDateTime.of(2026, 12, 5, 9, 0)))
                .isEqualTo(LocalDateTime.of(2026, 12, 12, 23, 59, 59));
    }

    /* ==================== 小时制（v3.110） ==================== */

    /**
     * 这一条是整个 v3.110 的**缺陷回归**：旧实现让 {@code HOUR} 也走
     * {@code atStartOfDay()}，于是下午领的「2 小时券」起点被抹成当天 00:00、
     * 终点成了当天 02:00 —— 发出来就已经过期。
     *
     * <p>断言 {@code start_at} 不是 00:00 是关键：只断言 {@code expire_at} 也能过，
     * 但「起点归零」这个根因就没被钉住，下次有人统一两条分支又会悄悄回来。
     */
    @Test
    @DisplayName("小时制：起点保留领取时刻到秒，终点 +N 小时，都不做自然日归零")
    void hourlyCouponKeepsReceiveTime() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationUnit(DurationUnit.HOUR);
        coupon.setDurationValue(2);
        coupon.setDelayDays(0);
        LocalDateTime received = LocalDateTime.of(2026, 12, 9, 15, 0, 0);

        assertThat(service.startAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 9, 15, 0, 0));
        assertThat(service.expireAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 9, 17, 0, 0));
        // 反面：当天 02:00 是「起点归零」那个 bug 的产物，绝不能出现
        assertThat(service.expireAtOf(coupon, received))
                .isNotEqualTo(LocalDateTime.of(2026, 12, 9, 2, 0, 0));
        // 反面：小时制不减 1 秒，否则「2 小时」变 1:59:59
        assertThat(service.expireAtOf(coupon, received))
                .isNotEqualTo(LocalDateTime.of(2026, 12, 9, 16, 59, 59));
    }

    @Test
    @DisplayName("小时制 + 延迟：起点 = 领取时刻 + D 天，仍保留时分秒")
    void hourlyCouponWithDelay() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationUnit(DurationUnit.HOUR);
        coupon.setDurationValue(2);
        coupon.setDelayDays(1);
        LocalDateTime received = LocalDateTime.of(2026, 12, 8, 15, 0, 0);

        assertThat(service.startAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 9, 15, 0, 0));
        assertThat(service.expireAtOf(coupon, received))
                .isEqualTo(LocalDateTime.of(2026, 12, 9, 17, 0, 0));
    }

    @Test
    @DisplayName("小时制：跨天不是「今天」，23:00 领 2 小时 → 次日 01:00 到期")
    void hourlyCouponCrossesMidnight() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationUnit(DurationUnit.HOUR);
        coupon.setDurationValue(2);
        coupon.setDelayDays(0);

        assertThat(service.expireAtOf(coupon, LocalDateTime.of(2026, 12, 9, 23, 0, 0)))
                .isEqualTo(LocalDateTime.of(2026, 12, 10, 1, 0, 0));
    }

    @Test
    @DisplayName("小时制：领取时刻带纳秒要截到秒，否则内存值与库值差几百毫秒")
    void hourlyCouponTruncatesNanos() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationUnit(DurationUnit.HOUR);
        coupon.setDurationValue(2);

        LocalDateTime start = service.startAtOf(coupon,
                LocalDateTime.of(2026, 12, 9, 15, 0, 0, 123_456_789));
        assertThat(start).isEqualTo(LocalDateTime.of(2026, 12, 9, 15, 0, 0));
        assertThat(start.getNano()).isZero();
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
        coupon.setDurationValue(5);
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

    @Test
    @DisplayName("小时券的正文必须带时分：只写「12-09 至 12-09 可用」，读者会当成全天可用")
    void hourlyCouponMessageKeepsTimeOfDay() {
        Coupon coupon = coupon(CouponStatus.ACTIVE, 0, 1);
        coupon.setDurationValue(2);
        coupon.setDurationUnit(DurationUnit.HOUR);
        givenCoupon(coupon);
        givenUser(11L, AuditStatus.APPROVED);

        service.grant(5L, 7L, List.of(11L), "B1");

        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(messageService).recordToUser(eq(11L), eq(NoticeType.COUPON_GRANTED),
                anyString(), content.capture());
        // 「MM-dd HH:mm 至 MM-dd HH:mm 可用」：起点是领取那一刻、终点是 +2 小时，
        // 两个时刻都不是 00:00 / 23:59:59，所以两头都要露到分。
        // 断言用正则而不是具体值：这里的时间来自真实时钟，钉死某个数只会变成一条时间炸弹
        assertThat(content.getValue())
                .containsPattern("\\d{2}-\\d{2} \\d{2}:\\d{2} 至 \\d{2}-\\d{2} \\d{2}:\\d{2}");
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
    @DisplayName("固定有效期结束时刻已过：发出去就是过期的，直接拒")
    void fixedValidityInPastRejected() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("过期券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDateTime.now().minusDays(10),
                LocalDateTime.now().minusDays(1), null, GrantType.MANUAL, null);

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
                0, 0, ValidType.FIXED, LocalDateTime.now(), LocalDateTime.now().plusDays(10), null,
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
    @DisplayName("结束时刻是今天的 23:59:59：合法，只有早于当前时刻才算过去")
    void validEndTodayIsLegal() {
        LocalDateTime end = LocalDate.now().atTime(23, 59, 59);
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("今天到期券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDate.now().minusDays(3).atStartOfDay(), end, null,
                0, GrantType.MANUAL, null);

        CouponService.CouponView view = service.create(1L, cmd);

        assertThat(view.validEnd()).isEqualTo(end);
    }

    @Test
    @DisplayName("单日券：同一天的 00:00:00 ~ 23:59:59，合法")
    void singleDayCouponIsLegal() {
        LocalDateTime start = LocalDate.now().atStartOfDay();
        LocalDateTime end = LocalDate.now().atTime(23, 59, 59);
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("单日券",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, start, end, null,
                0, GrantType.MANUAL, null);

        assertThat(service.create(1L, cmd).validEnd()).isEqualTo(end);
    }

    @Test
    @DisplayName("结束时刻早于开始时刻：拒，别存一张永远用不了的券")
    void startAfterEndRejected() {
        CouponService.SaveCommand cmd = new CouponService.SaveCommand("反着填",
                DeductionMode.AMOUNT, 0, 300, null, null, ScopeType.ALL, null,
                0, 0, ValidType.FIXED, LocalDateTime.now().plusDays(5), LocalDateTime.now().plusDays(2),
                null, 0, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.create(1L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("晚于");
    }

    @Test
    @DisplayName("编辑时把结束时刻改到过去：拒（之后发的券会立刻过期）")
    void editingEndIntoPastRejected() {
        Coupon existing = coupon(CouponStatus.ACTIVE, 100, 1);
        existing.setValidType(ValidType.FIXED);
        existing.setValidStart(LocalDateTime.now().plusDays(1));
        existing.setValidEnd(LocalDateTime.now().plusDays(10));
        when(couponMapper.selectById(7L)).thenReturn(existing);

        CouponService.SaveCommand cmd = new CouponService.SaveCommand("改成昨天",
                DeductionMode.AMOUNT, 2000, 300, null, null, ScopeType.ALL, null,
                100, 1, ValidType.FIXED, LocalDateTime.now().minusDays(5),
                LocalDateTime.now().minusDays(1), null, 0, GrantType.MANUAL, null);

        assertThatThrownBy(() -> service.update(1L, 7L, cmd))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("已经过去");
    }

    @Test
    @DisplayName("有效天数边界：1 与 365 放行，0 与 366 拒")
    void validDaysBoundary() {
        assertThat(service.create(1L, relativeCmd(1)).durationValue()).isEqualTo(1);
        assertThat(service.create(1L, relativeCmd(365)).durationValue()).isEqualTo(365);

        assertThatThrownBy(() -> service.create(1L, relativeCmd(0)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~365");
        assertThatThrownBy(() -> service.create(1L, relativeCmd(366)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~365");
    }

    @Test
    @DisplayName("有效小时数边界：1~168 放行，0 与 169 拒（上限比按天小，防手滑填 720）")
    void durationHoursBoundary() {
        assertThat(service.create(1L, hourCmd(1)).durationValue()).isEqualTo(1);
        assertThat(service.create(1L, hourCmd(168)).durationValue()).isEqualTo(168);

        assertThatThrownBy(() -> service.create(1L, hourCmd(0)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~168");
        assertThatThrownBy(() -> service.create(1L, hourCmd(169)))
                .isInstanceOf(BizException.class).hasMessageContaining("1~168");
    }

    @Test
    @DisplayName("小时制的上限不套用在按天上：按天仍可到 365")
    void hourLimitDoesNotLeakIntoDay() {
        assertThat(service.create(1L, relativeCmd(200)).durationValue()).isEqualTo(200);
    }

    @Test
    @DisplayName("单位不传按天：老调用方只知道「天」，数字不能被当成小时")
    void missingUnitMeansDay() {
        CouponService.CouponView view = service.create(1L, amountCmd());

        assertThat(view.durationUnit()).isEqualTo(DurationUnit.DAY);
        assertThat(view.validRangeText()).isEqualTo("领取后 7 天内有效");
    }

    @Test
    @DisplayName("小时制的有效期文案写「小时」，不能一律写「天」")
    void hourRangeTextSaysHours() {
        CouponService.CouponView view = service.create(1L, hourCmd(2));

        assertThat(view.validRangeText()).isEqualTo("领取后 2 小时内有效");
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
                .hasMessageContaining("必须填起止时刻");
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

    /** 小时制：18 参主构造器（显式给 unit） */
    private CouponService.SaveCommand hourCmd(int hours) {
        return new CouponService.SaveCommand("小时券", DeductionMode.AMOUNT, 0, 300,
                null, null, ScopeType.ALL, null, 0, 0, ValidType.RELATIVE,
                null, null, hours, DurationUnit.HOUR, 0, GrantType.MANUAL, null);
    }

    /** 供上面那个用例传哨兵值；与实现里同一个常量 */
    private static final class CouponServiceTestSupport {
        private static final String MISSING = "__MISSING_DICT_ITEM__";
    }
}
