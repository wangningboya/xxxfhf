package com.xxxfhf.meal.role;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.role.domain.Role;
import com.xxxfhf.meal.role.mapper.RoleMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 内置角色权限对齐。
 *
 * <p>这个类的存在只为一件事故：{@code 02-data.sql} 重跑一次，库里「商家」角色的权限
 * 就被覆盖回脚本里那份手写清单，新加的权限项随即消失，表现是「菜单昨天还在，今天不见了」。
 * 所以这里钉的不是算法，是**沉默故障必须变成日志**。
 */
@ExtendWith(MockitoExtension.class)
class BuiltinRoleInitializerTest {

    @Mock
    private RoleMapper roleMapper;

    private BuiltinRoleInitializer initializer;

    @BeforeAll
    static void initTableInfo() {
        // 没有 MyBatis 上下文时 LambdaQueryWrapper 会抛 can not find lambda cache
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Role.class);
    }

    @BeforeEach
    void setUp() {
        initializer = new BuiltinRoleInitializer(roleMapper);
    }

    private static Role merchant(List<String> permissions) {
        Role role = new Role();
        role.setId(1L);
        role.setName(BuiltinRoleInitializer.MERCHANT_ROLE_NAME);
        role.setBuiltin(true);
        role.setPermissions(permissions);
        return role;
    }

    @Test
    @DisplayName("库里是完整的 20 项：不写库（幂等，别每次启动都更新一行）")
    void alreadyAlignedDoesNothing() {
        when(roleMapper.selectOne(any())).thenReturn(merchant(List.of(Perms.ALL)));

        initializer.run(null);

        verify(roleMapper, never()).updateById(any(Role.class));
    }

    @Test
    @DisplayName("顺序不同但内容相同：也不写库（集合语义，不是列表语义）")
    void sameSetDifferentOrderDoesNothing() {
        List<String> shuffled = new ArrayList<>(List.of(Perms.ALL));
        Collections.reverse(shuffled);
        when(roleMapper.selectOne(any())).thenReturn(merchant(shuffled));

        initializer.run(null);

        verify(roleMapper, never()).updateById(any(Role.class));
    }

    @Test
    @DisplayName("重跑 02-data.sql 后被覆盖回旧项数：启动时补回 task.view")
    void missingPermissionIsRestored() {
        List<String> stale = new ArrayList<>(List.of(Perms.ALL));
        stale.remove(Perms.TASK_VIEW);
        // 不写死数字：内置角色每加一个权限项，这里跟着走，否则每加一项就要来改一次
        assertThat(stale).hasSize(Perms.ALL.length - 1);
        Role role = merchant(stale);
        when(roleMapper.selectOne(any())).thenReturn(role);

        initializer.run(null);

        ArgumentCaptor<Role> captor = ArgumentCaptor.forClass(Role.class);
        verify(roleMapper).updateById(captor.capture());
        assertThat(captor.getValue().getPermissions())
                .containsExactlyInAnyOrderElementsOf(Arrays.asList(Perms.ALL));
    }

    @Test
    @DisplayName("库里多出代码里已没有的权限项：一并清掉（内置角色恒等于全部权限）")
    void unknownPermissionIsRemoved() {
        List<String> polluted = new ArrayList<>(List.of(Perms.ALL));
        polluted.add("legacy.ghost");
        when(roleMapper.selectOne(any())).thenReturn(merchant(polluted));

        initializer.run(null);

        ArgumentCaptor<Role> captor = ArgumentCaptor.forClass(Role.class);
        verify(roleMapper).updateById(captor.capture());
        assertThat(captor.getValue().getPermissions()).doesNotContain("legacy.ghost");
    }

    @Test
    @DisplayName("permissions 为 null（老库没填）：补齐而不是崩")
    void nullPermissionsIsFilled() {
        when(roleMapper.selectOne(any())).thenReturn(merchant(null));

        initializer.run(null);

        ArgumentCaptor<Role> captor = ArgumentCaptor.forClass(Role.class);
        verify(roleMapper).updateById(captor.capture());
        assertThat(captor.getValue().getPermissions()).hasSize(Perms.ALL.length);
    }

    @Test
    @DisplayName("找不到内置角色（还没跑初始化脚本）：跳过，不自己建")
    void noRoleSkips() {
        when(roleMapper.selectOne(any())).thenReturn(null);

        initializer.run(null);

        verify(roleMapper, never()).updateById(any(Role.class));
        verify(roleMapper, never()).insert(any(Role.class));
    }

    @Test
    @DisplayName("查询条件按角色名，不按写死的 id：脚本用自增主键")
    @SuppressWarnings("unchecked")
    void queriesByRoleName() {
        when(roleMapper.selectOne(any())).thenReturn(merchant(List.of(Perms.ALL)));

        initializer.run(null);

        // BaseMapper.selectOne 收的是 Wrapper<Role>，泛型擦除后只能先按 Wrapper 捕获再转型
        ArgumentCaptor<Wrapper<Role>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(roleMapper).selectOne(captor.capture());
        AbstractWrapper<?, ?, ?> wrapper = (AbstractWrapper<?, ?, ?>) captor.getValue();
        wrapper.getSqlSegment();
        assertThat(wrapper.getParamNameValuePairs().values())
                .contains(BuiltinRoleInitializer.MERCHANT_ROLE_NAME);
    }
}
