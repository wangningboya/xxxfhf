package com.xxxfhf.meal.role;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.role.domain.Role;
import com.xxxfhf.meal.role.mapper.RoleMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 把内置「商家」角色的权限项对齐到代码里的 {@link Perms#ALL}。
 *
 * <p><b>为什么需要这一步</b>：内置角色的权限是不可编辑的（{@code RoleService.save}
 * 只允许改它的名称），所以「内置角色 = 全部权限项」本应恒成立。但实际有两个地方会
 * 让它不成立：
 * <ol>
 *   <li>{@code 02-data.sql} 里这份清单是手写的 JSON 数组。加权限项时漏改那个数组，
 *       新权限就只存在于代码里；</li>
 *   <li>更隐蔽的是：那条 INSERT 带 {@code ON DUPLICATE KEY UPDATE permissions = VALUES(permissions)}，
 *       重跑一次初始化脚本就会把库里的权限**覆盖回清单内容**。于是表现为「昨天还能看到的
 *       菜单，重跑了 SQL 就不见了」，而菜单项消失和 SQL 之间毫无直觉联系。</li>
 * </ol>
 *
 * <p><b>为什么不干脆让 SQL 用代码生成</b>：初始化脚本要能被 DBA 单独执行（不启应用），
 * 所以它得自带完整清单。两边都写是刻意的，这里做的是让「两边不一致」不再是静默故障。
 *
 * <p><b>为什么告警而不是静默修</b>：能出现不一致，说明库被人动过或被旧脚本覆盖过。
 * 静默修掉会让「谁改了我的权限」永远查不出来；打一条 WARN 带上补了什么、去了什么，
 * 下次再出现能在日志里对上时间。
 *
 * <p>幂等：集合相等时直接返回，不写库、不刷日志。
 */
@Component
public class BuiltinRoleInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(BuiltinRoleInitializer.class);

    /**
     * 内置商家角色的名称，与 {@code deploy/mysql/init/02-data.sql} 的种子数据对应。
     *
     * <p>角色主键是数据库自增 BIGINT，脚本里不写死 id，所以只能按名称查。
     * 这里公开给 {@code AdminAccountInitializer} 复用：两处各写一份字面量，
     * 改名字时必漏一处，而漏的那一处表现为「启动后商家没角色」。
     */
    public static final String MERCHANT_ROLE_NAME = "商家";

    private final RoleMapper roleMapper;

    public BuiltinRoleInitializer(RoleMapper roleMapper) {
        this.roleMapper = roleMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        Role role = roleMapper.selectOne(Wrappers.<Role>lambdaQuery()
                .eq(Role::getName, MERCHANT_ROLE_NAME)
                .last("LIMIT 1"));
        if (role == null) {
            // 全新库还没执行初始化脚本：不自己建角色，让初始化流程保持单一入口
            log.warn("未找到内置角色「{}」，跳过权限对齐（请先执行 deploy/mysql/init/02-data.sql）",
                    MERCHANT_ROLE_NAME);
            return;
        }

        List<String> expected = List.of(Perms.ALL);
        List<String> current = role.getPermissions() == null ? List.of() : role.getPermissions();
        if (new HashSet<>(current).equals(new HashSet<>(expected))) {
            return;
        }

        Set<String> missing = new LinkedHashSet<>(expected);
        missing.removeAll(current);
        Set<String> extra = new LinkedHashSet<>(current);
        extra.removeAll(expected);

        role.setPermissions(expected);
        roleMapper.updateById(role);

        log.warn("内置角色「{}」权限项与代码不一致，已对齐：{} 项 → {} 项，补 {}，去 {}",
                MERCHANT_ROLE_NAME, current.size(), expected.size(), missing, extra);
    }
}
