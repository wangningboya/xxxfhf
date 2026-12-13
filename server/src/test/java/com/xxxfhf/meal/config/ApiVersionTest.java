package com.xxxfhf.meal.config;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 接口路径版本化的唯一守卫（接口版本化方案 §5.8）。
 *
 * <p>显式写路径的好处是可读，代价是「漏写不报错」：少一个 {@code /v1} 就是那个接口 404，
 * 编译器不会说话，也没有任何 Web 层测试会红（本项目 71 个测试全是 service 层 mock，0 个 MockMvc）。
 * 这条测试就是那个「报错」。
 *
 * <p><b>判据是「调用方能否被通知到」，不是「这个类长得像不像内部接口」。</b>
 * 起初想按「有没有类级路径」豁免，实测 4 个无类级路径的类里只有 {@code DictController}
 * 真的无人调用；{@code MenuController}（点菜页/购物车/确认订单都在调）、
 * {@code ConfigController}（{@code app.js} 启动拉配置）、{@code RegionController}
 * （顾客填地址）全在顾客主链路上。判错一条就是线上白屏或点不了菜。
 *
 * <p>落在代码上按<b>路径首段</b>判定，于是混装类不需要按类白名单：
 * {@code RegionController} 里 {@code /region/v1/list} 加版本、{@code /admin/region/*} 不加，
 * 一条规则同时管住。
 *
 * <p>断言口径是「含独立的 {@code v<数字>} 段」，不写死 {@code v1}：
 * 第一次做 v2 时写成 {@code ^/v1/} 会误报，然后大概率被人改宽或删掉 —— 测试就是这样废掉的。
 */
class ApiVersionTest {

    /** 顾客侧资源：调用方是顾客，通知不到，必须版本化。 */
    private static final Set<String> VERSIONED = Set.of(
            "auth", "order", "coupon", "address", "message", "menu", "config", "region", "combo");

    /**
     * 内部 / 基础设施：调用方是商家、运营或容器，能被通知到，豁免。
     *
     * <p>{@code admin} 的豁免不是「不重要」，而是商家都是自己人、能当场让他重进；
     * 若给它加版本，商家旧包会当场 404，正在核销券/退款时被打断，反而更差。
     * 代价是失去旧包兼容的技术保障 —— 所以 {@code /admin/*} 另有一条纪律：
     * 只加不删、不改字段语义（接口版本化方案 §8.1），代码里没有东西能强制它。
     */
    private static final Set<String> EXEMPT = Set.of(
            "admin", "dict", "health", "ready", "error", "upload", "favicon.ico");

    private static final Pattern VERSION_SEGMENT = Pattern.compile("v\\d+");

    /** 类名 → 该类全部完整映射路径。扫描一次，两个用例共用。 */
    private static List<ClassPaths> all;

    @BeforeAll
    static void scanOnce() {
        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        // 精确按注解匹配：字符串 grep 会把 @RestControllerAdvice（GlobalExceptionHandler）
        // 一起命中，它不是 Controller、没有路径。
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));

        List<ClassPaths> found = new ArrayList<>();
        for (BeanDefinition bd : scanner.findCandidateComponents("com.xxxfhf.meal")) {
            try {
                Class<?> clazz = Class.forName(bd.getBeanClassName());
                found.add(new ClassPaths(clazz, pathsOf(clazz)));
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("扫到的类加载不了：" + bd.getBeanClassName(), e);
            }
        }
        all = List.copyOf(found);
        assertThat(all).as("一个 Controller 都没扫到，说明扫描根路径写错了").isNotEmpty();
    }

    @Test
    void customerFacingPathsCarryVersion() {
        List<String> violations = new ArrayList<>();
        for (ClassPaths cp : all) {
            for (String path : cp.paths) {
                if (!VERSIONED.contains(firstSegment(path))) {
                    continue;
                }
                boolean hasVersion = Arrays.stream(path.split("/"))
                        .anyMatch(s -> VERSION_SEGMENT.matcher(s).matches());
                if (!hasVersion) {
                    violations.add(cp.clazz.getSimpleName() + " -> " + path);
                }
            }
        }

        assertThat(violations)
                .as("顾客侧接口必须带 /v<数字> 段（小程序旧包靠它继续可用）")
                .isEmpty();
    }

    @Test
    void noUnclassifiedResourcePrefix() {
        List<String> unknown = new ArrayList<>();
        for (ClassPaths cp : all) {
            for (String path : cp.paths) {
                String seg = firstSegment(path);
                if (!VERSIONED.contains(seg) && !EXEMPT.contains(seg)) {
                    unknown.add(cp.clazz.getSimpleName() + " -> " + path);
                }
            }
        }

        assertThat(unknown)
                .as("新增资源前缀必须显式归类：加进 VERSIONED（顾客侧，要版本）或 EXEMPT（内部，豁免）。"
                        + "这条红是设计意图，不是要你把它改宽")
                .isEmpty();
    }

    // ---------- 反射取路径 ----------

    private static List<String> pathsOf(Class<?> clazz) {
        String[] prefixes = mappingPaths(clazz.getAnnotation(RequestMapping.class));
        List<String> out = new ArrayList<>();
        Set<String> dedup = new LinkedHashSet<>();
        for (Method m : clazz.getDeclaredMethods()) {
            String[] methodPaths = mappingPaths(m);
            if (methodPaths.length == 0) {
                continue;
            }
            if (prefixes.length == 0) {
                dedup.addAll(Arrays.asList(methodPaths));
            } else {
                for (String prefix : prefixes) {
                    for (String mp : methodPaths) {
                        dedup.add(join(prefix, mp));
                    }
                }
            }
        }
        out.addAll(dedup);
        return out;
    }

    /** 取方法上的映射路径；没有映射注解返回空数组。 */
    private static String[] mappingPaths(Method m) {
        GetMapping get = m.getAnnotation(GetMapping.class);
        if (get != null) {
            return nonEmpty(get.value(), get.path());
        }
        PostMapping post = m.getAnnotation(PostMapping.class);
        if (post != null) {
            return nonEmpty(post.value(), post.path());
        }
        PutMapping put = m.getAnnotation(PutMapping.class);
        if (put != null) {
            return nonEmpty(put.value(), put.path());
        }
        DeleteMapping del = m.getAnnotation(DeleteMapping.class);
        if (del != null) {
            return nonEmpty(del.value(), del.path());
        }
        RequestMapping rm = m.getAnnotation(RequestMapping.class);
        if (rm != null) {
            return nonEmpty(rm.value(), rm.path());
        }
        return new String[0];
    }

    /** 类级 {@code @RequestMapping} 的路径；没有注解或没写路径时返回空数组。 */
    private static String[] mappingPaths(RequestMapping rm) {
        return rm == null ? new String[0] : nonEmpty(rm.value(), rm.path());
    }

    /** {@code value} 与 {@code path} 是别名，哪个有值用哪个。 */
    private static String[] nonEmpty(String[] value, String[] path) {
        if (value.length > 0) {
            return value;
        }
        return path;
    }

    /**
     * 拼接类级与方法级路径。
     *
     * <p>本项目没有配置 {@code PathMatchConfigurer} 的前缀，所以完整路径就是纯字符串拼接；
     * 这也是 {@code addPathPrefix} 被否决的原因之一（它会把 {@code /v2/order} 叠成 {@code /v1/v2/order}）。
     */
    private static String join(String prefix, String path) {
        if (prefix.isEmpty()) {
            return path.isEmpty() ? "/" : path;
        }
        if (path.isEmpty()) {
            return prefix;
        }
        String a = prefix.endsWith("/") ? prefix.substring(0, prefix.length() - 1) : prefix;
        String b = path.startsWith("/") ? path : "/" + path;
        return a + b;
    }

    /** {@code /region/v1/list} → {@code region}；{@code /health} → {@code health}。 */
    private static String firstSegment(String path) {
        String p = path.startsWith("/") ? path.substring(1) : path;
        int slash = p.indexOf('/');
        return slash < 0 ? p : p.substring(0, slash);
    }

    private record ClassPaths(Class<?> clazz, List<String> paths) {
    }
}
