package com.xxxfhf.meal.goods.domain;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

/**
 * 菜品（原料层）。
 *
 * **没有售价字段**：一个盒饭一个价，与含几个菜无关，价格挂在 {@link Combo#getPrice()} 上。
 * 菜品只回答「这盒饭里有什么」，不单独售卖。
 *
 * **有成本字段**：{@link #getCostPrice()} 是单份原料成本，唯一的成本来源。盒饭的成本由
 * 「各菜成本 × 份数 + 每份包装成本」算出来，不落库——否则同一道菜在 A 餐和 B 餐会有两个成本，
 * 改一次菜价要记得改三处，忘一处就是一笔算不准的账。
 *
 * **没有图片字段**：菜品不配图，照片只属于盒饭封面（{@link Combo#getCover()}）。
 */
@TableName("dish")
public class Dish {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 菜名，如「红烧肉」 */
    private String name;

    /**
     * 原料分类存值，见字典 {@code dish_category}（自定义类型，本期不预置项、不做界面）。
     *
     * <p>与「商品分类」是两个正交维度：这里只是把菜归类（将来做备菜分组用），
     * **不影响盒饭组成与售卖**。存值口径与 {@link Combo#getCategoryCode()} 一致。
     */
    private String categoryCode;

    /**
     * 单份原料成本，单位**分**；{@code null} 表示还没录。
     *
     * <p>区分 {@code null} 与 {@code 0} 是这套成本计算的前提：{@code 0} 是「这道菜不要钱」
     * （比如自制的咸菜），{@code null} 是「不知道」。把 {@code null} 当 0 算，毛利率会虚高到
     * 接近 100%，而这种错误看不出来——数字太好看了。
     *
     * <p>更新策略必须是 ALWAYS：MyBatis-Plus 默认 NOT_NULL，会把 null 字段从 UPDATE 语句里
     * 剔除，于是「清空成本」点保存后原值还在，而且没有任何报错。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private Integer costPrice;

    /** enabled / disabled，见 GoodsStatus */
    private String status;

    private Integer sort;

    /* ---------------- getters / setters ---------------- */

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getCategoryCode() {
        return categoryCode;
    }

    public void setCategoryCode(String categoryCode) {
        this.categoryCode = categoryCode;
    }

    public Integer getCostPrice() {
        return costPrice;
    }

    public void setCostPrice(Integer costPrice) {
        this.costPrice = costPrice;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Integer getSort() {
        return sort;
    }

    public void setSort(Integer sort) {
        this.sort = sort;
    }
}
