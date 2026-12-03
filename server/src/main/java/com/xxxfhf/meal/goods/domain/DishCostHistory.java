package com.xxxfhf.meal.goods.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 菜品成本的一个版本。
 *
 * <p> **追加式版本表**：每道菜的成本变一次就多一行，永不修改、永不删除。
 * {@link Dish#getCostPrice()} 只是「当前价」的投影缓存，这张表才是真相
 * （口径见需求 4.24「历史成本」与集中版 8.5）。
 *
 * <p> 取价规则：算某个供餐日的毛利时，取 {@code effectiveFrom <= 该日} 的行里
 * 按 {@code (effectiveFrom DESC, id DESC)} 排第一的那条 —— 于是
 * 「改价不翻旧账」（旧日子的价取的是更早那版）与「补录能进历史」（插一个过去的
 * 生效日就能把那几天补齐）同时成立。
 *
 * <p> 为什么 {@code effectiveFrom} 是供餐日而不是写入时刻：毛利按 {@code serve_date}
 * 归属，用日期分界才不会出现「同一天一半订单旧价、一半新价」；DATE 也没有时分秒，
 * 顺带避开了「打烊后 23:30 调价算哪天」与数据库时区差 8 小时这两个坑。
 */
@TableName("dish_cost_history")
public class DishCostHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long dishId;

    /**
     * 该生效日起的单份成本（分）。
     *
     * <p> {@code null} 表示「从这天起未录」——与 {@code 0}（这道菜真的不要钱）是两件事。
     * 缺成本时毛利整份返回 {@code null} 并显示「—」，绝不按 0 加总（那会让毛利率虚高到接近 100%）。
     */
    private Integer costPrice;

    /** 生效的供餐日，不是修改时间。 */
    private LocalDate effectiveFrom;

    /** 操作人；0 表示系统（建库基线、定时任务）。 */
    private Long operatorId;

    /** 补录 / 纠错时必填，日常改价为空。 */
    private String reason;

    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getDishId() {
        return dishId;
    }

    public void setDishId(Long dishId) {
        this.dishId = dishId;
    }

    public Integer getCostPrice() {
        return costPrice;
    }

    public void setCostPrice(Integer costPrice) {
        this.costPrice = costPrice;
    }

    public LocalDate getEffectiveFrom() {
        return effectiveFrom;
    }

    public void setEffectiveFrom(LocalDate effectiveFrom) {
        this.effectiveFrom = effectiveFrom;
    }

    public Long getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(Long operatorId) {
        this.operatorId = operatorId;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
