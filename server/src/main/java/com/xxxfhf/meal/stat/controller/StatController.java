package com.xxxfhf.meal.stat.controller;

import com.xxxfhf.meal.auth.Perms;
import com.xxxfhf.meal.auth.RequirePerm;
import com.xxxfhf.meal.common.ApiResponse;
import com.xxxfhf.meal.menu.domain.DateParam;
import com.xxxfhf.meal.stat.service.StatService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 经营分析（P1-1）。
 *
 * <p>四个端点都是只读、都受 {@code finance.view}：这页看的是钱，能看对账的人就能看分析。
 * 不为「能看汇总但不能看明细」再开一项权限 —— 单店没有这种角色，加了只会让角色页更难配。
 *
 * <p>为什么拆四个而不是合成一个大接口：切换趋势粒度只该重查趋势（`granularity` 变了，
 * 指标卡与排行不变），合并会把「点一下按周」变成「整页重新加载」。
 */
@RestController
@RequestMapping("/admin/stat")
public class StatController {

    private final StatService statService;

    public StatController(StatService statService) {
        this.statService = statService;
    }

    /** 四张指标卡。区间必填：默认区间由前端给，服务端不猜「用户想看几天」。 */
    @GetMapping("/overview")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<StatService.StatOverview> overview(@RequestParam(required = false) String from,
                                                          @RequestParam(required = false) String to) {
        return ApiResponse.ok(statService.overview(
                DateParam.parse(from, "开始日期"), DateParam.parse(to, "结束日期")));
    }

    /**
     * 趋势序列。
     *
     * @param granularity {@code day}（默认）/ {@code week} / {@code month}；其他值 400，
     *                    不静默回落 —— 回落会让人以为切换成功，看到的却是另一张图
     */
    @GetMapping("/trend")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<List<StatService.TrendPoint>> trend(@RequestParam(required = false) String from,
                                                           @RequestParam(required = false) String to,
                                                           @RequestParam(required = false) String granularity) {
        return ApiResponse.ok(statService.trend(
                DateParam.parse(from, "开始日期"), DateParam.parse(to, "结束日期"), granularity));
    }

    /** 销量排行，默认 10 条、上限 50。 */
    @GetMapping("/combo-rank")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<List<StatService.ComboRankRow>> comboRank(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(statService.comboRank(
                DateParam.parse(from, "开始日期"), DateParam.parse(to, "结束日期"), limit));
    }

    /** 区域分布。 */
    @GetMapping("/region-rank")
    @RequirePerm(Perms.FINANCE_VIEW)
    public ApiResponse<List<StatService.RegionRankRow>> regionRank(
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        return ApiResponse.ok(statService.regionRank(
                DateParam.parse(from, "开始日期"), DateParam.parse(to, "结束日期")));
    }
}
