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
     * 时间条件必须两列都在：锁券只判 {@code expire_at} 会让未生效的券被锁，
     * 退回只写 {@code expire_at} 会让可用窗口越退越长。两处都不报错，只在事后对账时现形。
     */
    @Test
    @DisplayName("锁券同时判 start_at 与 expire_at；退回两列一起写")
    void timeColumnsAreBothCovered() {
        String lock = sqlOf("lockForOrder");
        assertThat(lock).contains("start_at <=").contains("expire_at >");

        String release = sqlOf("releaseItem");
        assertThat(release).contains("start_at = #{newStartAt}").contains("expire_at = #{newExpireAt}");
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
}
