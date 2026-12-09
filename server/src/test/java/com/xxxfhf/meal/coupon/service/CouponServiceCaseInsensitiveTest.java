package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.audit.service.AuditService;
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
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.order.mapper.OrderMapper;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 券的枚举取值与入参大小写。
 *
 * <p><b>券域枚举一律大写</b>（{@code AMOUNT} / {@code ACTIVE} / {@code RELATIVE} / {@code UNUSED}）。
 * 这与 {@code order.status}（{@code pending_accept} 这类小写）**不是同一套写法**，
 * 两个模块各定各的，别再统一 —— 已经来回改过一次，每次都要动库、动两端、动测试。
 *
 * <p><b>为什么必须钉这一条</b>：枚举列的值要跨三个地方对齐 —— 数据库、服务端常量、两个前端。
 * 只要有一处大小写不同，就有两种坏法，而且都不易发现：
 * <ul>
 *   <li><b>写接口直接 400</b>「减免方式取值不对」—— 至少还看得见；</li>
 *   <li><b>查接口静默返回空</b> —— {@code status = 'active'} 匹配不到库里的 {@code ACTIVE}，
 *       一行都查不出来，页面看起来像「还没有数据」，而实际上券都在。</li>
 * </ul>
 *
 * <p>更隐蔽的一种（真实发生过）：网页后台编辑一张券，单选组的值是 {@code amount}、
 * 接口给的是 {@code AMOUNT}，于是<b>一个都不选中</b>；有效期类型匹配不上还会走进
 * {@code v-else} 分支 —— 明明是「领取后 7 天」，页面上却只有两个空的「起止日期」，
 * 商家找不到填 N 天的地方。前端不报任何错。
 *
 * <p>所以这里钉两件事：<b>库里与接口只认一个写法（大写）</b>，
 * 以及<b>入口大小写都能收</b>（前端照旧写小写也不该 400）。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CouponServiceCaseInsensitiveTest {

    private static final long OPERATOR = 1L;
    private static final long COUPON_ID = 7L;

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
        // 字典按「存值即显示名」回，分类存在性校验才通得过
        lenient().when(dictService.label(anyString(), anyString(), anyString()))
                .thenAnswer(inv -> inv.getArgument(1));
        lenient().when(couponMapper.selectPage(any(), any())).thenReturn(new Page<>());
        lenient().when(userCouponMapper.selectPage(any(), any())).thenReturn(new Page<>());
    }

    /* ==================== 造数据 ==================== */

    private static Coupon existing(String status) {
        Coupon coupon = new Coupon();
        coupon.setId(COUPON_ID);
        coupon.setName("满 20 减 3");
        coupon.setDeductionMode(DeductionMode.AMOUNT);
        coupon.setThresholdAmount(2000);
        coupon.setDiscountAmount(300);
        coupon.setScopeType(ScopeType.ALL);
        coupon.setTotalQty(100);
        coupon.setIssuedQty(0);
        coupon.setPerUserLimit(1);
        coupon.setValidType(ValidType.RELATIVE);
        coupon.setDurationValue(7);
        coupon.setDurationUnit(DurationUnit.DAY);
        coupon.setGrantType(GrantType.MANUAL);
        coupon.setStatus(status);
        return coupon;
    }

    /* ==================== 取值本身 ==================== */

    @Test
    @DisplayName("枚举取值一律大写：库里、常量、接口出参只认这一种写法")
    void enumValuesAreUpperCase() {
        assertThat(DeductionMode.AMOUNT).isEqualTo("AMOUNT");
        assertThat(DeductionMode.RATE).isEqualTo("RATE");
        assertThat(ScopeType.ALL).isEqualTo("ALL");
        assertThat(ScopeType.CATEGORY).isEqualTo("CATEGORY");
        assertThat(ValidType.FIXED).isEqualTo("FIXED");
        assertThat(ValidType.RELATIVE).isEqualTo("RELATIVE");
        assertThat(GrantType.MANUAL).isEqualTo("MANUAL");
        assertThat(CouponStatus.DRAFT).isEqualTo("DRAFT");
        assertThat(CouponStatus.ACTIVE).isEqualTo("ACTIVE");
        assertThat(CouponStatus.STOPPED).isEqualTo("STOPPED");
        // 用户券五个态同理：核销明细页的状态页签直接拿它跟接口值比
        assertThat(CouponState.UNUSED).isEqualTo("UNUSED");
        assertThat(CouponState.LOCKED).isEqualTo("LOCKED");
        assertThat(CouponState.USED).isEqualTo("USED");
        assertThat(CouponState.EXPIRED).isEqualTo("EXPIRED");
        assertThat(CouponState.REVOKED).isEqualTo("REVOKED");
    }

    @Test
    @DisplayName("每个常量的值都等于常量名 —— 改值必须同时改名字，不可能悄悄写成小写")
    void valuesMatchConstantNames() {
        assertThat(DeductionMode.AMOUNT).isEqualTo("AMOUNT");
        assertThat(ScopeType.CATEGORY).isEqualTo("CATEGORY");
        assertThat(ValidType.RELATIVE).isEqualTo("RELATIVE");
        assertThat(CouponState.REVOKED).isEqualTo("REVOKED");
        // 上限：值不该含有小写字母（含 order_count 这种例外时，这里会立刻报出来）
        for (String value : new String[]{
                DeductionMode.AMOUNT, DeductionMode.RATE,
                ScopeType.ALL, ScopeType.CATEGORY,
                ValidType.FIXED, ValidType.RELATIVE,
                GrantType.MANUAL, GrantType.NEWBIE, GrantType.ORDER_COUNT,
                CouponStatus.DRAFT, CouponStatus.ACTIVE, CouponStatus.STOPPED,
                CouponState.UNUSED, CouponState.LOCKED, CouponState.USED,
                CouponState.EXPIRED, CouponState.REVOKED}) {
            assertThat(value).isEqualTo(value.toUpperCase());
        }
    }

    /* ==================== 写接口 ==================== */

    @Test
    @DisplayName("新建：前端传小写 amount/category/relative/manual，落库一律大写")
    void createNormalizesLowerCaseInput() {
        when(couponMapper.insert(any(Coupon.class))).thenReturn(1);
        CouponService.SaveCommand command = new CouponService.SaveCommand("满 20 减 3", "amount", 2000,
                300, null, null, "category", "bento", 100, 1, "relative", null, null, 7, "manual", "备注");

        service.create(OPERATOR, command);

        ArgumentCaptor<Coupon> captor = ArgumentCaptor.forClass(Coupon.class);
        verify(couponMapper).insert(captor.capture());
        Coupon saved = captor.getValue();
        assertThat(saved.getDeductionMode()).isEqualTo("AMOUNT");
        assertThat(saved.getScopeType()).isEqualTo("CATEGORY");
        assertThat(saved.getValidType()).isEqualTo("RELATIVE");
        assertThat(saved.getGrantType()).isEqualTo("MANUAL");
        // 新建一律草稿：启停是另一个动作，不该由「保存」顺手带过
        assertThat(saved.getStatus()).isEqualTo(CouponStatus.DRAFT);
    }

    @Test
    @DisplayName("启停：传小写 active 也能启用，出参是大写 ACTIVE")
    void changeStatusAcceptsLowerCase() {
        when(couponMapper.selectById(COUPON_ID)).thenReturn(existing(CouponStatus.DRAFT));

        CouponService.CouponView view = service.changeStatus(OPERATOR, COUPON_ID, "active");

        assertThat(view.status()).isEqualTo("ACTIVE");
        verify(couponMapper).updateById(any(Coupon.class));
    }

    /* ==================== 查接口 ==================== */

    @Test
    @DisplayName("列表：status 传小写 active，SQL 参数里是大写 ACTIVE —— 否则页面会静默空掉")
    void listNormalizesStatusFilter() {
        service.list("active", null, 1, 20);

        String sql = captureCouponWrapper();
        assertThat(sql).contains("status");
        // 断言参数是大写：小写会精确匹配不上库里的值，且**不报错**
        assertThat(sql).contains("ACTIVE");
        assertThat(sql).doesNotContain("'active'");
    }

    @Test
    @DisplayName("券流水：status 传小写 unused，SQL 参数里是大写 UNUSED")
    void recordsNormalizeStatusFilter() {
        service.records(COUPON_ID, "unused", null, null, 1, 20);

        ArgumentCaptor<AbstractWrapper> captor = ArgumentCaptor.forClass(AbstractWrapper.class);
        verify(userCouponMapper).selectPage(any(), captor.capture());
        AbstractWrapper<?, ?, ?> wrapper = captor.getValue();
        // 先 getSqlSegment 再读参数表：MP 的 in/eq 参数是懒填充的
        String sql = wrapper.getSqlSegment() + " " + wrapper.getParamNameValuePairs();
        assertThat(sql).contains("UNUSED");
        assertThat(sql).doesNotContain("'unused'");
    }

    private String captureCouponWrapper() {
        ArgumentCaptor<AbstractWrapper> captor = ArgumentCaptor.forClass(AbstractWrapper.class);
        verify(couponMapper).selectPage(any(), captor.capture());
        AbstractWrapper<?, ?, ?> wrapper = captor.getValue();
        String segment = wrapper.getSqlSegment();
        return segment + " " + wrapper.getParamNameValuePairs();
    }
}
