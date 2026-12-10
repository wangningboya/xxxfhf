/**
 * 展示层格式化。
 *
 * 服务端金额一律是「分」，界面上要的是「元」；这个转换只在展示时做一次，
 * 计算永远在分上算，避免 0.1 + 0.2 这类浮点误差。
 */

const { apiBase } = require('../config');

/** 分 → 元，两位小数。25 → '0.25' */
function yuan(cents) {
  const value = Number(cents || 0);
  const sign = value < 0 ? '-' : '';
  const abs = Math.abs(value);
  return sign + Math.floor(abs / 100) + '.' + String(abs % 100).padStart(2, '0');
}

/** 配置里的 JSON 数组（如自取时段）。解析失败按空数组，页面自然降级为「没得选」。 */
function parseList(raw) {
  if (!raw) {
    return [];
  }
  if (Array.isArray(raw)) {
    return raw;
  }
  try {
    const arr = JSON.parse(raw);
    return Array.isArray(arr) ? arr : [];
  } catch (e) {
    return [];
  }
}

/** 2026-11-17 → 11-17；今天 / 明天用文字，别让用户自己算日子 */
function dayLabel(dateStr, todayStr, tomorrowStr) {
  if (!dateStr) {
    return '';
  }
  if (dateStr === todayStr) {
    return '今天';
  }
  if (dateStr === tomorrowStr) {
    return '明天';
  }
  return dateStr.slice(5);
}

/** 本地日期 yyyy-MM-dd。不能用 toISOString：那是 UTC，早上 8 点前会差一天。 */
function dateStr(date) {
  const d = date || new Date();
  const m = String(d.getMonth() + 1).padStart(2, '0');
  const day = String(d.getDate()).padStart(2, '0');
  return d.getFullYear() + '-' + m + '-' + day;
}

/** 日期加减天数 */
function addDays(dateStr0, days) {
  const parts = (dateStr0 || dateStr()).split('-');
  const d = new Date(Number(parts[0]), Number(parts[1]) - 1, Number(parts[2]));
  d.setDate(d.getDate() + days);
  return dateStr(d);
}

/** 规格差价：0 不显示，正数显示 +1.00 */
function delta(deltaCents) {
  const value = Number(deltaCents || 0);
  if (value === 0) {
    return '';
  }
  return (value > 0 ? '+' : '-') + yuan(Math.abs(value));
}

/**
 * 图片地址补全。
 *
 * 服务端只存相对路径（`/upload/2026/11/x.jpg`）——换域名、换机器都不用改库。
 * 但小程序的 `<image src>` 对 `/upload/...` 的理解是「小程序包内路径」，
 * 它会去代码包里找这个文件，找不到就白着一块、控制台也不报错。
 * 所以进 setData 之前必须拼上 apiBase。
 *
 * 已经是完整地址的原样返回：上传后的临时文件是 `http://tmp/...` / `wxfile://...`，
 * 历史数据里也可能存过绝对地址，重复拼会把地址拼坏。
 */
function assetUrl(path) {
  if (!path) {
    return '';
  }
  if (/^[a-zA-Z][a-zA-Z\d+.-]*:\/\//.test(path)) {
    return path;
  }
  const base = apiBase.endsWith('/') ? apiBase.slice(0, -1) : apiBase;
  return base + (path.charAt(0) === '/' ? path : '/' + path);
}

/**
 * 解析服务端的 LocalDateTime。
 *
 * iOS 对 `2026-11-23T12:00:00` 的解析不稳定（可能直接 NaN），必须换成空格、
 * 并把 `-` 换成 `/`；带毫秒的 `2026/12/09 19:03:03.695` 更是直接 Invalid Date，
 * 必须把小数秒去掉，落回 iOS 认的 `yyyy/MM/dd HH:mm:ss`。
 * 这是本项目里所有时间处理都要走一遍的原因，不要在页面里各写一份。
 */
function parseTime(value) {
  if (!value) {
    return null;
  }
  if (value instanceof Date) {
    return value;
  }
  const text = String(value).replace('T', ' ').replace(/-/g, '/').replace(/\.\d+/, '');
  const d = new Date(text);
  return isNaN(d.getTime()) ? null : d;
}

function pad2(n) {
  return String(n).padStart(2, '0');
}

/**
 * 相对时间：刚刚 / X 分钟前 / X 小时前 / 昨天 / MM-DD。
 *
 * 「昨天」按自然日判断而不是「24 小时前」：晚上 23:50 的消息，
 * 第二天早上 8 点看到时应当说「昨天」，说「8 小时前」会让人算不清是哪天。
 */
function relativeTime(value) {
  const d = parseTime(value);
  if (!d) {
    return '';
  }
  const diff = Date.now() - d.getTime();
  if (diff < 60000) {
    return '刚刚';
  }
  if (diff < 3600000) {
    return Math.floor(diff / 60000) + ' 分钟前';
  }
  const todayZero = new Date();
  todayZero.setHours(0, 0, 0, 0);
  const thatZero = new Date(d.getTime());
  thatZero.setHours(0, 0, 0, 0);
  const days = Math.round((todayZero.getTime() - thatZero.getTime()) / 86400000);
  if (days === 0) {
    return Math.floor(diff / 3600000) + ' 小时前';
  }
  if (days === 1) {
    return '昨天';
  }
  if (d.getFullYear() === todayZero.getFullYear()) {
    return pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
  }
  return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
}

/** 时间点：11-23 12:05。时间轴用，只到分钟 —— 到秒反而看不清。 */
function timeLabel(value) {
  const d = parseTime(value);
  if (!d) {
    return '';
  }
  return (
    pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' ' + pad2(d.getHours()) + ':' + pad2(d.getMinutes())
  );
}

/**
 * 两个时间点之间的耗时：不到 1 分钟 / X 分钟 / X 小时 Y 分钟 / X 天 Y 小时。
 *
 * 只看分钟及以上，不算秒：接单耗时「2 分 13 秒」对商家没有额外信息，
 * 而秒级数字会让同一笔单刷新两次看到不同结果，像在跳动。
 */
function durationText(from, to) {
  const a = parseTime(from);
  const b = parseTime(to);
  if (!a || !b) {
    return '';
  }
  const minutes = Math.max(0, Math.floor((b.getTime() - a.getTime()) / 60000));
  if (minutes < 1) {
    return '不到 1 分钟';
  }
  if (minutes < 60) {
    return minutes + ' 分钟';
  }
  const hours = Math.floor(minutes / 60);
  const restMinutes = minutes % 60;
  if (hours < 24) {
    return restMinutes ? hours + ' 小时 ' + restMinutes + ' 分钟' : hours + ' 小时';
  }
  const days = Math.floor(hours / 24);
  const restHours = hours % 24;
  return restHours ? days + ' 天 ' + restHours + ' 小时' : days + ' 天';
}

/**
 * 月销量角标文案。0 / null 返回空串 —— 本月没卖过就不挂角标，
 * 空 badge 比「月售 0」更不打扰（产品口径：0 份不显示）。
 *
 * 超过 999 折成 999+：封面最窄只有 132rpx，四位数会把角标顶出封面边缘；
 * 购物车球（`cartCount > 99 ? '99+'`）用的是同一个「折顶」思路，全站一致。
 */
function soldBadge(qty) {
  const value = Number(qty || 0);
  if (!(value > 0)) {
    return '';
  }
  return '月售 ' + (value > 999 ? '999+' : value);
}

/** HH:mm，两位补零 */
function hhmm(d) {
  return pad2(d.getHours()) + ':' + pad2(d.getMinutes());
}

/** 是否落在自然日的收尾（23:59:59）—— 决定到期要不要露时分 */
function isDayEnd(d) {
  return d.getHours() === 23 && d.getMinutes() === 59 && d.getSeconds() === 59;
}

/** 是否落在自然日的开头（00:00:00）—— 决定生效要不要露时分 */
function isDayStart(d) {
  return d.getHours() === 0 && d.getMinutes() === 0 && d.getSeconds() === 0;
}

/**
 * 券的倒计时提示（`F-L09` / 优惠券需求 2.7.4）。
 *
 * 门槛 **剩余 < 2 小时**，与券是按天还是按小时配的**无关、与是否今天也无关**：
 * 最后 2 小时里主行说「几点结束」（「今天 23:59 到期」）、这句话说「还剩多久」
 * （「还有 1 小时 20 分过期」）—— 一终点一剩余，不是同一句话，并存不算重复。
 *
 * 为什么不用「还有 N 天」：一张 7 天的券第 4 天起说「还有 3 天」对决策没有推动，
 * 真正推动的是最后两小时。也不按比例（25% 会让 168 小时的券提前 42 小时就开始喊）。
 *
 * 服务端只给绝对时刻，这里现算 —— 同一件事算两遍就一定会在「手机时钟偏几小时」时各说一句。
 */
function couponExpireHint(expireAt) {
  const d = parseTime(expireAt);
  if (!d) {
    return '';
  }
  const ms = d.getTime() - Date.now();
  // 已过期（归「已过期」页签）或还早（≥ 2 小时）：两种情况都不提示
  if (ms <= 0 || ms >= 2 * 3600 * 1000) {
    return '';
  }
  const totalMin = Math.floor(ms / 60000);
  if (totalMin < 1) {
    return '即将过期';
  }
  const h = Math.floor(totalMin / 60);
  const m = totalMin % 60;
  if (h === 0) {
    return '还有 ' + m + ' 分钟过期';
  }
  return m === 0 ? '还有 ' + h + ' 小时过期' : '还有 ' + h + ' 小时 ' + m + ' 分过期';
}

/**
 * 提示行要不要加粗（剩余 < 30 分钟）。
 *
 * **必须和 {@link couponExpireHint} 用同一个 `Date.now()` 口径**，否则会出现
 * 「文案说还有 25 分钟过期、字却没加粗」—— 那正是 v3.105 那个「同一件事算两遍」的老病。
 * 两处都从 `expireAt` 现算，不传中间结果，避免调用方缓存了一份时间。
 */
function couponExpireUrgent(expireAt) {
  const d = parseTime(expireAt);
  if (!d) {
    return false;
  }
  const ms = d.getTime() - Date.now();
  return ms > 0 && ms < 30 * 60 * 1000;
}

/**
 * 券的到期主行（`F-L08` / 优惠券需求 2.7.4）。**精度跟随数据**：
 *
 * | 终点 | 今天？ | 文案 |
 * |---|---|---|
 * | 23:59:59 | 否 | 有效期至 2026-12-15 |
 * | 23:59:59 | 是 | 今天 23:59 到期 |
 * | 其他时刻 | 否 | 2026-12-15 15:00 到期 |
 * | 其他时刻 | 是 | 今天 15:00 到期 |
 *
 * **今天到期一律写时分**：终点可以是 15:00 之后，「今天到期」这句话就有两种含义了。
 * 一个判据同时管住精度与措辞 —— 不露时刻就不说今天，说今天就必须露时刻。
 *
 * v1.13 曾定「一律只说日期」，前提是终点恒为 23:59:59；终点可以是任意时刻之后，
 * 只写日期会让用户以为一整天都能用。这不是推翻，是前提变了。
 */
function couponExpireText(expireAt) {
  const d = parseTime(expireAt);
  if (!d) {
    return '';
  }
  const ymd = d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
  if (dayDiff(d) === 0) {
    return '今天 ' + hhmm(d) + ' 到期';
  }
  return isDayEnd(d) ? '有效期至 ' + ymd : ymd + ' ' + hhmm(d) + ' 到期';
}

/**
 * 「未生效」那一行（`F-L21` / 2.7.4），与 {@link couponExpireText} 同构。
 *
 * 起点 `00:00:00` 说日期，否则说到分。**不能再用 `String(startAt).slice(0, 10)`**：
 * 固定期券的起点可以是 `15:00:00`，截到日期就成了「说某天生效、其实那天下午才生效」——
 * 与 v3.105 修掉的那个 bug 一字不差。
 */
function couponStartText(startAt) {
  const d = parseTime(startAt);
  if (!d) {
    return '';
  }
  const ymd = d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
  if (dayDiff(d) === 0) {
    return '今天 ' + hhmm(d) + ' 起可用';
  }
  return isDayStart(d) ? ymd + ' 生效' : ymd + ' ' + hhmm(d) + ' 起可用';
}

/**
 * 自然日差：目标日 − 今天。
 *
 * 必须按零点相减，不能 `(到期 − 现在) / 24h` 向下取整：12-14 20:00 看一张
 * 12-15 01:00 到期的券，后者给 0（→「今天到期」），而它明天才失效。
 * 用户是拿这句话决定今天用不用得掉的，差一天不是显示问题。
 */
function dayDiff(d) {
  const now = new Date();
  const today = new Date(now.getFullYear(), now.getMonth(), now.getDate());
  const that = new Date(d.getFullYear(), d.getMonth(), d.getDate());
  return Math.round((that.getTime() - today.getTime()) / 86400000);
}

/**
 * 订单顶部那条付款提示（4.10 / `F-D14`）。
 *
 * 返回 `{ text, tone }`，`tone` 决定配色：`deadline` 有截止时刻、`pending` 已接单待付款、
 * 空串表示整行不渲染。**两个页面（下单成功、订单详情）都调这一个函数** ——
 * 同一句话有两处出口，早晚一边改了另一边没改。
 *
 * 文案只有一句（用户指定）：「请在 HH:mm 前向商家付款」。
 * **刻意不提「付完还要点【我已完成付款】」**：那句会让这一行变成两行，商家不要。
 * 已知取舍写在需求 4.10 —— 现金单不点按钮仍会被释放份数（判据是「有没有申报支付方式」，
 * 不是「点没点按钮」），补位靠按钮同屏可见 + 商家端能筛出 `unpaid`。
 * 要改这句话，先去看 4.10「已知取舍」与《技术文档》4.21.4 的作废标注。
 *
 * `payDeadline` 由服务端算好下发：释放分钟数是内部参数（`/config` 刻意不下发），
 * 前端拿不到、也不该自己乘 30 —— 后台把配置改成 10 分钟，页面就会撒谎。
 */
function payHint(order) {
  if (!order) {
    return { text: '', tone: '' };
  }
  const deadline = parseTime(order.payDeadline);
  if (deadline) {
    return { text: '请在 ' + hhmm(deadline) + ' 前向商家付款', tone: 'deadline' };
  }
  // 没有截止时刻，但钱还没到：已接单的单属于「欠款」，不是时限。
  if (order.stockReleased) {
    // 份数已释放 = 用户已经错过时限。这件事已经有既有文案「付款已超时」在说，
    // 这里再补一句「请尽快向商家付款」会变成两句话描述同一个事实。
    return { text: '', tone: '' };
  }
  const unpaidish = order.payStatus === 'unpaid' || order.payStatus === 'claimed';
  const settled = order.status === 'cancelled' || order.status === 'rejected';
  const stillPending = order.status === 'pending_accept';
  if (unpaidish && !settled && !stillPending) {
    return { text: '请尽快向商家付款', tone: 'pending' };
  }
  return { text: '', tone: '' };
}

module.exports = {
  yuan,
  parseList,
  dayLabel,
  dateStr,
  addDays,
  delta,
  assetUrl,
  parseTime,
  relativeTime,
  timeLabel,
  durationText,
  soldBadge,
  couponExpireHint,
  couponExpireUrgent,
  couponExpireText,
  couponStartText,
  payHint,
};
