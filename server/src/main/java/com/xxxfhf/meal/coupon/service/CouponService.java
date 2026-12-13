package com.xxxfhf.meal.coupon.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.audit.domain.AuditActions;
import com.xxxfhf.meal.audit.service.AuditService;
import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.common.PageResult;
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
import com.xxxfhf.meal.dict.domain.DictCodes;
import com.xxxfhf.meal.dict.service.DictService;
import com.xxxfhf.meal.message.domain.NoticeType;
import com.xxxfhf.meal.message.service.MessageService;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.user.domain.AuditStatus;
import com.xxxfhf.meal.user.domain.User;
import com.xxxfhf.meal.user.mapper.UserMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 优惠券模板、发放、撤回与查询（见 优惠券需求.md 第二 / 三 / 七章）。
 *
 * <p>与订单交互的部分（锁券、终态结算）在 {@link CouponSettleService}，
 * 这里的类不依赖订单：模板可以独立建、独立发，不因为订单模块改动而受影响。
 *
 * <p><b>三条最容易被写错的地方，先摆在这里</b>：
 * <ol>
 *   <li><b>发行总量用条件更新占位</b>，不能「先查 issued_qty 再累加」——
 *       两个商家账号同时发就会超发，而超发的券是真金白银；</li>
 *   <li><b>券面参数（门槛 / 减免 / 范围）发过券之后不许改</b>：已发出的券读模板算优惠，
 *       改一次等于把用户手上那张券的金额改了。这与「改价不翻旧账」是同一条铁律。
 *       能改的是名称、备注、总量、限领、有效期（有效期只影响新发的券，
 *       已发出的到期时刻在发放时已写死）；</li>
 *   <li><b>发放只发「已审核通过」的账号</b>，待审核 / 已驳回 / 已停用的逐人报错并列出名单，
 *       不做静默跳过 —— 商家以为发了、用户说没收到，是最难解释的一类。</li>
 * </ol>
 */
@Service
public class CouponService {

    private static final Logger log = LoggerFactory.getLogger(CouponService.class);

    /** 单次发放最多多少人（与需求 3.2 一致） */
    public static final int MAX_GRANT_USERS = 200;

    /** 字典存在性判定的哨兵值，见 {@code validateFace} */
    private static final String MISSING_DICT = "__MISSING_DICT_ITEM__";

    private static final DateTimeFormatter BATCH_FMT = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /**
     * 商家侧有效期文案：到分钟。商家对账要看精确时刻，截到日期会把「15:00 截止」说成「那天」
     */
    private static final DateTimeFormatter MINUTE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final CouponMapper couponMapper;
    private final UserCouponMapper userCouponMapper;
    private final UserMapper userMapper;
    /** 只用来把 {@code used_order_id} 翻成订单号，走 {@code selectBatchIds}，不写 SQL */
    private final OrderMapper orderMapper;
    private final DictService dictService;
    private final AuditService auditService;
    /** 发券成功后给收券人写一条站内消息（无订单，只落站内、不发订阅消息） */
    private final MessageService messageService;

    public CouponService(CouponMapper couponMapper, UserCouponMapper userCouponMapper,
                         UserMapper userMapper, OrderMapper orderMapper,
                         DictService dictService, AuditService auditService,
                         MessageService messageService) {
        this.couponMapper = couponMapper;
        this.userCouponMapper = userCouponMapper;
        this.userMapper = userMapper;
        this.orderMapper = orderMapper;
        this.dictService = dictService;
        this.auditService = auditService;
        this.messageService = messageService;
    }

    /* ==================== 一、模板 ==================== */

    public PageResult<CouponView> list(String statusRaw, String keyword, int page, int pageSize) {
        String status = upper(statusRaw);
        var wrapper = Wrappers.<Coupon>lambdaQuery()
                .eq(status != null && !status.isBlank(), Coupon::getStatus, status)
                .like(keyword != null && !keyword.isBlank(), Coupon::getName, keyword)
                .orderByDesc(Coupon::getId);
        IPage<Coupon> result = couponMapper.selectPage(new Page<>(page, pageSize), wrapper);
        List<CouponView> views = result.getRecords().stream().map(this::toView).toList();
        return new PageResult<>(views, result.getTotal(), result.getCurrent(), result.getSize());
    }

    public CouponView detail(Long id) {
        return toView(require(id));
    }

    @Transactional
    public CouponView create(Long operatorId, SaveCommand cmd) {
        Coupon coupon = new Coupon();
        applyCommand(coupon, cmd, true);
        coupon.setStatus(CouponStatus.DRAFT);
        coupon.setIssuedQty(0);
        coupon.setCreatedBy(operatorId);
        LocalDateTime now = LocalDateTime.now();
        coupon.setCreatedAt(now);
        coupon.setUpdatedAt(now);
        couponMapper.insert(coupon);
        auditService.record(AuditActions.TABLE_COUPON, coupon.getId(), AuditActions.COUPON_CREATE,
                "新建优惠券「" + coupon.getName() + "」：" + descOf(coupon) + "，状态草稿");
        log.info("新建优惠券 id={} name={} 操作人={}", coupon.getId(), coupon.getName(), operatorId);
        return toView(coupon);
    }

    /**
     * 编辑模板。
     *
     * <p><b>已发过券的模板不许改券面参数</b>（见类注释第 2 条）：已发出的券读模板算优惠，
     * 改一次等于把用户手上那张券的金额改了。要改就新建一张 —— 存量券继续按老规则走完，
     * 这也是「新券从哪天起生效」这个问题唯一的干净答案。
     *
     * <p>名称与备注可以改（只是展示），发行总量与每人限领可以改（只影响以后的新发放），
     * 有效期可以改（只影响以后新发的券，已发出的到期时刻发放时已写死）。
     */
    @Transactional
    public CouponView update(Long operatorId, Long id, SaveCommand cmd) {
        Coupon existing = require(id);
        if (CouponStatus.STOPPED.equals(existing.getStatus()) && hasIssued(existing.getId())) {
            // 停发且发过券的模板仍可改名与备注，但不许改券面 —— 与下面同一条判定，
            // 这里只是把「停发」这个更容易误点的情况单独说清楚
            log.debug("编辑已停发且有发放记录的券 id={}", id);
        }
        Coupon probe = new Coupon();
        applyCommand(probe, cmd, false);
        if (hasIssued(id)) {
            assertFaceUnchanged(existing, probe);
        }
        applyCommand(existing, cmd, false);
        existing.setUpdatedAt(LocalDateTime.now());
        couponMapper.updateById(existing);
        auditService.record(AuditActions.TABLE_COUPON, id, AuditActions.COUPON_UPDATE,
                "修改优惠券「" + existing.getName() + "」：" + descOf(existing)
                        + (hasIssued(id) ? "（已发券，券面参数未改）" : ""));
        log.info("修改优惠券 id={} 操作人={}", id, operatorId);
        return toView(existing);
    }

    /**
     * 启停发券。**停发只影响新发放，已发出的券照常可用** ——
     * 强制作废已发出的券会引发投诉，而「不想再发」与「要把发出去的收回来」是两件事，
     * 后者有撤回这条专门的路。
     */
    @Transactional
    public CouponView changeStatus(Long operatorId, Long id, String statusRaw) {
        String status = upper(statusRaw);
        if (!CouponStatus.isValid(status)) {
            throw BizException.param("状态取值不对");
        }
        Coupon coupon = require(id);
        if (status.equals(coupon.getStatus())) {
            return toView(coupon);
        }
        if (CouponStatus.ACTIVE.equals(status)) {
            // 启用前把券面再校一遍：草稿里可能存着半成品（比如有效期没填全）
            validateFace(coupon);
        }
        coupon.setStatus(status);
        coupon.setUpdatedAt(LocalDateTime.now());
        couponMapper.updateById(coupon);
        auditService.record(AuditActions.TABLE_COUPON, id, AuditActions.COUPON_STATUS,
                "优惠券「" + coupon.getName() + "」" + CouponStatus.label(coupon.getStatus())
                        + "（原状态 " + CouponStatus.label(status) + "）");
        log.info("优惠券状态变更 id={} → {} 操作人={}", id, status, operatorId);
        return toView(coupon);
    }

    /* ==================== 二、手动发放 ==================== */

    /**
     * 手动定向发券（本期唯一的发放方式）。
     *
     * <p>顺序：模板可发 → 用户可发（审核状态）→ 每人限领 → 总量占位 → 逐人落库。
     * <b>总量占位是原子的条件更新</b>，占不到就整批拒绝、不做部分发放 ——
     * 部分发放会让商家不知道到底差几张，而「发了 87 张、应该发 100 张」在群里根本对不出来。
     *
     * <p>幂等键 {@code manual:{couponId}:{batchNo}:{userId}}：同一次提交（batchNo 相同）
     * 重复点「发放」只落一行。撞键的那一个人计入「跳过」，不报错 ——
     * 双击提交时用户看到的是「已发 N 张」，而不是一个满屏红的报错。
     *
     * @param batchNo 前端每次「发放」操作生成一次并在重试时复用；为空则由服务端生成
     */
    @Transactional
    public GrantResult grant(Long operatorId, Long couponId, List<Long> userIds, String batchNo) {
        Coupon coupon = require(couponId);
        if (CouponStatus.DRAFT.equals(coupon.getStatus())) {
            throw BizException.conflict("这张券还是草稿，请先启用（「进行中」）再发放");
        }
        if (CouponStatus.STOPPED.equals(coupon.getStatus())) {
            throw BizException.conflict("这张券已停发，不能再发新的；已发出去的券不受影响");
        }
        if (userIds == null || userIds.isEmpty()) {
            throw BizException.param("请选择要发放的用户");
        }
        // 去重：同一人勾两次不该发两张（每人限领会拦，但先去掉能让报错更准）
        Set<Long> targets = new LinkedHashSet<>();
        for (Long id : userIds) {
            if (id != null) {
                targets.add(id);
            }
        }
        if (targets.isEmpty()) {
            // 上面那条只拦得住 null / 空列表；[null, null] 这种「选了但一行都没选中」
            // 会一路走到「成功 0 张」—— 商家看到的是发放完成了，群里一张券都没有
            throw BizException.param("请选择要发放的用户");
        }
        if (targets.size() > MAX_GRANT_USERS) {
            throw BizException.param("一次最多发 " + MAX_GRANT_USERS + " 人，请分批发放");
        }

        String batch = batchNo == null || batchNo.isBlank()
                ? LocalDateTime.now().format(BATCH_FMT)
                        + String.format("%04d", ThreadLocalRandom.current().nextInt(10000))
                : batchNo.trim();
        if (batch.length() > 32) {
            throw BizException.param("批次号过长");
        }

        List<String> skipped = new ArrayList<>();
        List<Long> candidates = new ArrayList<>();
        Map<Long, User> users = new HashMap<>();
        for (Long userId : targets) {
            User user = userMapper.selectById(userId);
            if (user == null) {
                skipped.add(userId + "：用户不存在");
                continue;
            }
            users.put(userId, user);
            if (!AuditStatus.APPROVED.equals(user.getAuditStatus())) {
                skipped.add(displayOf(user) + "：" + auditLabel(user.getAuditStatus()) + "，不可发放");
                continue;
            }
            if (!coupon.unlimitedPerUser()) {
                long held = userCouponMapper.selectCount(Wrappers.<UserCoupon>lambdaQuery()
                        .eq(UserCoupon::getCouponId, couponId)
                        .eq(UserCoupon::getUserId, userId)
                        .in(UserCoupon::getStatus,
                                List.of(CouponState.UNUSED, CouponState.LOCKED)));
                if (held >= coupon.getPerUserLimit()) {
                    skipped.add(displayOf(user) + "：已持有 " + held + " 张，达到每人限领");
                    continue;
                }
            }
            candidates.add(userId);
        }
        if (candidates.isEmpty()) {
            return new GrantResult(batch, 0, skipped.size(), 0, skipped, List.of());
        }

        // 总量占位：条件更新，占不到整批拒绝
        int occupied = userCouponMapper.occupyIssueQty(couponId, candidates.size());
        if (occupied == 0) {
            int total = coupon.getTotalQty() == null ? 0 : coupon.getTotalQty();
            int issued = coupon.getIssuedQty() == null ? 0 : coupon.getIssuedQty();
            throw BizException.conflict("这张券的发行总量不够：总量 " + total + " 张，已发 " + issued
                    + " 张，本次要发 " + candidates.size() + " 张。请改总量或减少人数后重试"
                    + "（不做部分发放，避免你自己也说不清到底差几张）");
        }

        LocalDateTime now = LocalDateTime.now();
        int granted = 0;
        int duplicated = 0;
        // 只有**真正插库成功**的人收通知：撞 grant_key 被去重的那个不发第二条
        List<Long> notified = new ArrayList<>();
        LocalDateTime startAt = startAtOf(coupon, now);
        LocalDateTime expireAt = expireAtOf(coupon, now);
        for (Long userId : candidates) {
            UserCoupon item = new UserCoupon();
            item.setCouponId(couponId);
            item.setUserId(userId);
            item.setStatus(CouponState.UNUSED);
            item.setReceivedAt(now);
            item.setStartAt(startAt);
            item.setExpireAt(expireAt);
            item.setGrantKey(grantKey(couponId, batch, userId));
            item.setBatchNo(batch);
            item.setReleasedCount(0);
            item.setOperatorId(operatorId == null ? 0L : operatorId);
            item.setCreatedAt(now);
            try {
                userCouponMapper.insert(item);
                granted++;
                notified.add(userId);
            } catch (DuplicateKeyException ex) {
                // 同批同人已发过（双击提交 / 网络重试）：不报错，计入跳过
                duplicated++;
                skipped.add(displayOf(users.get(userId)) + "：这一批已经发过了");
            }
        }
        if (duplicated > 0) {
            // 没插进去的那几张要把总量还回去，否则「点了两次」就白白吃掉发行总量
            userCouponMapper.giveBackIssueQty(couponId, duplicated);
        }
        auditService.record(AuditActions.TABLE_COUPON, couponId, AuditActions.COUPON_GRANT,
                "发放优惠券「" + coupon.getName() + "」：批次 " + batch + "，成功 " + granted
                        + " 张" + (skipped.isEmpty() ? "" : "，跳过 " + skipped.size() + " 人"));
        notifyGrantedAfterCommit(coupon, notified, startAt, expireAt, now);
        log.info("发放优惠券 id={} 批次={} 成功={} 跳过={} 操作人={}",
                couponId, batch, granted, skipped.size(), operatorId);
        return new GrantResult(batch, granted, skipped.size(), 0, skipped, List.of());
    }

    /**
     * 发券通知：**等事务提交之后**再写，不写在逐人 insert 的循环里。
     *
     * <p>两个原因：
     * <ol>
     *   <li>{@code recordToUser} 是 {@code REQUIRES_NEW}，在循环里调会**先于券本身提交**。
     *       券随后回滚（还量、操作记录任一步抛异常）时，用户手机上那条「你有一张券」就是空的；</li>
     *   <li>只发一次「已发放」的结果，而不是每人一次「正在发」的过程。</li>
     * </ol>
     *
     * <p>没有事务上下文时（直接调用的单测）同步执行，否则消息永远不落。
     */
    private void notifyGrantedAfterCommit(Coupon coupon, List<Long> userIds,
                                          LocalDateTime startAt, LocalDateTime expireAt,
                                          LocalDateTime now) {
        if (userIds.isEmpty()) {
            return;
        }
        String title = NoticeType.COUPON_GRANTED.label();
        String content = grantedText(coupon, startAt, expireAt, now);
        Runnable write = () -> {
            for (Long userId : userIds) {
                messageService.recordToUser(userId, NoticeType.COUPON_GRANTED, title, content);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    write.run();
                }
            });
        } else {
            write.run();
        }
    }

    /**
     * 发券消息的正文：「券名（减免说明）：日期段，下单时在「我的优惠券」里选它」。
     *
     * <p>延迟生效的券**必须写「X 起可用」**：只写区间的话，用户当天收到就去下单，
     * 会被「这张券 12-10 才生效」拦下来 —— 那是我们文案没交代清楚。
     *
     * <p>减免说明复用 {@link CouponCalc#deductionText}，不另写一套：两处一旦分叉，
     * 消息里写的优惠和卡片上写的就不一样了。
     */
    static String grantedText(Coupon coupon, LocalDateTime startAt, LocalDateTime expireAt,
                              LocalDateTime now) {
        String name = coupon.getName() == null || coupon.getName().isBlank()
                ? "优惠券" : coupon.getName();
        String range;
        if (startAt != null && startAt.isAfter(now)) {
            range = CouponCalc.startText(startAt) + " 起可用"
                    + (expireAt == null ? "" : "，有效期到 " + CouponCalc.endText(expireAt));
        } else {
            String from = startAt == null ? CouponCalc.startText(now) : CouponCalc.startText(startAt);
            range = from + " 至 " + (expireAt == null ? "长期" : CouponCalc.endText(expireAt)) + " 可用";
        }
        return name + "（" + CouponCalc.deductionText(coupon) + "）：" + range
                + "，下单时在「我的优惠券」里选它";
    }

    /**
     * 撤回一张未使用的券。
     *
     * <p>只有 {@code UNUSED} 可撤回：{@code LOCKED} 正被订单占着（撤了订单完成时就没券可核销），
     * {@code USED} 已核销（撤回等于事后改账），{@code EXPIRED} 已自然失效（撤回只是多一条噪音）。
     *
     * <p>原因必填但**不进用户端**：用户看到「商家撤回了你的券」+ 内部原因，只会来问。
     * 撤回也不发消息 —— 券在自己列表里消失即可。
     */
    @Transactional
    public void revoke(Long operatorId, Long itemId, String reason) {
        String trimmed = reason == null ? "" : reason.trim();
        if (trimmed.isEmpty()) {
            throw BizException.param("请填写撤回原因（内部可见，不会发给用户）");
        }
        if (trimmed.length() > 200) {
            throw BizException.param("撤回原因最多 200 字");
        }
        UserCoupon item = userCouponMapper.selectById(itemId);
        if (item == null) {
            throw BizException.notFound("这张券不存在");
        }
        int affected = userCouponMapper.revokeUnused(itemId, operatorId == null ? 0L : operatorId,
                trimmed);
        if (affected == 0) {
            String label = CouponState.label(item.getStatus());
            if (CouponState.LOCKED.equals(item.getStatus())) {
                throw BizException.conflict("这张券正被订单占用，订单结束或取消后才能撤回");
            }
            throw BizException.conflict("这张券当前是「" + label + "」，只有未使用的券可以撤回");
        }
        userCouponMapper.giveBackIssueQty(item.getCouponId(), 1);
        Coupon coupon = couponMapper.selectById(item.getCouponId());
        auditService.record(AuditActions.TABLE_COUPON, item.getCouponId(), AuditActions.COUPON_REVOKE,
                "撤回「" + (coupon == null ? "优惠券" : coupon.getName()) + "」1 张（用户 "
                        + item.getUserId() + "）：" + trimmed);
        log.info("撤回优惠券 item={} coupon={} 操作人={} 原因={}",
                itemId, item.getCouponId(), operatorId, trimmed);
    }

    /* ==================== 三、核销明细与效果统计 ==================== */

    /**
     * 券实例流水。{@code couponId} 为空即跨模板（核销明细页），有值即单模板。
     *
     * <p>用户昵称与手机号在这里补齐：列表要显示「谁」。手机号按项目口径**掩码**，
     * 明文只在专门的查看接口出现。
     */
    public PageResult<RecordRow> records(Long couponId, String statusRaw, LocalDate from, LocalDate to,
                                         int page, int pageSize) {
        String status = upper(statusRaw);
        var wrapper = Wrappers.<UserCoupon>lambdaQuery()
                .eq(couponId != null, UserCoupon::getCouponId, couponId)
                .eq(status != null && !status.isBlank(), UserCoupon::getStatus, status)
                .ge(from != null, UserCoupon::getReceivedAt, from == null ? null : from.atStartOfDay())
                .lt(to != null, UserCoupon::getReceivedAt, to == null ? null : to.plusDays(1).atStartOfDay())
                .orderByDesc(UserCoupon::getId);
        IPage<UserCoupon> result = userCouponMapper.selectPage(new Page<>(page, pageSize), wrapper);
        List<UserCoupon> rows = result.getRecords();

        Map<Long, User> users = usersOf(rows.stream().map(UserCoupon::getUserId).toList());
        Map<Long, Coupon> coupons = couponsOf(rows.stream().map(UserCoupon::getCouponId).toList());
        Map<Long, String> orderNos = orderNosOf(rows);

        List<RecordRow> views = new ArrayList<>(rows.size());
        for (UserCoupon item : rows) {
            User user = users.get(item.getUserId());
            Coupon coupon = coupons.get(item.getCouponId());
            views.add(new RecordRow(item.getId(), item.getCouponId(),
                    coupon == null ? "（券已删除）" : coupon.getName(),
                    item.getUserId(),
                    user == null ? "" : user.getNickName(),
                    user == null ? "" : maskPhone(user.getPhone()),
                    item.getStatus(), CouponState.label(item.getStatus()),
                    item.getReceivedAt(), item.getExpireAt(),
                    item.getUsedAt(), orderNoOf(item, orderNos),
                    item.getBatchNo(), item.getOperatorId(),
                    item.getOperatorId() == null || item.getOperatorId() == 0
                            ? "系统" : auditService.operatorName(item.getOperatorId()),
                    item.getRevokeReason(),
                    item.getReleasedCount() == null ? 0 : item.getReleasedCount()));
        }
        return new PageResult<>(views, result.getTotal(), result.getCurrent(), result.getSize());
    }

    /**
     * 单模板的效果统计：已发 / 已用 / 使用中 / 已过期 / 已撤回 / 未使用 / 让利额。
     *
     * <p>让利额按**核销订单的 `discount_amount` 之和**，不是「张数 × 券面额」：
     * 一张「满 20 减 3」用在 18 元的单上（叠加其他条件后）可能只减了 1.5 元，
     * 按券面额算出来的让利是虚的。而商家真正关心的是「我到底让了多少钱」。
     */
    public CouponStats stats(Long couponId) {
        // 一条 GROUP BY 拿到各状态张数，再按常量取值 —— 缺哪个态就是 0 张
        Map<String, Integer> counts = new HashMap<>();
        for (Map<String, Object> row : userCouponMapper.countByStatus(couponId)) {
            counts.put(String.valueOf(row.get("status")), num(row.get("cnt")));
        }
        Map<String, Object> discount = userCouponMapper.sumUsedDiscount(couponId);
        int discountTotal = discount == null ? 0 : num(discount.get("discountTotal"));
        int used = counts.getOrDefault(CouponState.USED, 0);
        int locked = counts.getOrDefault(CouponState.LOCKED, 0);
        int expired = counts.getOrDefault(CouponState.EXPIRED, 0);
        int revoked = counts.getOrDefault(CouponState.REVOKED, 0);
        int unused = counts.getOrDefault(CouponState.UNUSED, 0);
        // issued 取全部状态之和，与原来的 COUNT(*) 同口径：存在未知状态值时也不会少算
        int issued = counts.values().stream().mapToInt(Integer::intValue).sum();
        return new CouponStats(issued, used, locked, expired, revoked, unused, discountTotal);
    }

    /**
     * 导出某张券的核销明细（xlsx）。
     *
     * <p>不分页：一张券最多几百张，一次写完最省事，也不会出现「导出的比页面少」。
     * 手机号按掩码导出 —— 这张表常在店里传阅，完整号码没什么用处。
     */
    public byte[] exportRecords(Long couponId, String statusRaw, LocalDate from, LocalDate to) {
        Coupon coupon = require(couponId);
        String status = upper(statusRaw);
        List<UserCoupon> all = userCouponMapper.selectList(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getCouponId, couponId)
                .eq(status != null && !status.isBlank(), UserCoupon::getStatus, status)
                .ge(from != null, UserCoupon::getReceivedAt, from == null ? null : from.atStartOfDay())
                .lt(to != null, UserCoupon::getReceivedAt, to == null ? null : to.plusDays(1).atStartOfDay())
                .orderByDesc(UserCoupon::getId));
        Map<Long, User> users = usersOf(all.stream().map(UserCoupon::getUserId).toList());
        Map<Long, String> orderNos = orderNosOf(all);

        List<CouponExcelRow> rows = new ArrayList<>(all.size());
        for (UserCoupon item : all) {
            User user = users.get(item.getUserId());
            // 单号取法与「我的优惠券」一致：used 优先、为空退回 lock。
            // 导出也判空：orderNosOf 在「这批券一张都没用过」时返回 Map.of()，
            // 而不可变 Map 的 get(null) 直接 NPE —— 触发条件是券刚发下去还没人下单，
            // 也就是商家第一次点「导出」的那一下
            String orderNo = orderNoOf(item, orderNos);
            rows.add(new CouponExcelRow(
                    coupon.getName(),
                    user == null ? "" : user.getNickName(),
                    user == null ? "" : maskPhone(user.getPhone()),
                    CouponState.label(item.getStatus()),
                    item.getReceivedAt() == null ? "" : item.getReceivedAt().toString(),
                    item.getExpireAt() == null ? "" : item.getExpireAt().toString(),
                    item.getUsedAt() == null ? "" : item.getUsedAt().toString(),
                    orderNo == null ? "" : orderNo,
                    item.getBatchNo() == null ? "" : item.getBatchNo()));
        }

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        try (com.alibaba.excel.ExcelWriter writer = com.alibaba.excel.EasyExcel.write(out).build()) {
            com.alibaba.excel.write.metadata.WriteSheet sheet = com.alibaba.excel.EasyExcel
                    .writerSheet(0, "券核销明细").head(CouponExcelRow.class).build();
            writer.write(rows, sheet);
        }
        return out.toByteArray();
    }

    /* ==================== 四、用户端 ==================== */

    /**
     * 我的优惠券。三个页签：未使用（含使用中）/ 已使用 / 已过期。
     *
     * <p>「使用中」放在「未使用」页签里：对用户来说它还没被花掉，
     * 只是这一刻被某张未完成的订单占着。单开一个页签只会让用户点进去看到一张不能用的券。
     * 卡片上标「使用中 · 订单 XXX」，一眼看得出为什么不能用。
     *
     * <p>未使用按**到期时间升序**：快过期的在前，这是唯一有行动价值的排序。
     * 已使用与已过期按发放时间倒序（最近发生的事在前）。
     */
    public MyCoupons mine(Long userId) {
        return mine(userId, LocalDateTime.now());
    }

    /**
     * 同上，时间由调用方给。
     *
     * <p>单纯为了让测试能钉住「哪天到期」——「还有几天」「是不是今天到期」全看当前时刻，
     * 用真实 `now()` 写的断言会随日期漂移，跑到某一天突然红（或更糟：一直绿着但没在测）。
     * 与 {@code usable(userId, items, now)} 的写法保持一致。
     */
    MyCoupons mine(Long userId, LocalDateTime now) {
        List<UserCoupon> all = userCouponMapper.selectList(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getUserId, userId)
                .ne(UserCoupon::getStatus, CouponState.REVOKED)
                .orderByAsc(UserCoupon::getExpireAt));
        if (all.isEmpty()) {
            return new MyCoupons(List.of(), List.of(), List.of(), 0, 0);
        }
        Map<Long, Coupon> coupons = couponsOf(all.stream().map(UserCoupon::getCouponId).toList());
        Map<Long, String> orderNos = orderNosOf(all);

        List<MyCouponRow> unused = new ArrayList<>();
        List<MyCouponRow> used = new ArrayList<>();
        List<MyCouponRow> expired = new ArrayList<>();
        int availableCount = 0;
        for (UserCoupon item : all) {
            Coupon coupon = coupons.get(item.getCouponId());
            if (coupon == null) {
                continue;
            }
            // 没核销过的券没有 usedOrderId，不能用它去查 map：
            // 一张都没用过的用户在 orderNosOf 里拿到的是 Map.of()，而不可变 Map 的
            // get(null) 直接 NPE —— 「我一张券都没用过」这种最常见的状态会让页面 500。
            // 「使用中」的券挂在 lock_order_id 上（核销前 used_order_id 是空的），
            // 所以取号要 two-step：used 优先，为空退回 lock。
            String orderNo = orderNoOf(item, orderNos);
            MyCouponRow row = toMyRow(item, coupon, orderNo, now);
            if (CouponState.USED.equals(item.getStatus())) {
                used.add(row);
            } else if (CouponState.EXPIRED.equals(item.getStatus())) {
                expired.add(row);
            } else if (CouponState.UNUSED.equals(item.getStatus())) {
                // 到期但任务还没扫到的，用户看到的不该是「未使用」
                if (item.getExpireAt() != null && !item.getExpireAt().isAfter(now)) {
                    expired.add(row.expired());
                } else {
                    // 未生效的券**照样进「未使用」**：藏起来用户会以为系统吞了；
                    // 但它此刻确实用不了，所以不计入可用张数、卡片上标「X 月 X 日生效」
                    unused.add(row);
                    if (row.effective()) {
                        availableCount++;
                    }
                }
            } else {
                // LOCKED
                unused.add(row);
            }
        }
        // 已使用 / 已过期按发放时间倒序（最近发生在前），与未使用的到期升序相反
        used.sort((a, b) -> b.receivedAt().compareTo(a.receivedAt()));
        expired.sort((a, b) -> b.receivedAt().compareTo(a.receivedAt()));
        return new MyCoupons(unused, used, expired, availableCount, all.size());
    }

    /**
     * 我的券里可用于「下单」的张数（用于「我的」页宫格角标）。
     *
     * <p>只算真正能用的：未使用、未锁定、**已生效**、未过期。返回一个数而不是整个列表，
     * 因为「我的」页每次 onShow 都会调，拉全量券只为算个角标不值。
     *
     * <p>「已生效」这一条不能省：延迟生效的券在生效日之前用不了，算进角标就是
     * 「我的」页写着可用 3 张、点进去只有 2 张能用。
     */
    public int availableCount(Long userId) {
        LocalDateTime now = LocalDateTime.now();
        Long count = userCouponMapper.selectCount(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getUserId, userId)
                .eq(UserCoupon::getStatus, CouponState.UNUSED)
                .le(UserCoupon::getStartAt, now)
                .gt(UserCoupon::getExpireAt, now));
        return count == null ? 0 : count.intValue();
    }

    /**
     * 下单确认页的「可用 / 不可用」券列表与逐张试算。
     *
     * <p>不可用的也要返回并写明原因（未达门槛还差多少 / 不适用 / 已过期）：
     * 只给用户看可用券，他会以为系统吞了他的券；只给一个灰掉的按钮，他不知道差在哪。
     *
     * <p>试算调 {@link CouponCalc}，与下单**同一个方法** —— 两边各算一次的结果差异
     * 是「页面减 3 元、提交后减 2 元」这类投诉的唯一来源。
     */
    public UsableCoupons usable(Long userId, List<com.xxxfhf.meal.order.domain.OrderItem> items,
                                LocalDateTime now) {
        List<UserCoupon> all = userCouponMapper.selectList(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getUserId, userId)
                .in(UserCoupon::getStatus, List.of(CouponState.UNUSED, CouponState.LOCKED))
                .orderByAsc(UserCoupon::getExpireAt));
        if (all.isEmpty()) {
            return new UsableCoupons(0, 0, List.of(), List.of());
        }
        Map<Long, Coupon> coupons = couponsOf(all.stream().map(UserCoupon::getCouponId).toList());
        List<UsableRow> usable = new ArrayList<>();
        List<UsableRow> unusable = new ArrayList<>();
        int bestDiscount = 0;
        for (UserCoupon item : all) {
            Coupon coupon = coupons.get(item.getCouponId());
            if (coupon == null) {
                continue;
            }
            if (CouponState.LOCKED.equals(item.getStatus())) {
                unusable.add(lockedRow(item, coupon, items));
                continue;
            }
            CouponCalc.Result result = CouponCalc.evaluate(items, coupon,
                    item.getStartAt(), item.getExpireAt(), now);
            UsableRow row = new UsableRow(item.getId(), coupon.getId(), coupon.getName(),
                    CouponCalc.deductionText(coupon), CouponCalc.thresholdText(coupon),
                    scopeTextOf(coupon), item.getExpireAt(),
                    result.usable(), result.reasonText(), result.applyAmount(),
                    result.discountAmount(), result.shortfall(),
                    coupon.getThresholdAmount() == null ? 0 : coupon.getThresholdAmount());
            if (result.usable()) {
                usable.add(row);
                bestDiscount = Math.max(bestDiscount, result.discountAmount());
            } else {
                unusable.add(row);
            }
        }
        return new UsableCoupons(usable.size(), bestDiscount, usable, unusable);
    }

    /**
     * 这张订单用的券名（订单详情与下单成功页展示）。
     *
     * <p>订单表不存券名快照（券名会改，存了要同步），所以按 {@code used_order_id} /
     * {@code lock_order_id} 反查一次。调用方只在 {@code discount_amount > 0} 时调，
     * 绝大多数订单不用券，列表页不会因此多一次查询。
     *
     * @return 券名；没找到（券模板被删）返回 null，前端整行不渲染
     */
    public String nameOfOrder(Long orderId) {
        if (orderId == null) {
            return null;
        }
        List<UserCoupon> items = userCouponMapper.selectList(Wrappers.<UserCoupon>lambdaQuery()
                .and(w -> w.eq(UserCoupon::getLockOrderId, orderId)
                        .or().eq(UserCoupon::getUsedOrderId, orderId))
                .last("LIMIT 1"));
        if (items.isEmpty()) {
            return null;
        }
        Coupon coupon = couponMapper.selectById(items.get(0).getCouponId());
        return coupon == null ? null : coupon.getName();
    }

    /**
     * 取一张券并校验它属于当前用户、可用、未过期 —— 下单前的最后一道闸。
     *
     * <p>真正的防重复在 {@code UserCouponMapper.lockForOrder} 的条件更新里；
     * 这里只负责给出**人话**，两者缺一不可：只有条件更新，用户只能看到「操作失败」；
     * 只有这里的判断，两个并发请求会同时通过。
     */
    public UserCoupon requireUsableItem(Long userId, Long itemId, LocalDateTime now) {
        UserCoupon item = userCouponMapper.selectById(itemId);
        if (item == null) {
            throw BizException.param("这张券不存在，请刷新后重新选择");
        }
        if (!userId.equals(item.getUserId())) {
            // 不信任前端传的券 ID：按 user_id 校验，且不告诉调用方「这张券属于谁」
            throw BizException.param("这张券不属于你");
        }
        if (!CouponState.UNUSED.equals(item.getStatus())) {
            throw BizException.conflict("这张券" + CouponState.label(item.getStatus()) + "，不能使用");
        }
        if (item.getStartAt() != null && item.getStartAt().isAfter(now)) {
            // 未生效与已过期是两种不同的「不能用」：说「已过期」会让用户以为券废了，直接删掉
            throw BizException.conflict("这张券 " + CouponCalc.startText(item.getStartAt())
                    + " 才生效，现在还不能用");
        }
        if (item.getExpireAt() != null && !item.getExpireAt().isAfter(now)) {
            throw BizException.conflict("这张券已过期，请刷新券列表");
        }
        return item;
    }

    /* ==================== 五、内部 ==================== */

    public Coupon require(Long id) {
        Coupon coupon = id == null ? null : couponMapper.selectById(id);
        if (coupon == null) {
            throw BizException.notFound("优惠券不存在");
        }
        return coupon;
    }

    public Map<Long, Coupon> couponsOf(List<Long> ids) {
        Set<Long> unique = new HashSet<>(ids);
        if (unique.isEmpty()) {
            return Map.of();
        }
        Map<Long, Coupon> map = new HashMap<>();
        for (Coupon coupon : couponMapper.selectBatchIds(unique)) {
            map.put(coupon.getId(), coupon);
        }
        return map;
    }

    private boolean hasIssued(Long couponId) {
        Long count = userCouponMapper.selectCount(Wrappers.<UserCoupon>lambdaQuery()
                .eq(UserCoupon::getCouponId, couponId));
        return count != null && count > 0;
    }

    /**
     * 已发过券之后，券面参数必须原样。
     *
     * <p>不是「不允许编辑」：名称写错了要能改，总量算少了要能加。锁的只是
     * **会让已发出的券金额变掉**的那几个参数。
     */
    private void assertFaceUnchanged(Coupon existing, Coupon probe) {
        List<String> changed = new ArrayList<>();
        if (!eq(existing.getDeductionMode(), probe.getDeductionMode())) {
            changed.add("减免方式");
        }
        if (!eq(existing.getThresholdAmount(), probe.getThresholdAmount())) {
            changed.add("门槛金额");
        }
        if (!eq(existing.getDiscountAmount(), probe.getDiscountAmount())
                || !eq(existing.getDiscountPercent(), probe.getDiscountPercent())
                || !eq(existing.getMaxDiscountAmount(), probe.getMaxDiscountAmount())) {
            changed.add("减免值");
        }
        if (!eq(existing.getScopeType(), probe.getScopeType())
                || !eq(existing.getScopeValues(), probe.getScopeValues())) {
            changed.add("适用范围");
        }
        if (!changed.isEmpty()) {
            throw BizException.conflict("这张券已经发出去过，不能再改"
                    + String.join("、", changed)
                    + " —— 已发出的券按模板算优惠，改了等于把用户手上那张券的金额也改了。"
                    + "要换规则请新建一张券，老券让用户按原规则用完");
        }
    }

    private void applyCommand(Coupon coupon, SaveCommand cmd, boolean creating) {
        coupon.setName(trimToNull(cmd.name()));
        // 枚举列统一落**大写**，这是券域的约定（与 order.status 的小写并存，两套各认各的）。
        // 前端传 'AMOUNT' / 'amount' 都收，落库只留一种 —— 存两种写法，
        // 之后每个 status = ? 的查询都会漏一半数据，而且不报错。
        coupon.setDeductionMode(upper(cmd.deductionMode()));
        coupon.setThresholdAmount(cmd.thresholdAmount() == null ? 0 : cmd.thresholdAmount());
        coupon.setDiscountAmount(cmd.discountAmount());
        coupon.setDiscountPercent(cmd.discountPercent());
        coupon.setMaxDiscountAmount(cmd.maxDiscountAmount());
        String scopeType = upper(cmd.scopeType());
        coupon.setScopeType(scopeType == null ? ScopeType.ALL : scopeType);
        coupon.setScopeValues(trimToNull(cmd.scopeValues()));
        coupon.setTotalQty(cmd.totalQty() == null ? 0 : cmd.totalQty());
        coupon.setPerUserLimit(cmd.perUserLimit() == null ? 0 : cmd.perUserLimit());
        coupon.setValidType(upper(cmd.validType()));
        coupon.setValidStart(cmd.validStart());
        coupon.setValidEnd(cmd.validEnd());
        coupon.setDurationValue(cmd.durationValue());
        // 单位也走归一化：前端传 'hour' / 不传都收，落库只留大写一种（与券域其它枚举同一规矩）
        coupon.setDurationUnit(DurationUnit.of(cmd.durationUnit()));
        coupon.setDelayDays(cmd.delayDays());
        String grantType = upper(cmd.grantType());
        coupon.setGrantType(grantType == null ? GrantType.MANUAL : grantType);
        if (cmd.remark() != null) {
            coupon.setRemark(truncate(cmd.remark().trim(), 200));
        }
        validateFace(coupon);
    }

    /** 券面参数校验。**新建、编辑、启用**三处都调它，不各写一份 */
    private void validateFace(Coupon coupon) {
        if (coupon.getName() == null || coupon.getName().isEmpty()) {
            throw BizException.param("请填写券名称");
        }
        if (coupon.getName().length() > 50) {
            throw BizException.param("券名称最多 50 字");
        }
        if (!DeductionMode.isValid(coupon.getDeductionMode())) {
            throw BizException.param("减免方式取值不对");
        }
        if (coupon.getThresholdAmount() != null && coupon.getThresholdAmount() < 0) {
            throw BizException.param("门槛金额不能为负（无门槛请填 0）");
        }
        if (DeductionMode.AMOUNT.equals(coupon.getDeductionMode())) {
            if (coupon.getDiscountAmount() == null || coupon.getDiscountAmount() <= 0) {
                throw BizException.param("满减 / 直减券必须填减免金额，且大于 0");
            }
            // 固定额券不能有折扣率与封顶：留着它们会让「这张券到底按哪个算」变成一道猜测题
            coupon.setDiscountPercent(null);
            coupon.setMaxDiscountAmount(null);
        } else {
            Integer percent = coupon.getDiscountPercent();
            if (percent == null || percent < 1 || percent > 99) {
                throw BizException.param("折扣率填 1~99：90 表示 9 折，10 表示 1 折");
            }
            if (coupon.getMaxDiscountAmount() != null && coupon.getMaxDiscountAmount() <= 0) {
                throw BizException.param("「最高减」要么不填（不封顶），要么大于 0");
            }
            coupon.setDiscountAmount(null);
        }
        if (!ScopeType.isValid(coupon.getScopeType())) {
            throw BizException.param("适用范围取值不对");
        }
        if (ScopeType.CATEGORY.equals(coupon.getScopeType())) {
            if (coupon.getScopeValues() == null || coupon.getScopeValues().isBlank()) {
                throw BizException.param("选择了「指定分类」，请至少勾一个分类");
            }
            Set<String> values = new HashSet<>();
            for (String part : coupon.getScopeValues().split(",")) {
                String value = part.trim();
                if (value.isEmpty()) {
                    continue;
                }
                // 哨兵兜底值：DictService.label 查不到时返回 fallback（不返回 null），
                // 所以用一个绝不可能是显示名的字符串来判「这个存值不存在」
                String label = dictService.label(DictCodes.COMBO_CATEGORY, value, MISSING_DICT);
                if (MISSING_DICT.equals(label)) {
                    throw BizException.param("「" + value + "」不是有效的商品分类，请重新选择");
                }
                values.add(value);
            }
            if (values.isEmpty()) {
                throw BizException.param("选择了「指定分类」，请至少勾一个分类");
            }
            coupon.setScopeValues(String.join(",", values));
        } else {
            coupon.setScopeValues(null);
        }
        if (coupon.getTotalQty() != null && coupon.getTotalQty() < 0) {
            throw BizException.param("发行总量不能为负（不限请填 0）");
        }
        if (coupon.getPerUserLimit() != null && coupon.getPerUserLimit() < 0) {
            throw BizException.param("每人限领不能为负（不限请填 0）");
        }
        if (!ValidType.isValid(coupon.getValidType())) {
            throw BizException.param("有效期类型取值不对");
        }
        if (ValidType.FIXED.equals(coupon.getValidType())) {
            if (coupon.getValidStart() == null || coupon.getValidEnd() == null) {
                throw BizException.param("固定有效期必须填起止时刻");
            }
            // 到秒比较，不是到天：FIXED 券可以配「12-09 15:00:00」，同一天的 09:00~15:00 是合法的
            if (!coupon.getValidEnd().isAfter(coupon.getValidStart())) {
                throw BizException.param("结束时刻必须晚于开始时刻");
            }
            // 这一条**编辑也要过**（validateFace 是新建/编辑/启用共用的）。
            // 危害不是「已发券作废」—— 券的时刻在发放时写死，改模板动不了它；
            // 危害是「改完之后再发的券，expire_at 已经是个过去时刻」：
            // 用户领到一张立刻进「已过期」的券，商家以为发出去了，两边都看不出哪里错。
            // 想提前收场请用「停用」，那条路不动已发的券。
            if (coupon.getValidEnd().isBefore(LocalDateTime.now())) {
                throw BizException.param("结束时刻已经过去了，这张券再发出去就是过期的；要提前收场请用「停用」");
            }
            coupon.setDurationValue(null);
            coupon.setDurationUnit(DurationUnit.DAY);
            // 延迟生效只属于 RELATIVE：固定期券的起点就是 valid_start，留着 delay_days
            // 会让「这张券到底哪天生效」有两个答案
            coupon.setDelayDays(0);
        } else {
            String unit = DurationUnit.of(coupon.getDurationUnit());
            coupon.setDurationUnit(unit);
            Integer value = coupon.getDurationValue();
            if (value == null || value < DurationUnit.minValue(unit)
                    || value > DurationUnit.maxValue(unit)) {
                throw BizException.param(DurationUnit.isHour(unit)
                        ? "生效后有效小时数填 1~168"
                        : "生效后有效天数填 1~365");
            }
            Integer delay = coupon.getDelayDays();
            if (delay == null) {
                // 老前端不传这个字段 = 领取即生效，不是「没填所以 400」——
                // 这是唯一能让 v1.92 的调用方继续工作的写法
                delay = 0;
            }
            if (delay < 0 || delay > 365) {
                throw BizException.param("领取后第几天生效填 0~365（0 = 领取即生效）");
            }
            coupon.setDelayDays(delay);
            coupon.setValidStart(null);
            coupon.setValidEnd(null);
        }
        if (!GrantType.isValid(coupon.getGrantType())) {
            throw BizException.param("发放方式取值不对");
        }
    }

    /**
     * 这张券的**生效时刻**：发放时算好写死，之后判定只看这一列。
     *
     * <p>三个分支：
     * <ul>
     *   <li>{@code FIXED}：{@code valid_start} <b>原样</b>，是个绝对时刻（可带时分秒）</li>
     *   <li>{@code RELATIVE + DAY}：领取日 + {@code delay_days} 天的 <b>00:00</b></li>
     *   <li>{@code RELATIVE + HOUR}：领取<b>时刻</b> + {@code delay_days} 天，<b>保留时分秒、不归零</b></li>
     * </ul>
     *
     * <p><b>为什么按天归零、按小时不归零</b>：「N 天」在用户脑子里是 N 个完整自然日，
     * 必须从零点起算；而「N 小时」的全部意义就是**从领到那一刻开始倒计时**。
     * 小时也归零的话，{@code delay_days = 0} 的 2 小时券在下午 3 点领到手，
     * 起点被抹成当天 00:00、终点就成了当天 02:00 —— <b>发出来就已经过期</b>，
     * 库里 UNUSED、页面显示可用、一进结算判过期（v3.110 修掉的正是这个）。
     *
     * <p>「起点归零 + 终点减一秒」是**按天的一整套动作**，按小时两样都不做。
     * 与 {@link #expireAtOf} 的 {@code − 1 秒} 是同一个适用范围的两半，改一半就出错。
     *
     * <p>历史：v3.102 曾把所有分支统一归零，治的是「12-08 20:43 发的 D=1 券落成 12-09 20:43、
     * 卡片只显示日期于是整个白天说今天生效却下不了单」那个 bug。那个结论对 {@code DAY} 仍然成立，
     * 但不能顺手复制给 {@code HOUR}。
     *
     * <p>{@code HOUR} 分支要先截到秒：{@code now()} 带纳秒、{@code DATETIME} 写库会截掉，
     * 内存值与库值差几百毫秒会让 {@code start_at <= now} 与 {@code expire_at <= now}
     * 在同一个瞬间给出相反结论。
     */
    LocalDateTime startAtOf(Coupon coupon, LocalDateTime receivedAt) {
        if (ValidType.FIXED.equals(coupon.getValidType())) {
            LocalDateTime start = coupon.getValidStart();
            return start == null ? receivedAt.toLocalDate().atStartOfDay() : start;
        }
        int delay = coupon.getDelayDays() == null ? 0 : coupon.getDelayDays();
        if (DurationUnit.isHour(coupon.getDurationUnit())) {
            // 保时分秒：2 小时券从领到那一刻起算
            return receivedAt.truncatedTo(ChronoUnit.SECONDS).plusDays(delay);
        }
        return receivedAt.toLocalDate().plusDays(delay).atStartOfDay();
    }

    /**
     * 这张券的到期时刻：发放时算好写死，之后判定只看这一列。
     *
     * <p>三个分支：
     * <ul>
     *   <li>{@code FIXED}：{@code valid_end} 原样</li>
     *   <li>{@code RELATIVE + DAY}：<b>{@code start_at + N 天 − 1 秒}</b></li>
     *   <li>{@code RELATIVE + HOUR}：<b>{@code start_at + N 小时}</b>，<b>不减 1 秒</b></li>
     * </ul>
     *
     * <p>为什么是 {@code start_at + N} 而不是「领取 + N」：后者会让延迟 {@code D} 天生效的券
     * 少掉 {@code D} 天可用期，商家按 N 天许诺、用户只拿到 N−D 天，事后没有任何地方能看出来。
     *
     * <p>为什么按天才要 {@code − 1 秒}：{@code start_at} 是 00:00，加满 N 天落在第 N+1 天的
     * 00:00。不减这一秒，券会多出一个零点瞬间；减掉才是第 N 天的 23:59:59，
     * 与固定期券的收尾时刻对齐，「生效后 N 天」就是**整整 N 个自然日**。
     * <b>小时制没有「第 N 个自然日」这个概念</b>，减 1 秒会让「2 小时券」变成 1:59:59。
     */
    LocalDateTime expireAtOf(Coupon coupon, LocalDateTime receivedAt) {
        if (ValidType.FIXED.equals(coupon.getValidType())) {
            LocalDateTime end = coupon.getValidEnd();
            return end == null ? receivedAt.toLocalDate().atTime(23, 59, 59) : end;
        }
        LocalDateTime startAt = startAtOf(coupon, receivedAt);
        int value = coupon.getDurationValue() == null ? 1 : coupon.getDurationValue();
        if (DurationUnit.isHour(coupon.getDurationUnit())) {
            return startAt.plusHours(value);
        }
        return startAt.plusDays(value).minusSeconds(1);
    }

    /** 查重键：前缀由**发起者**决定，与模板的 grantType 无关 */
    static String grantKey(Long couponId, String batchNo, Long userId) {
        return "manual:" + couponId + ":" + batchNo + ":" + userId;
    }

    private CouponView toView(Coupon coupon) {
        List<String> labels = new ArrayList<>();
        if (coupon.isCategoryScope() && coupon.getScopeValues() != null) {
            for (String value : coupon.getScopeValues().split(",")) {
                String trimmed = value.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                // 分类被停用后仍要显示名字：取字典当前值，缺项回退存值（需求 9 #16）
                labels.add(dictService.label(DictCodes.COMBO_CATEGORY, trimmed, trimmed));
            }
        }
        return new CouponView(coupon.getId(), coupon.getName(), coupon.getDeductionMode(),
                DeductionMode.label(coupon.getDeductionMode()),
                coupon.getThresholdAmount() == null ? 0 : coupon.getThresholdAmount(),
                coupon.getDiscountAmount(), coupon.getDiscountPercent(),
                coupon.getMaxDiscountAmount(),
                coupon.getScopeType(), ScopeType.label(coupon.getScopeType()),
                coupon.getScopeValues(),
                CouponCalc.scopeText(coupon, labels),
                coupon.getTotalQty() == null ? 0 : coupon.getTotalQty(),
                coupon.getIssuedQty() == null ? 0 : coupon.getIssuedQty(),
                coupon.getPerUserLimit() == null ? 0 : coupon.getPerUserLimit(),
                coupon.getValidType(), ValidType.label(coupon.getValidType()),
                coupon.getValidStart(), coupon.getValidEnd(),
                coupon.getDurationValue(), DurationUnit.of(coupon.getDurationUnit()),
                coupon.getDelayDays() == null ? 0 : coupon.getDelayDays(),
                coupon.getGrantType(), GrantType.label(coupon.getGrantType()),
                coupon.getStatus(), CouponStatus.label(coupon.getStatus()),
                coupon.getRemark(),
                CouponCalc.deductionText(coupon), CouponCalc.thresholdText(coupon),
                validRangeText(coupon));
    }

    private MyCouponRow toMyRow(UserCoupon item, Coupon coupon, String orderNo, LocalDateTime now) {
        boolean effective = item.getStartAt() == null || !item.getStartAt().isAfter(now);
        return new MyCouponRow(item.getId(), coupon.getId(), coupon.getName(),
                CouponCalc.deductionText(coupon), CouponCalc.thresholdText(coupon),
                scopeTextOf(coupon), item.getStatus(), CouponState.label(item.getStatus()),
                item.getReceivedAt(), item.getStartAt(), item.getExpireAt(),
                CouponCalc.yuan(coupon.getThresholdAmount() == null ? 0 : coupon.getThresholdAmount()),
                orderNo, item.getUsedAt(), effective);
    }

    /**
     * 「使用中」的券也要进不可用列表：它此刻确实用不了，理由必须说清楚。
     *
     * <p>直接不返回它，用户会以为系统吞了券；只显示「不可用」，他会反复点。
     */
    private UsableRow lockedRow(UserCoupon item, Coupon coupon,
                                List<com.xxxfhf.meal.order.domain.OrderItem> items) {
        int apply = CouponCalc.applyAmount(items, coupon);
        return new UsableRow(item.getId(), coupon.getId(), coupon.getName(),
                CouponCalc.deductionText(coupon), CouponCalc.thresholdText(coupon),
                scopeTextOf(coupon), item.getExpireAt(), false,
                "使用中：已被一张未完成的订单占用", apply, 0, 0,
                coupon.getThresholdAmount() == null ? 0 : coupon.getThresholdAmount());
    }

    private String scopeTextOf(Coupon coupon) {
        List<String> labels = new ArrayList<>();
        if (coupon.isCategoryScope() && coupon.getScopeValues() != null) {
            for (String value : coupon.getScopeValues().split(",")) {
                String trimmed = value.trim();
                if (!trimmed.isEmpty()) {
                    labels.add(dictService.label(DictCodes.COMBO_CATEGORY, trimmed, trimmed));
                }
            }
        }
        return CouponCalc.scopeText(coupon, labels);
    }

    /** 模板列表 / 详情的「有效期」一栏。商家侧一律到分钟 —— 对账要看精确时刻 */
    private static String validRangeText(Coupon coupon) {
        if (ValidType.FIXED.equals(coupon.getValidType())) {
            LocalDateTime start = coupon.getValidStart();
            LocalDateTime end = coupon.getValidEnd();
            if (start == null || end == null) {
                return "";
            }
            return MINUTE_FMT.format(start) + " 至 " + MINUTE_FMT.format(end);
        }
        Integer value = coupon.getDurationValue();
        if (value == null) {
            return "";
        }
        return relativeText(value, DurationUnit.of(coupon.getDurationUnit()),
                coupon.getDelayDays() == null ? 0 : coupon.getDelayDays());
    }

    /**
     * 相对期券的有效期文案。
     *
     * <p>{@code delayDays = 0} 时保持旧文案「领取后 N 天内有效」不动 —— 已发券的截图与
     * 历史文档都是这么写的，改它只会让对不上的人来问一次。
     * {@code > 0} 时两个数都要写出来，并且**写「生效后 N 天」而不是「领取后 N 天」**：
     * 后者在延迟生效的券上是错的（终点是 `start_at + N`）。
     *
     * <p>单位必须是「天」或「小时」，不能一律写「天」：一张 `HOUR = 2` 的券在列表上
     * 写着「领取后 2 天内有效」，商家会以为配错了、再去改一次，而其实配的是对的。
     */
    private static String relativeText(int value, String unit, int delayDays) {
        String span = value + " " + DurationUnit.label(unit);
        if (delayDays <= 0) {
            return "领取后 " + span + "内有效";
        }
        return "领取后 " + delayDays + " 天生效，生效后 " + span + "内有效";
    }

    private Map<Long, User> usersOf(List<Long> ids) {
        Set<Long> unique = new HashSet<>(ids);
        if (unique.isEmpty()) {
            return Map.of();
        }
        Map<Long, User> map = new HashMap<>();
        for (User user : userMapper.selectBatchIds(unique)) {
            map.put(user.getId(), user);
        }
        return map;
    }

    /**
     * 一张券对应的订单号：**used 优先、为空退回 lock**。
     *
     * <p>核销前 {@code used_order_id} 是空的（锁券写的是 {@code lock_order_id}），
     * 所以「使用中」的券只能从 lock 取号；反过来 {@code USED} 时两列都有值，
     * 直接取 lock 会显示成上一单。这条规则只写在这里一处 ——
     * 我的优惠券、核销明细、Excel 导出共用，两处各写一遍迟早有一处漏掉某一种状态。
     *
     * @return 查不到（订单被删 / 没单号）时为 null，调用方自行决定显示成空串还是「—」
     */
    private static String orderNoOf(UserCoupon item, Map<Long, String> orderNos) {
        Long orderId = item.getUsedOrderId() != null ? item.getUsedOrderId() : item.getLockOrderId();
        // 判空是必须的：orderNos 在「这批券一张都没用过」时是 Map.of()，不可变 Map 的
        // get(null) 直接抛 NPE —— 「一张券都没用过」正是最常见的状态
        return orderId == null ? null : orderNos.get(orderId);
    }

    private Map<Long, String> orderNosOf(List<UserCoupon> rows) {
        Set<Long> ids = new HashSet<>();
        for (UserCoupon row : rows) {
            if (row.getUsedOrderId() != null) {
                ids.add(row.getUsedOrderId());
            }
            // 「使用中」的券还没核销，used_order_id 是空的 —— 它此刻挂的是 lock_order_id。
            // 只收 used 的话，这类券的卡片永远拿不到单号，用户只看到一个「使用中」，
            // 既不知道是哪一单、也不知道这券还能不能回来。
            if (row.getLockOrderId() != null) {
                ids.add(row.getLockOrderId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, String> map = new HashMap<>();
        // 一次批量查（IN 由 MP 拼），只取订单号用 —— 不为了一列去写原生 SQL
        for (Order order : orderMapper.selectBatchIds(ids)) {
            map.put(order.getId(), order.getOrderNo());
        }
        return map;
    }

    private static String maskPhone(String phone) {
        return com.xxxfhf.meal.common.MaskUtil.phone(phone);
    }

    private static String displayOf(User user) {
        if (user.getNickName() != null && !user.getNickName().isBlank()) {
            return user.getNickName();
        }
        return user.getUsername() == null ? String.valueOf(user.getId()) : user.getUsername();
    }

    private static String auditLabel(String status) {
        return switch (status == null ? "" : status) {
            case AuditStatus.PENDING -> "待审核";
            case AuditStatus.REJECTED -> "审核未通过";
            case AuditStatus.DISABLED -> "已停用";
            case AuditStatus.DELETED -> "已注销";
            default -> "状态异常";
        };
    }

    private static int num(Object value) {
        return value == null ? 0 : ((Number) value).intValue();
    }

    private static String descOf(Coupon coupon) {
        return CouponCalc.thresholdText(coupon) + " / " + CouponCalc.deductionText(coupon);
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * 枚举入参统一转大写（{@code amount} → {@code AMOUNT}）。
     *
     * <p>券的枚举列（减免方式 / 范围 / 有效期类型 / 发放方式 / 状态）在库里、常量里、
     * 接口出参里一律<b>大写</b>；前端照旧用小写写表单值也不该 400，所以入口先归一化。
     * 不归一会怎样：保存时 {@code validateFace} 报「取值不对」（看得见），
     * 而列表按 {@code status='active'} 精确匹配会<b>一行都查不出来</b>（看不见，
     * 页面像没数据）。校验一律放在转换之后，库里只认一种写法。
     */
    private static String upper(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? null : trimmed.toUpperCase(java.util.Locale.ROOT);
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /* ==================== 视图 ==================== */

    /** 模板视图。券面的展示文案由服务端算好，两端不各拼一份 */
    public record CouponView(Long id, String name, String deductionMode, String deductionModeLabel,
                             int thresholdAmount, Integer discountAmount, Integer discountPercent,
                             Integer maxDiscountAmount, String scopeType, String scopeTypeLabel,
                             String scopeValues, String scopeText, int totalQty, int issuedQty,
                             int perUserLimit, String validType, String validTypeLabel,
                             LocalDateTime validStart, LocalDateTime validEnd,
                             Integer durationValue, String durationUnit,
                             int delayDays, String grantType, String grantTypeLabel, String status,
                             String statusLabel, String remark, String deductionText,
                             String thresholdText, String validRangeText) {
    }

    /** 效果统计 */
    public record CouponStats(int issued, int used, int locked, int expired, int revoked,
                              int unused, int discountTotal) {
    }

    /**
     * 发券结果。
     *
     * @param skipped      跳过的人数（已达限领 / 账号不可用 / 同批已发）
     * @param skippedDetail 逐条原因，页面上原样列出 —— 只说「跳过 3 人」商家会以为是系统抽风
     */
    public record GrantResult(String batchNo, int granted, int skipped, int failed,
                              List<String> skippedDetail, List<String> failedDetail) {
    }

    /** 券实例流水行 */
    public record RecordRow(Long id, Long couponId, String couponName, Long userId,
                            String nickName, String phone, String status, String statusLabel,
                            LocalDateTime receivedAt, LocalDateTime expireAt,
                            LocalDateTime usedAt, String orderNo, String batchNo,
                            Long operatorId, String operatorName, String revokeReason,
                            int releasedCount) {
    }

    /**
     * 我的券卡片。
     *
     * @param startAt   生效时刻；{@code effective = false} 时卡片上要写「X 月 X 日生效」
     * @param expireAt  到期时刻，**带时分秒**。「还有几天 / 是不是今天」由前端从它算
     * @param effective 此刻是否已生效（生效日之前不能用，但仍要在「未使用」页签里看得见）
     */
    public record MyCouponRow(Long itemId, Long couponId, String name, String deductionText,
                              String thresholdText, String scopeText, String status,
                              String statusLabel, LocalDateTime receivedAt, LocalDateTime startAt,
                              LocalDateTime expireAt, String thresholdYuan,
                              String orderNo, LocalDateTime usedAt, boolean effective) {

        /**
         * 临期文案与天数**都不在这里**：`expire_at` 本来就是绝对时刻，
         * 「还有几天」「是不是今天」「几点到期」全由前端 `utils/format.js` 的
         * `couponExpireHint()` 从它算出来。服务端再下发 `daysLeft` / `expireToday`
         * 就是把同一件事算两遍 —— 手机时钟与服务器差几小时时，两边会各说一句。
         */

        /** 生效提示：未生效才返回「12-10 生效」，已生效返回空串 */
        public String effectiveHint() {
            if (effective || startAt == null || !CouponState.UNUSED.equals(status)) {
                return "";
            }
            return CouponCalc.startText(startAt) + " 生效";
        }

        /** 已过期的副本：过期任务还没扫到，但用户看到的不该是「未使用」 */
        MyCouponRow expired() {
            return new MyCouponRow(itemId, couponId, name, deductionText, thresholdText, scopeText,
                    CouponState.EXPIRED, CouponState.label(CouponState.EXPIRED), receivedAt, startAt,
                    expireAt, thresholdYuan, orderNo, usedAt, effective);
        }
    }

    /** 我的优惠券三页签 */
    public record MyCoupons(List<MyCouponRow> unused, List<MyCouponRow> used,
                            List<MyCouponRow> expired, int availableCount, int totalCount) {
    }

    /** 确认页的一张可用/不可用券。`expireAt` 带时分秒，到期当天的措辞由前端拼 */
    public record UsableRow(Long itemId, Long couponId, String name, String deductionText,
                            String thresholdText, String scopeText, LocalDateTime expireAt,
                            boolean usable, String reason, int applyAmount,
                            int discountAmount, int shortfall, int thresholdAmount) {
    }

    /**
     * 确认页选券结果。
     *
     * @param bestDiscount 本次最多能减多少（分），用于「优惠」行右侧的「最多减 ¥X」提示
     */
    public record UsableCoupons(int usableCount, int bestDiscount, List<UsableRow> usable,
                                List<UsableRow> unusable) {
    }

    /** 新建 / 编辑模板的入参 */
    public record SaveCommand(String name, String deductionMode, Integer thresholdAmount,
                              Integer discountAmount, Integer discountPercent,
                              Integer maxDiscountAmount, String scopeType, String scopeValues,
                              Integer totalQty, Integer perUserLimit, String validType,
                              LocalDateTime validStart, LocalDateTime validEnd,
                              Integer durationValue, String durationUnit,
                              Integer delayDays, String grantType, String remark) {

        /**
         * v1.92 的 15 参形态：没有延迟天数 = 领取即生效。
         *
         * <p>保留它不是为了「少改几处测试」，而是因为「不传」本身就是合法语义 ——
         * v1.93 之前发的券全部是领取即生效，老版本网页后台（`admin/dist` 里的旧包）
         * 也不会传这个字段。缺字段时按 0 处理，比 400 更符合直觉：商家没选延迟，就是不想延迟。
         *
         * <p>v3.110 又加了一个 {@code durationUnit}，默认按 {@code DAY}：
         * 老前端只知道「N 天」，传上来的数值就该被当成天。
         */
        public SaveCommand(String name, String deductionMode, Integer thresholdAmount,
                           Integer discountAmount, Integer discountPercent,
                           Integer maxDiscountAmount, String scopeType, String scopeValues,
                           Integer totalQty, Integer perUserLimit, String validType,
                           LocalDateTime validStart, LocalDateTime validEnd, Integer durationValue,
                           String grantType, String remark) {
            this(name, deductionMode, thresholdAmount, discountAmount, discountPercent,
                    maxDiscountAmount, scopeType, scopeValues, totalQty, perUserLimit, validType,
                    validStart, validEnd, durationValue, DurationUnit.DAY, null, grantType, remark);
        }

        /**
         * v1.93 ~ v3.109 的 17 参形态：有延迟天数、没有时长单位。
         *
         * <p>同样按 {@code DAY} 兜底：那段时间只有「天」这一种粒度，
         * 传上来的一定是天数。**不能让它默认成 HOUR**，否则老后台配的「7」会变成 7 小时。
         */
        public SaveCommand(String name, String deductionMode, Integer thresholdAmount,
                           Integer discountAmount, Integer discountPercent,
                           Integer maxDiscountAmount, String scopeType, String scopeValues,
                           Integer totalQty, Integer perUserLimit, String validType,
                           LocalDateTime validStart, LocalDateTime validEnd, Integer durationValue,
                           Integer delayDays, String grantType, String remark) {
            this(name, deductionMode, thresholdAmount, discountAmount, discountPercent,
                    maxDiscountAmount, scopeType, scopeValues, totalQty, perUserLimit, validType,
                    validStart, validEnd, durationValue, DurationUnit.DAY, delayDays, grantType, remark);
        }
    }

    /**
     * 券核销明细的导出行。
     *
     * <p>不加 {@code @ExcelProperty} 而用字段名？不行 —— 表头必须是中文，
     * 所以每列都标了中文名。列顺序即这里声明的顺序。
     */
    public static class CouponExcelRow {

        @com.alibaba.excel.annotation.ExcelProperty("券名")
        private String couponName;

        @com.alibaba.excel.annotation.ExcelProperty("用户昵称")
        private String nickName;

        @com.alibaba.excel.annotation.ExcelProperty("手机号")
        private String phone;

        @com.alibaba.excel.annotation.ExcelProperty("状态")
        private String statusLabel;

        @com.alibaba.excel.annotation.ExcelProperty("发放时间")
        private String receivedAt;

        @com.alibaba.excel.annotation.ExcelProperty("到期时间")
        private String expireAt;

        @com.alibaba.excel.annotation.ExcelProperty("使用时间")
        private String usedAt;

        @com.alibaba.excel.annotation.ExcelProperty("订单号")
        private String orderNo;

        @com.alibaba.excel.annotation.ExcelProperty("发放批次")
        private String batchNo;

        public CouponExcelRow() {
        }

        public CouponExcelRow(String couponName, String nickName, String phone, String statusLabel,
                              String receivedAt, String expireAt, String usedAt, String orderNo,
                              String batchNo) {
            this.couponName = couponName;
            this.nickName = nickName;
            this.phone = phone;
            this.statusLabel = statusLabel;
            this.receivedAt = receivedAt;
            this.expireAt = expireAt;
            this.usedAt = usedAt;
            this.orderNo = orderNo;
            this.batchNo = batchNo;
        }

        public String getCouponName() {
            return couponName;
        }

        public String getNickName() {
            return nickName;
        }

        public String getPhone() {
            return phone;
        }

        public String getStatusLabel() {
            return statusLabel;
        }

        public String getReceivedAt() {
            return receivedAt;
        }

        public String getExpireAt() {
            return expireAt;
        }

        public String getUsedAt() {
            return usedAt;
        }

        public String getOrderNo() {
            return orderNo;
        }

        public String getBatchNo() {
            return batchNo;
        }
    }
}
