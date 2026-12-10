package com.xxxfhf.meal.auth;

/**
 * 权限项清单，与《需求文档》第二章「权限项清单」一一对应。
 *
 * 前端隐藏按钮只是体验优化，判定一律在服务端做。
 */
public final class Perms {

    private Perms() {
    }

    /** 菜品（原料）增删改、启停用 */
    public static final String DISH_MANAGE = "dish.manage";
    /** 盒饭新增、编辑组成、定价、上下架 */
    public static final String COMBO_MANAGE = "combo.manage";
    /** 每日菜单勾选盒饭、设置份数 */
    public static final String MENU_MANAGE = "menu.manage";
    /** 审核用户准入、禁用用户 */
    public static final String USER_AUDIT = "user.audit";
    /** 只读查看用户列表与审核状态 */
    public static final String USER_VIEW = "user.view";
    /** 物理删除用户（含名下地址）；不可撤销，与「停用」是两回事 */
    public static final String USER_DELETE = "user.delete";
    /**
     * 踢出商家：把商家账号降级回微信顾客（清后台账号 / 密码 / 角色），v3.115。
     *
     * <p>与 {@link #USER_AUDIT}（升级）拆开：降级是收回权限的破坏性动作，
     * 能开账号的人不必然该能收账号。想单独收起来就另建一个不含本项的角色。
     */
    public static final String USER_DEMOTE = "user.demote";
    /** 查看完整手机号；列表一律掩码，这是唯一的明文出口，每次查看记操作记录 */
    public static final String USER_PHONE_VIEW = "user.phone.view";
    /** 区域新增、改名、排序、停用 */
    public static final String REGION_MANAGE = "region.manage";
    /** 维护用户收货地址 */
    public static final String USER_ADDRESS = "user.address";
    /** 接单、拒单、推进订单状态 */
    public static final String ORDER_ACCEPT = "order.accept";
    /** 只读查看订单列表与详情 */
    public static final String ORDER_VIEW = "order.view";
    /** 查看备菜统计 */
    public static final String PREP_VIEW = "prep.view";
    /** 导出备菜与对账 Excel */
    public static final String PREP_EXPORT = "prep.export";
    /** 确认收款、标记退款 */
    public static final String ORDER_PAYMENT = "order.payment";
    /** 查看对账视图 */
    public static final String FINANCE_VIEW = "finance.view";
    /** 截单时间、配送费、店铺信息 */
    public static final String CONFIG_MANAGE = "config.manage";
    /** 角色与权限分配 */
    public static final String ROLE_MANAGE = "role.manage";
    /** 数据字典维护 */
    public static final String DICT_MANAGE = "dict.manage";
    /** 查看操作记录（谁在什么时候改了哪条数据） */
    public static final String AUDIT_VIEW = "audit.view";
    /**
     * 查看定时任务健康、执行记录，并手动触发一次（P0-4）。
     *
     * 为什么不复用 audit.view：两者的读者不同。「操作记录」是业务视角（谁改了哪条数据），
     * 「任务与健康」是运维视角（系统自己有没有在干活）。混在一起后，将来想把系统状态
     * 单独授给店长（而不让他看客户资料变更）就拆不开了。
     */
    public static final String TASK_VIEW = "task.view";

    /**
     * 优惠券：建券、启停、发券、撤回、看核销明细（v3.91）。
     *
     * <p>不拆「建券」与「发券」两个权限：这个店只有几个人，能建券的人本来就该能发券；
     * 拆细了老板每次都要多点两个勾，而实际风险点（发多少张、给谁）不看权限项，看的是人。
     */
    public static final String COUPON_MANAGE = "coupon.manage";

    /**
     * 优惠券只读：看券列表、核销记录与统计，不能建、不能发、不能撤。
     *
     * <p>真正需要分离的是「看」与「动」，所以拆的是只读这一级。
     */
    public static final String COUPON_VIEW = "coupon.view";

    /** 内置「商家」角色的全部权限。 */
    public static final String[] ALL = {
            DISH_MANAGE, COMBO_MANAGE, MENU_MANAGE,
            USER_AUDIT, USER_VIEW, USER_DELETE, USER_DEMOTE, USER_PHONE_VIEW,
            REGION_MANAGE, USER_ADDRESS,
            ORDER_ACCEPT, ORDER_VIEW,
            PREP_VIEW, PREP_EXPORT,
            ORDER_PAYMENT, FINANCE_VIEW,
            CONFIG_MANAGE, ROLE_MANAGE, DICT_MANAGE,
            AUDIT_VIEW, TASK_VIEW,
            COUPON_MANAGE, COUPON_VIEW
    };
}
