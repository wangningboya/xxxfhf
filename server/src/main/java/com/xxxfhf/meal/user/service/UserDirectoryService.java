package com.xxxfhf.meal.user.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xxxfhf.meal.common.MaskUtil;
import com.xxxfhf.meal.common.PageResult;
import com.xxxfhf.meal.user.domain.AuditStatus;
import com.xxxfhf.meal.user.domain.User;
import com.xxxfhf.meal.user.mapper.UserMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 全量用户名录（v3.123 / 需求 `N-119`）。
 *
 * <p>**一个实现，两个出口** —— 本方法同时供下面两个 controller 调用，口径只有一份：
 * <ul>
 *   <li>{@code GET /admin/user/all}（{@code user.address} / {@code user.view}）——
 *       小程序「用户与地址」页（{@code pages/merchant/users}）</li>
 *   <li>{@code GET /admin/coupon/users}（{@code coupon.manage}）——
 *       网页后台发券弹窗（{@code views/marketing/CouponList.vue}）与小程序发券选人页
 *       （{@code pages/merchant/coupon-grant}）</li>
 * </ul>
 *
 * <p>**为什么两个出口而不是一个接口挂三个权限的「或」**：{@code @RequirePerm} 多值是或，
 * 并起来等于「任一权限即可」，以后每来一个选人场景都要往里加一项，而加权限是放宽访问、
 * 评审时几乎没人会拒绝 —— 几轮之后这个接口就变成「登录即可」。拆成两个门后，实现不复制、
 * 权限各自单一、路径名也不再撒谎（见技术文档 4.24）。
 *
 * <p>**口径与 {@code /admin/user/list} 的差别只有一条**：那份写死
 * {@code user_type = customer}（群成员审核口径），这份**不过滤 user_type** ——
 * 商家也会下单、也有地址，被「指定为商家」就地升级（D-26）的人不能从名录里消失。
 *
 * <p>路径上原本是 {@code /admin/address/miniprogram/users}（v3.89 建、v3.96 被发券选人借用），
 * v3.123 归位到用户域并改名：那个名字既撒谎（网页后台也在调）、职责也错（用户列表不属于地址域）。
 */
@Service
public class UserDirectoryService {

    private final UserMapper userMapper;

    public UserDirectoryService(UserMapper userMapper) {
        this.userMapper = userMapper;
    }

    /**
     * 全量用户分页：顾客与商家账号一起出。
     *
     * @param auditStatus 空则「除已注销外全部」；取值与用户审核同一套
     *                    （pending / rejected / disabled / approved / deleted）
     * @param keyword     昵称或手机号模糊匹配，空为不筛
     */
    public PageResult<UserRow> pageAll(String auditStatus, String keyword, int page, int pageSize) {
        String status = auditStatus == null ? "" : auditStatus.trim();
        String kw = keyword == null ? "" : keyword.trim();
        Page<User> pager = new Page<>(Math.max(page, 1), Math.min(Math.max(pageSize, 1), 100));
        IPage<User> result = userMapper.selectPage(pager, Wrappers.<User>lambdaQuery()
                .eq(!status.isEmpty(), User::getAuditStatus, status)
                // 已注销（v3.121）是终态：不选状态时排除，要看必须显式筛「已注销」。
                // 与 /admin/user/list 同一口径 —— 发券选人不能把一个昵称「已注销」、手机号已清空、
                // openid 也已清空的空壳列成可发放对象；地址维护里它名下地址在注销时已一并删除。
                .ne(status.isEmpty(), User::getAuditStatus, AuditStatus.DELETED)
                .and(!kw.isEmpty(), w -> w.like(User::getNickName, kw).or().like(User::getPhone, kw))
                // 排序与 /admin/user/list 同一口径：待审核最前，同状态内最新在前，已注销垫底。
                // 片段是常量，不含任何用户输入
                .last("ORDER BY FIELD(audit_status, 'pending', 'rejected', 'disabled', 'approved', 'deleted'),"
                        + " created_at DESC"));

        List<UserRow> rows = new ArrayList<>(result.getRecords().size());
        for (User user : result.getRecords()) {
            // 列表一律掩码，与 /admin/user/list 一致；明文只有 /admin/user/{id}/phone 一个出口
            rows.add(new UserRow(user.getId(), user.getNickName(),
                    MaskUtil.phone(user.getPhone()), user.getUserType(), user.getAuditStatus()));
        }
        return new PageResult<>(rows, result.getTotal(), result.getCurrent(), result.getSize());
    }

    /**
     * 名录行。不含 openid / passwordHash / roleIds —— 选人用不到，也不该出现在接口响应里。
     *
     * @param phone       账号手机号，掩码（前 3 后 4）
     * @param userType    customer / merchant。前端据此决定显不显示「商家」标签与「改手机号」入口
     *                    —— 改号与明文号接口只认 customer，对商家必 400
     * @param auditStatus pending / rejected / disabled / approved / deleted；商家恒为 approved
     */
    public record UserRow(Long userId, String nickName, String phone,
                          String userType, String auditStatus) {
    }
}
