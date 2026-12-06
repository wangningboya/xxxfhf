package com.xxxfhf.meal.menu.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.xxxfhf.meal.menu.domain.DailyMenu;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDate;

@Mapper
public interface DailyMenuMapper extends BaseMapper<DailyMenu> {

    /**
     * **原子占份**（技术文档 4.3）。返回受影响行数：1 = 占到，0 = 已售罄。
     *
     * 判断放在 WHERE 里，而不是「先查剩余再更新」—— 两个人同时下最后一单时，
     * 先查再改会让两份都通过，这是超卖的唯一来源。
     *
     * limit_qty IS NULL 表示不限量，此时不参与比较。
     */
    @Update("""
            UPDATE daily_menu
               SET sold_qty = sold_qty + #{qty}
             WHERE serve_date = #{serveDate}
               AND combo_id = #{comboId}
               AND (limit_qty IS NULL OR sold_qty + #{qty} <= limit_qty)
            """)
    int occupy(@Param("serveDate") LocalDate serveDate,
               @Param("comboId") Long comboId,
               @Param("qty") int qty);

    /**
     * **强制占份：不校验限量**（v3.86）。
     *
     * <p>只给「超时释放过的单重新占份、且商家已在弹框里确认超卖」这一条路径用。
     * 那时份数已经被别人买走了，按限量校验必然占不到，而商家已经决定照做（多备一份料），
     * 所以这里只做加法，允许 {@code sold_qty} 超过 {@code limit_qty}。
     *
     * <p>不校验不等于不用条件更新：仍然是一条原子 UPDATE，并发下不会丢增量。
     * 返回 0 = 该供餐日 / 盒饭的菜单行已不存在（被换菜或删档），此时份数加不上去，
     * 调用方要记 WARN 而不是当成占份成功。
     */
    @Update("""
            UPDATE daily_menu
               SET sold_qty = sold_qty + #{qty}
             WHERE serve_date = #{serveDate}
               AND combo_id = #{comboId}
            """)
    int occupyForced(@Param("serveDate") LocalDate serveDate,
                     @Param("comboId") Long comboId,
                     @Param("qty") int qty);

    /**
     * 释放份数。拒单、用户取消、超时未付款三个入口共用。
     *
     * GREATEST(..., 0) 是防御：重复释放绝不能把 sold_qty 压成负数，
     * 否则剩余份数会凭空多出来，等于白送。
     */
    @Update("""
            UPDATE daily_menu
               SET sold_qty = GREATEST(sold_qty - #{qty}, 0)
             WHERE serve_date = #{serveDate}
               AND combo_id = #{comboId}
            """)
    int release(@Param("serveDate") LocalDate serveDate,
                @Param("comboId") Long comboId,
                @Param("qty") int qty);
}
