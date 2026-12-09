package com.xxxfhf.meal.coupon.mapper;

import com.xxxfhf.meal.coupon.domain.CouponState;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mapper 里写死的状态字面量必须与 {@link CouponState} 常量一致。
 *
 * <p>为什么要专门钉这一条：条件更新的 WHERE 里写的是 SQL 字面量，常量改了大写、
 * SQL 还是小写时，<b>更新永远影响 0 行，接口不报错</b> —— 表现成「券明明有却用不了」
 * 或者「取消订单后券还是使用中」。这类错只在真机上出现，单测若不读注解根本发现不了。
 *
 * <p>只做字符串包含判断，不解析 SQL：这不是 SQL 测试，是**两处字面量的对账**。
 */
class UserCouponMapperSqlTest {

    private static String allSql() {
        StringBuilder sql = new StringBuilder();
        for (Method method : UserCouponMapper.class.getDeclaredMethods()) {
            Update update = method.getAnnotation(Update.class);
            if (update != null) {
                sql.append(String.join("\n", update.value())).append('\n');
            }
            Select select = method.getAnnotation(Select.class);
            if (select != null) {
                sql.append(String.join("\n", select.value())).append('\n');
            }
        }
        return sql.toString();
    }

    @Test
    @DisplayName("Mapper 里的状态字面量与 CouponState 常量完全一致（大小写也要一致）")
    void statusLiteralsMatchConstants() {
        String sql = allSql();

        assertThat(sql).contains("'" + CouponState.UNUSED + "'");
        assertThat(sql).contains("'" + CouponState.LOCKED + "'");
        assertThat(sql).contains("'" + CouponState.USED + "'");
        assertThat(sql).contains("'" + CouponState.EXPIRED + "'");
        assertThat(sql).contains("'" + CouponState.REVOKED + "'");

        // 小写写法的残留：条件更新会永远匹配不到，且不报错。
        // 券域枚举一律大写（与 order.status 那套小写不同，两个模块各定各的）
        assertThat(sql).doesNotContain("'unused'", "'locked'", "'used'", "'expired'", "'revoked'");
    }

    /**
     * 锁券必须同时判两列：只判 {@code expire_at} 会让未生效的券被锁。
     *
     * <p>退回这一侧 v3.107 起**两列都不写** —— 有效期一个字不动。
     * 所以这里断的是「它没在写时刻」：既不能有顺延，也不能有「原样写回」的
     * {@code start_at = #{...}}（后者看起来无害，实际上是给下一版加顺延留好了口子）。
     */
    @Test
    @DisplayName("锁券同时判 start_at 与 expire_at；退回不写时刻（有效期不变）")
    void timeColumnsAreBothCovered() {
        String lock = sqlOf("lockForOrder");
        assertThat(lock).contains("start_at <=").contains("expire_at >");

        String release = sqlOf("releaseItem");
        // 退回：只改状态与占用信息
        assertThat(release).contains("status = 'UNUSED'").contains("lock_order_id = NULL");
        assertThat(release).doesNotContain("start_at =").doesNotContain("expire_at =");
    }

    /**
     * 「退回即过期」那条 SQL 与「退回成未使用」是同一条的两种落点，条件必须一模一样。
     *
     * <p>三条断言各挡一种改坏：
     * <ul>
     *   <li>{@code doesNotContain} 时刻：这里最容易顺手补一个 {@code expire_at = ...}；</li>
     *   <li>{@code AND status = 'LOCKED'}：**少了它就是「已核销的券能被退回成未使用」** ——
     *       一笔已完成的订单被重复结算时，用户白拿回一张用过的券，而没有一行代码会报错；</li>
     *   <li>{@code lock_order_id = #{orderId}}：少了它就变成「按券 id 退回」，
     *       别的订单占着的同一张券会被这单放掉。</li>
     * </ul>
     */
    @Test
    @DisplayName("退回的两条 SQL 只改状态、且都带「本单 + 仍是 LOCKED」双条件")
    void releaseSqlsAreGuardedTheSameWay() {
        for (String method : new String[]{"releaseItem", "expireItem"}) {
            String sql = sqlOf(method);
            assertThat(sql)
                    .as("%s 必须只动状态与占用信息", method)
                    .doesNotContain("start_at =")
                    .doesNotContain("expire_at =")
                    // 退回次数要累加：这张券被「下单-取消」折腾了几次，只能从这里看出来
                    .contains("released_count = released_count + 1");
            assertThat(sql)
                    .as("%s 必须锁住本单且仍是 LOCKED，否则已核销的券能被退回", method)
                    .contains("lock_order_id = #{orderId}")
                    .contains("status = 'LOCKED'");
        }
    }

    /**
     * 过期任务拆成「先查后更」之后，两条 SQL 各承担一半职责：
     * 查只认 {@code UNUSED}（**刻意不碰 LOCKED**）、按 id 游标翻页；更只认状态条件。
     */
    @Test
    @DisplayName("过期任务：查只扫 UNUSED 且用 id 游标；更只认状态条件")
    void expireQueriesTargetUnusedOnly() {
        String select = sqlOfSelect("selectDue");
        assertThat(select).contains("status = 'UNUSED'");
        // LOCKED 的券到期了也不能动：正被一张订单占着，改了就核销不上
        assertThat(select).doesNotContain("'LOCKED'");
        // 游标分页：offset 会在边跑边改时整体前移、导致漏扫
        assertThat(select).contains("id > #{lastId}").doesNotContain("OFFSET");

        String update = sqlOf("expireItemAuto");
        assertThat(update).contains("status = 'EXPIRED'").contains("status = 'UNUSED'");
    }

    private static String sqlOf(String methodName) {
        for (Method method : UserCouponMapper.class.getDeclaredMethods()) {
            if (!method.getName().equals(methodName)) {
                continue;
            }
            Update update = method.getAnnotation(Update.class);
            assertThat(update).as(methodName + " 上必须有 @Update").isNotNull();
            return String.join("\n", update.value());
        }
        throw new AssertionError("找不到方法 " + methodName);
    }

    private static String sqlOfSelect(String methodName) {
        for (Method method : UserCouponMapper.class.getDeclaredMethods()) {
            if (!method.getName().equals(methodName)) {
                continue;
            }
            Select select = method.getAnnotation(Select.class);
            assertThat(select).as(methodName + " 上必须有 @Select").isNotNull();
            return String.join("\n", select.value());
        }
        throw new AssertionError("找不到方法 " + methodName);
    }
}
