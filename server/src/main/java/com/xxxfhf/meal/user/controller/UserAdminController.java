package com.xxxfhf.meal.user.controller;

import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.auth.RequirePerm;
import com.xxxfhf.meal.auth.UserContext;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.common.PageResult;
import com.xxxfhf.meal.role.service.RoleService;
import com.xxxfhf.meal.user.service.UserAuditService;
import com.xxxfhf.meal.user.service.UserDirectoryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 用户审核（商家端）。小程序商家页与网页后台共用这一套接口。
 *
 * 权限分工：列表只读用 user.view，通过 / 驳回 / 停用 / 改手机号 / 指定为商家用 user.audit，
 * 物理删除用单独拆出来的 user.delete（不可撤销，不该跟日常审核混一个权限），
 * 踢出商家用 user.demote（收回权限，与授予分开）。
 */
@RestController
@RequestMapping("/admin/user")
public class UserAdminController {

    private final UserAuditService userAuditService;
    private final UserDirectoryService userDirectoryService;
    private final RoleService roleService;

    public UserAdminController(UserAuditService userAuditService,
                               UserDirectoryService userDirectoryService,
                               RoleService roleService) {
        this.userAuditService = userAuditService;
        this.userDirectoryService = userDirectoryService;
        this.roleService = roleService;
    }

    /** 用户列表。默认查全部，可按审核状态与昵称 / 手机号筛。 */
    @GetMapping("/list")
    @RequirePerm({Perms.USER_VIEW, Perms.USER_AUDIT})
    public ApiResponse<PageResult<UserAuditService.UserRow>> list(
            @RequestParam(required = false) String auditStatus,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(PageResult.of(
                userAuditService.list(auditStatus, keyword, page, pageSize)));
    }

    /**
     * 全量用户名录（v3.123 / `N-119`）：顾客与商家账号一起出。
     *
     * <p>与 {@link #list} 的分工是**两种口径，不是一个开关**：那份写死
     * {@code user_type = customer}（群成员审核口径，网页后台用户管理与小程序「用户审核」页在用），
     * 这份不过滤类型 —— 商家也会下单、也有地址，被「指定为商家」就地升级（D-26）的人
     * 不能从名录里消失。
     *
     * <p>权限沿用旧地址域接口的 `user.address` / `user.view`（与工作台卡片显隐的
     * `can.users` 一致），**不加 `user.audit`**：本页还要调 `/admin/address/list`（只认
     * `user.address`），只给审核权限的账号进来会得到一个「名录能看、点开地址就 403」的半残页面。
     *
     * <p>当前调用方只有小程序「用户与地址」页。发券选人走 `/admin/coupon/users`，
     * 两者共用 `UserDirectoryService.pageAll`，只是权限不同。
     */
    @GetMapping("/all")
    @RequirePerm({Perms.USER_ADDRESS, Perms.USER_VIEW})
    public ApiResponse<PageResult<UserDirectoryService.UserRow>> all(
            @RequestParam(required = false) String auditStatus,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.ok(
                userDirectoryService.pageAll(auditStatus, keyword, page, pageSize));
    }

    /** 审核：approve / reject / disable / enable。reject 必须带原因。 */
    @PostMapping("/audit")
    @RequirePerm(Perms.USER_AUDIT)
    public ApiResponse<UserAuditService.UserRow> audit(@Valid @RequestBody AuditRequest request) {
        return ApiResponse.ok(userAuditService.audit(
                UserContext.userId(), request.userId(), request.action(), request.reason()));
    }

    /** 商家代填 / 修改用户手机号。 */
    @PostMapping("/phone")
    @RequirePerm(Perms.USER_AUDIT)
    public ApiResponse<UserAuditService.UserRow> updatePhone(@Valid @RequestBody PhoneRequest request) {
        return ApiResponse.ok(userAuditService.updatePhone(
                UserContext.userId(), request.userId(), request.phone()));
    }

    /**
     * 物理删除用户（含名下地址）。不可撤销。
     *
     * 有任意订单会返回 409 拒绝；商家账号即使直接调也删不掉（服务端只接受 customer）。
     * 返回值为连带删除的条数。
     */
    @PostMapping("/delete")
    @RequirePerm(Perms.USER_DELETE)
    public ApiResponse<Integer> delete(@Valid @RequestBody DeleteRequest request) {
        return ApiResponse.ok(userAuditService.delete(UserContext.userId(), request.userId()));
    }

    /**
     * 指定为商家（需求 4.17）。把已有微信顾客就地升级为商家账号：
     * 设后台账号 / 密码 / 角色，审核状态一律置为 approved。
     *
     * <p>服务端只接受 customer：已经是商家的行再调直接报错。openid 等原有字段不动，
     * 升级后该用户的微信打开小程序即以商家身份进入。
     */
    @PostMapping("/promote")
    @RequirePerm(Perms.USER_AUDIT)
    public ApiResponse<Void> promote(@Valid @RequestBody PromoteRequest request) {
        userAuditService.promote(UserContext.userId(), request.userId(),
                request.username(), request.password(), request.roleIds());
        return ApiResponse.ok();
    }

    /**
     * 踢出商家（需求 4.17 / v3.115）：把商家账号就地降级回微信顾客。
     *
     * <p>挂单独拆出来的 user.demote：降级是收回权限的破坏性动作，与「指定为商家」的 user.audit 分开授予。
     * <p>三种情况服务端直接拒：踢自己（400）、目标不是商家（400）、账号没有微信身份（400，
     * 踢完没有任何登录入口）—— 前端不渲染按钮只是体验，边界在这里。
     */
    @PostMapping("/demote")
    @RequirePerm(Perms.USER_DEMOTE)
    public ApiResponse<Void> demote(@Valid @RequestBody DemoteRequest request) {
        userAuditService.demote(UserContext.userId(), request.userId());
        return ApiResponse.ok();
    }

    /**
     * 重置商家账号密码（v1.53 / `F-J12`）。挂 user.audit：能管账号的人才能改口令。
     *
     * <p>明文只在请求体里存在一次，服务端算完 BCrypt 就丢；响应不带任何密码信息。
     */
    @PostMapping("/password")
    @RequirePerm(Perms.USER_AUDIT)
    public ApiResponse<Void> resetPassword(@Valid @RequestBody PasswordRequest request) {
        userAuditService.resetMerchantPassword(UserContext.userId(),
                request.userId(), request.password());
        return ApiResponse.ok();
    }

    /** 角色下拉选项（仅 id + 名称）。挂 user.audit：能指定商家的人不一定能管角色。 */
    @GetMapping("/role-options")
    @RequirePerm(Perms.USER_AUDIT)
    public ApiResponse<List<RoleService.RoleOption>> roleOptions() {
        return ApiResponse.ok(roleService.options());
    }

    /**
     * 商家账号列表（「用户管理 → 商家用户」页签）。
     *
     * <p>查看挂 user.view / user.audit 任一（与页面菜单可见性一致）；
     * 分配角色与解除锁定走 /admin/role/* 那两个接口（D-28 放宽到 user.audit），
     * 这里只出数据。实现复用 RoleService.accounts()，与「账号授权」同一份数据口径，
     * 不另造一份聚合逻辑。
     */
    @GetMapping("/merchants")
    @RequirePerm({Perms.USER_VIEW, Perms.USER_AUDIT})
    public ApiResponse<List<RoleService.AccountRow>> merchants() {
        return ApiResponse.ok(roleService.accounts());
    }

    /**
     * 查看某个用户的完整手机号。
     *
     * <p>列表一律给掩码，这里是唯一的明文出口：一次一个用户、写一条操作记录。
     * 权限单独拆成 user.phone.view —— 能审核用户不等于能拿到所有人的号码。
     */
    @GetMapping("/{userId}/phone")
    @RequirePerm(Perms.USER_PHONE_VIEW)
    public ApiResponse<String> phone(@PathVariable Long userId) {
        return ApiResponse.ok(userAuditService.fullPhone(UserContext.userId(), userId));
    }

    public record AuditRequest(
            @NotNull(message = "缺少用户 ID") Long userId,
            @NotBlank(message = "缺少审核动作") String action,
            @Size(max = 200, message = "驳回原因最多 200 字") String reason) {
    }

    public record DeleteRequest(@NotNull(message = "缺少用户 ID") Long userId) {
    }

    public record DemoteRequest(@NotNull(message = "缺少用户 ID") Long userId) {
    }

    public record PhoneRequest(
            @NotNull(message = "缺少用户 ID") Long userId,
            @NotBlank(message = "请输入手机号")
            @Size(max = 20, message = "手机号过长") String phone) {
    }

    public record PasswordRequest(
            @NotNull(message = "缺少用户 ID") Long userId,
            @NotBlank(message = "请输入新密码")
            @Size(min = 6, max = 64, message = "登录密码长度须在 6 ~ 64 位之间") String password) {
    }

    public record PromoteRequest(
            @NotNull(message = "缺少用户 ID") Long userId,
            @NotBlank(message = "请输入登录账号")
            @Size(min = 2, max = 64, message = "登录账号长度须在 2 ~ 64 字符之间") String username,
            @NotBlank(message = "请输入登录密码")
            @Size(min = 6, max = 64, message = "登录密码长度须在 6 ~ 64 位之间") String password,
            @NotEmpty(message = "请至少选择一个后台角色") List<Long> roleIds) {
    }
}
