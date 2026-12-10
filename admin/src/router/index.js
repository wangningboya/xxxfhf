import { createRouter, createWebHashHistory } from 'vue-router';
import { useAuthStore } from '../stores/auth';

import Login from '../views/Login.vue';
import AppLayout from '../layout/AppLayout.vue';

/**
 * 每个路由标 perm，未标注的只要登录即可。
 * 守卫只挡「没权限的菜单不该点进去」，接口本身另有服务端校验。
 */
const routes = [
  { path: '/login', component: Login, meta: { public: true, title: '登录' } },
  {
    path: '/',
    component: AppLayout,
    redirect: '/dashboard',
    children: [
      {
        path: 'dashboard',
        component: () => import('../views/Dashboard.vue'),
        meta: { title: '工作台', perms: ['order.view', 'order.accept', 'user.audit'] },
      },
      {
        // 消息不设权限门槛：内容全是他自己账号收到的订单类通知，
        // 和小程序商家端的口径一致 —— 能进后台就能看自己的消息
        path: 'message',
        component: () => import('../views/message/MessageList.vue'),
        meta: { title: '消息通知' },
      },
      {
        path: 'order',
        component: () => import('../views/order/OrderList.vue'),
        meta: { title: '订单管理', perms: ['order.view', 'order.accept'] },
      },
      {
        // 「用户订单」查询台（需求 4.29 / F-J19）。
        // 与「订单管理」的区别只有排序与用途：这个按人查账、按下单时间倒序，
        // 那个按排产队列（份数已释放置顶 + 待接单优先）。接口也是两个，不共用一个 sort 参数。
        path: 'user-order',
        component: () => import('../views/order/UserOrderList.vue'),
        meta: { title: '用户订单', perms: ['order.view'] },
      },
      {
        path: 'user',
        component: () => import('../views/user/UserList.vue'),
        meta: { title: '用户管理', perms: ['user.audit', 'user.view'] },
      },
      {
        path: 'address',
        component: () => import('../views/user/AddressList.vue'),
        meta: { title: '地址维护', perm: 'user.address' },
      },
      {
        path: 'dish',
        component: () => import('../views/goods/DishList.vue'),
        meta: { title: '菜品库', perm: 'dish.manage' },
      },
      {
        path: 'combo',
        component: () => import('../views/goods/ComboList.vue'),
        meta: { title: '盒饭管理', perm: 'combo.manage' },
      },
      {
        // 优惠券（v3.91）：券模板与「我的券」是两件事，模板是商家建的，流水是用户手上的实例。
        // 模板页带核销明细抽屉，流水页是跨模板的检索 —— 商家找「某个人的某张券」时用后者
        path: 'coupon',
        component: () => import('../views/marketing/CouponList.vue'),
        meta: { title: '优惠券', perms: ['coupon.view', 'coupon.manage'] },
      },
      {
        path: 'coupon-records',
        component: () => import('../views/marketing/CouponRecordList.vue'),
        meta: { title: '券流水', perms: ['coupon.view', 'coupon.manage'] },
      },
      {
        path: 'menu',
        component: () => import('../views/menu/DailyMenu.vue'),
        meta: { title: '每日选品', perm: 'menu.manage' },
      },
      {
        path: 'spec',
        component: () => import('../views/goods/SpecGroup.vue'),
        meta: { title: '规格组', perm: 'combo.manage' },
      },
      {
        path: 'region',
        component: () => import('../views/region/RegionList.vue'),
        meta: { title: '区域管理', perm: 'region.manage' },
      },
      {
        // 经营分析（P1-1）：独立一级菜单，不放进「数据与对账」。
        // 它是每天开店、打烊各看一次的工具，不是月末才做的核对 —— 放进去动作性质就混了
        path: 'analysis',
        component: () => import('../views/stat/AnalysisView.vue'),
        meta: { title: '经营分析', perm: 'finance.view' },
      },
      {
        path: 'prep',
        component: () => import('../views/stat/PrepView.vue'),
        meta: { title: '备菜统计', perm: 'prep.view' },
      },
      {
        path: 'finance',
        component: () => import('../views/stat/FinanceView.vue'),
        meta: { title: '对账视图', perm: 'finance.view' },
      },
      {
        // 催收清单（v3.50 / 需求 4.21）：跨供餐日的「已交付未收款」待办。
        // 与对账分开放：对账是某一天的账，催收是跨天的活，混在一起六个数会被带歪
        path: 'collect',
        component: () => import('../views/order/CollectList.vue'),
        meta: { title: '催收清单', perms: ['order.payment', 'order.view'] },
      },
      {
        // 退款台账（P0-3）：与催收清单同形、方向相反 —— 那边是钱该进来没进来，这边是该出去没出去。
        // 排序是「挂得最久在前」，与订单列表相反，所以单独一页而不是给订单列表加筛选
        path: 'refund',
        component: () => import('../views/order/RefundList.vue'),
        meta: { title: '退款台账', perms: ['order.payment', 'order.view'] },
      },
      {
        // 任务与健康（P0-4）：定时任务此前全部静默运行，失败只在 logs/ 里留一行文本。
        // 放在「系统设置」而不是「数据与对账」：它是运维视角，不是某一天的账
        path: 'task',
        component: () => import('../views/system/TaskHealth.vue'),
        meta: { title: '任务与健康', perm: 'task.view' },
      },
      {
        path: 'role',
        component: () => import('../views/role/RoleList.vue'),
        meta: { title: '角色权限', perm: 'role.manage' },
      },
      {
        path: 'dict',
        component: () => import('../views/dict/DictList.vue'),
        meta: { title: '数据字典', perm: 'dict.manage' },
      },
      {
        path: 'config',
        component: () => import('../views/config/ConfigView.vue'),
        meta: { title: '系统配置', perm: 'config.manage' },
      },
      {
        path: 'audit',
        component: () => import('../views/audit/AuditLogList.vue'),
        meta: { title: '操作记录', perm: 'audit.view' },
      },
    ],
  },
  { path: '/:pathMatch(.*)*', redirect: '/dashboard' },
];

const router = createRouter({
  history: createWebHashHistory(),
  routes,
});

router.beforeEach(async (to) => {
  if (to.meta.public) {
    return true;
  }
  const auth = useAuthStore();
  if (!auth.logged) {
    return { path: '/login' };
  }
  // 刷新后第一次进入：令牌在，但权限还没取回来
  if (!auth.loaded) {
    try {
      await auth.fetchMe();
    } catch (e) {
      auth.logout();
      return { path: '/login' };
    }
  }
  const perms = to.meta.perms;
  if (perms && !auth.hasAny(perms)) {
    return { path: firstAllowed(auth) };
  }
  if (to.meta.perm && !auth.has(to.meta.perm)) {
    return { path: firstAllowed(auth) };
  }
  return true;
});

/** 当前账号能进的第一个页面，避免无权限时来回跳登录页 */
export function firstAllowed(auth) {
  const candidates = [
    ['/dashboard', ['order.view', 'order.accept', 'user.audit']],
    ['/order', ['order.view', 'order.accept']],
    ['/user', ['user.audit', 'user.view']],
    ['/address', ['user.address']],
    ['/dish', ['dish.manage']],
    ['/combo', ['combo.manage']],
    ['/coupon', ['coupon.view', 'coupon.manage']],
    ['/coupon-records', ['coupon.view', 'coupon.manage']],
    ['/menu', ['menu.manage']],
    ['/spec', ['combo.manage']],
    ['/region', ['region.manage']],
    ['/prep', ['prep.view']],
    ['/finance', ['finance.view']],
    ['/role', ['role.manage']],
    ['/dict', ['dict.manage']],
    ['/config', ['config.manage']],
    ['/audit', ['audit.view']],
  ];
  const found = candidates.filter(([, perms]) => auth.hasAny(perms))[0];
  return found ? found[0] : '/login';
}

export default router;
