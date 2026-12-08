package com.xxxfhf.meal.coupon.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xxxfhf.meal.coupon.domain.UserCoupon;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 用户券。
 *
 * <p>两个条件更新必须写在 SQL 里，不能退化成「先 select 判断、再 update」：
 * 两个并发请求会同时读到 {@code unused}，都判定通过，然后都扣掉。
 * 这种 bug 在压测里表现正常，只在两个人同一秒下单时出现，而后果是一张券付了两份钱。
 *
 * <p><b>状态字面量只有这一处</b>（{@code domain.CouponState} 是另一处，两者必须一致，
 * 由 {@code UserCouponMapperSqlTest} 钉住）。不写成 {@code " + CouponState.UNUSED + "} 拼进去：
 * 注解里的 SQL 就该是一段能直接粘贴到客户端跑的文本，拼出来的东西 grep 不到。
 */
@Mapper
public interface UserCouponMapper extends BaseMapper<UserCoupon> {

    /**
     * 锁券：把 {@code UNUSED} 改成 {@code LOCKED}，条件全部写在 WHERE 里。
     *
     * <p>影响行数为 0 即「这张券已被用掉 / 已过期 / 不属于这个人」，调用方据此抛 400。
     * <b>不做「先查后改」</b>，理由见类注释。
     *
     * <p>{@code start_at <= ?} 与 {@code expire_at > ?} 两个条件缺一不可：只判到期会让
     * 「领了还没到生效日」的券照样能锁；只判生效则过期券能被用掉。都用服务端时间，
     * 与截单判定同一条规矩（客户端时钟不可信）。
     *
     * @return 影响行数，1 = 锁成功，0 = 券不可用
     */
    @Update("""
            UPDATE user_coupon
               SET status = 'LOCKED', lock_order_id = #{orderId}, locked_at = #{now}
             WHERE id = #{couponItemId}
               AND user_id = #{userId}
               AND status = 'UNUSED'
               AND start_at <= #{now}
               AND expire_at > #{now}
            """)
    int lockForOrder(@Param("couponItemId") Long couponItemId,
                     @Param("userId") Long userId,
                     @Param("orderId") Long orderId,
                     @Param("now") LocalDateTime now);

    /**
     * 核销：{@code LOCKED → USED}。
     *
     * <p>二次校验 `lock_order_id` 与 `status`：订单状态被并发推进两次时，
     * 第二次到这里已经改不动了，影响行数 0 —— 调用方只记 WARN，不报错。
     *
     * @return 影响行数
     */
    @Update("""
            UPDATE user_coupon
               SET status = 'USED', used_order_id = #{orderId}, used_at = #{now}
             WHERE lock_order_id = #{orderId}
               AND status = 'LOCKED'
            """)
    int markUsedByOrder(@Param("orderId") Long orderId, @Param("now") LocalDateTime now);

    /**
     * 退回：{@code LOCKED → UNUSED}，并写新的生效与到期时刻。
     *
     * <p>{@code start_at} / {@code expire_at} 由调用方按「顺延被锁定时长」算好传进来 ——
     * 相对期券 {@code 原值 + (释放时刻 − locked_at)}，**两列一起推**；固定期券原样不动。
     * <b>不能在这里写 SQL 算</b>：顺延公式一旦有两份实现，正是「反复取消让券永久续命」的入口。
     * <b>也不能只推 {@code expire_at}</b>：可用窗口 = expire − start，只推终点等于每取消一次
     * 就白赚一段可用时间，那是续命的另一种写法。
     *
     * <p>逐张更新而不是按 {@code lock_order_id} 批量：一张订单只该锁一张券，
     * 但真出现两行（数据异常）时，批量更新会把没算顺延的那张一起改掉。
     */
    @Update("""
            UPDATE user_coupon
               SET status = 'UNUSED', lock_order_id = NULL, locked_at = NULL,
                   start_at = #{newStartAt}, expire_at = #{newExpireAt},
                   released_count = released_count + 1
             WHERE id = #{itemId}
               AND lock_order_id = #{orderId}
               AND status = 'LOCKED'
            """)
    int releaseItem(@Param("itemId") Long itemId, @Param("orderId") Long orderId,
                    @Param("newStartAt") LocalDateTime newStartAt,
                    @Param("newExpireAt") LocalDateTime newExpireAt);

    /**
     * 退回即过期：固定期券在订单取消/拒单时活动已结束。
     *
     * <p>置 {@code EXPIRED} 而不是 {@code UNUSED}：活动结束就是结束，
     * 退回一张已过期的券，用户下次下单会发现「我明明有张券」却用不了，然后来问。
     */
    @Update("""
            UPDATE user_coupon
               SET status = 'EXPIRED', lock_order_id = NULL, locked_at = NULL,
                   released_count = released_count + 1
             WHERE id = #{itemId}
               AND lock_order_id = #{orderId}
               AND status = 'LOCKED'
            """)
    int expireItem(@Param("itemId") Long itemId, @Param("orderId") Long orderId);

    /**
     * 发行总量占位：{@code issued_qty + N} 且不超总量。
     *
     * <p>影响行数 = 0 即超量，**整批拒绝、不做部分发放** —— 部分发放会让商家
     * 不知道到底差几张，而「发了 87 张、应该发 100 张」这种差额在群里根本对不出来。
     *
     * @param count 本次要发的张数
     * @return 影响行数（1 = 占位成功）
     */
    @Update("""
            UPDATE coupon
               SET issued_qty = issued_qty + #{count}
             WHERE id = #{couponId}
               AND (total_qty = 0 OR issued_qty + #{count} <= total_qty)
            """)
    int occupyIssueQty(@Param("couponId") Long couponId, @Param("count") int count);

    /**
     * 撤回：{@code UNUSED → REVOKED}，条件全部在 WHERE 里。
     *
     * <p>只有未使用的券可撤回。{@code LOCKED}（已被订单占用）、{@code USED}（已核销）一律不行 ——
     * 撤回已用的券等于事后改账。影响行数 0 即「状态已变」，调用方据此给出人话。
     *
     * @return 影响行数
     */
    @Update("""
            UPDATE user_coupon
               SET status = 'REVOKED', operator_id = #{operatorId}, revoke_reason = #{reason}
             WHERE id = #{itemId}
               AND status = 'UNUSED'
            """)
    int revokeUnused(@Param("itemId") Long itemId, @Param("operatorId") Long operatorId,
                     @Param("reason") String reason);

    /**
     * 过期任务：{@code UNUSED} 且已过到期时刻 → {@code EXPIRED}。
     *
     * <p>条件更新，重复执行无副作用（第二次扫到 0 行）。**不碰 LOCKED**：
     * 使用中的券到期了也不能改状态 —— 它正被一张订单占着，那张单完成后要记「已使用」，
     * 中途把它改成过期，订单完成时就没有券可核销了。
     *
     * @param limit 单次最多处理多少行，避免一次锁住大量行
     * @return 影响行数
     */
    @Update("""
            UPDATE user_coupon
               SET status = 'EXPIRED'
             WHERE status = 'UNUSED'
               AND expire_at < #{now}
             LIMIT #{limit}
            """)
    int expireOverdue(@Param("now") LocalDateTime now, @Param("limit") int limit);

    /**
     * 撤回后归还总量额度：撤回的券不该继续占着发行总量，
     * 否则「发 100 张、撤回 10 张」之后商家再也发不出新的 10 张。
     */
    @Update("""
            UPDATE coupon
               SET issued_qty = GREATEST(issued_qty - #{count}, 0)
             WHERE id = #{couponId}
            """)
    int giveBackIssueQty(@Param("couponId") Long couponId, @Param("count") int count);

    /**
     * 单张券各状态的数量。
     *
     * <p>用 {@code GROUP BY status} 而不是 {@code SUM(status='USED')} 五个表达式：
     * 后者每加一个状态就要改一次 SQL，而状态机将来还会加态 ——
     * 一份状态列表在枚举与 SQL 里各存一遍，迟早对不齐（这类错还不报错）。
     * 缺哪个态就是「0 张」，由调用方按 {@code CouponState} 常量取值，查不到即 0。
     *
     * @return 每行 {@code {status, cnt}}；一张都没发的券返回空列表
     */
    @Select("""
            SELECT status, COUNT(*) AS cnt
              FROM user_coupon
             WHERE coupon_id = #{couponId}
             GROUP BY status
            """)
    List<Map<String, Object>> countByStatus(@Param("couponId") Long couponId);

    /**
     * 已核销券带来的让利额（分）。
     *
     * <p>按**核销订单的 {@code discount_amount} 之和**，不是「张数 × 券面额」：
     * 一张「满 20 减 3」用在 18 元的单上可能只减了 1.5 元，按券面额算出来的是虚数。
     */
    @Select("""
            SELECT COALESCE(SUM(o.discount_amount), 0) AS discountTotal
              FROM user_coupon uc
              JOIN `order` o ON o.id = uc.used_order_id
             WHERE uc.coupon_id = #{couponId}
               AND uc.status = 'USED'
            """)
    Map<String, Object> sumUsedDiscount(@Param("couponId") Long couponId);
}
