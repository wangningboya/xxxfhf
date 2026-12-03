package com.xxxfhf.meal.goods.controller;

import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.auth.RequirePerm;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.goods.domain.Dish;
import com.xxxfhf.meal.goods.service.DishService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * 菜品库维护（商家端）。小程序商家页与网页后台共用。
 *
 * 查询也要权限：菜品库属于经营配置，不是公开数据。
 */
@RestController
@RequestMapping("/admin/dish")
public class DishController {

    private final DishService dishService;

    public DishController(DishService dishService) {
        this.dishService = dishService;
    }

    /** 列表。status 留空查全部。 */
    @GetMapping("/list")
    @RequirePerm(Perms.DISH_MANAGE)
    public ApiResponse<List<Dish>> list(@RequestParam(required = false) String keyword,
                                        @RequestParam(required = false) String status) {
        return ApiResponse.ok(dishService.list(keyword, status));
    }

    @PostMapping("/save")
    @RequirePerm(Perms.DISH_MANAGE)
    public ApiResponse<Dish> save(@RequestBody DishService.DishCommand command) {
        return ApiResponse.ok(dishService.save(command));
    }

    /**
     * 补录前的预检：这条生效日会改到多少天、多少单的历史毛利。
     *
     * <p>为什么单独一个端点：补录是唯一能改写历史毛利的动作，必须让人**先看到数字再点确定**。
     * 存完再告知已经晚了——用户没有取消的机会。与保存接口共用同一个 {@code countAffected}，
     * 保证弹窗说的和存完算的是同一个数。
     *
     * @param effectiveFrom 生效的供餐日；空按今天（此时结果必为 0/0）
     */
    @GetMapping("/{id}/cost-impact")
    @RequirePerm(Perms.DISH_MANAGE)
    public ApiResponse<DishService.AffectedCost> costImpact(
            @PathVariable Long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate effectiveFrom) {
        return ApiResponse.ok(dishService.countAffected(id, effectiveFrom, LocalDate.now()));
    }

    /**
     * 成本版本列表：这道菜改过哪几次价、每版从哪天生效、谁改的、为什么。
     *
     * <p>为什么必须有这个端点：D 方案（成本版本化）把正确性押在「选对生效日」上，
     * 而补录入口原来只给了一个空日期框。看不到已有版本，就等于让人蒙着眼睛设计生效时间——
     * {@code operator_id} / {@code reason} 两列存了也没人能读。只读，没有编辑 / 删除端点：
     * 修改一律靠「再插一版」，删除会让「那天到底发生过什么」永久消失。
     */
    @GetMapping("/{id}/cost-history")
    @RequirePerm(Perms.DISH_MANAGE)
    public ApiResponse<DishService.DishCostHistoryView> costHistory(@PathVariable Long id) {
        return ApiResponse.ok(dishService.costHistory(id));
    }

    /** 启用 / 停用。停用不会影响已经把它配进盒饭的那些盒饭。 */
    @PostMapping("/status")
    @RequirePerm(Perms.DISH_MANAGE)
    public ApiResponse<Dish> updateStatus(@Valid @RequestBody StatusRequest request) {
        return ApiResponse.ok(dishService.updateStatus(request.dishId(), request.status()));
    }

    /** 删除。被盒饭引用时返回 409 并点名是哪几个盒饭。 */
    @PostMapping("/delete")
    @RequirePerm(Perms.DISH_MANAGE)
    public ApiResponse<Void> delete(@Valid @RequestBody IdRequest request) {
        dishService.delete(request.dishId());
        return ApiResponse.ok();
    }

    public record StatusRequest(
            @NotNull(message = "缺少菜品 ID") Long dishId,
            @NotBlank(message = "缺少目标状态") String status) {
    }

    public record IdRequest(@NotNull(message = "缺少菜品 ID") Long dishId) {
    }
}
