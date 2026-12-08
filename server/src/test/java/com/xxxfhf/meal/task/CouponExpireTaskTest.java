package com.xxxfhf.meal.task;

import com.xxxfhf.meal.coupon.service.CouponSettleService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 券过期任务的分轮逻辑（技术文档 4.20.6）。
 *
 * <p>这个任务本身只有「扫一批、不够一批就停」三行逻辑，但它有两个容易写错的边界：
 * <ul>
 *   <li><b>不到一批就停</b>：不退出的情况下，每晚固定跑 20 轮、每轮扫 0 行，
 *       健康页上会出现一条「跑了 2 秒、处理 0 张」的记录，看不出是真没事还是卡住了；</li>
 *   <li><b>达到上限要留警告</b>：剩下的留给明天是刻意的，但必须留下日志，
 *       否则「1 万张券一直没到期」会变成谜。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CouponExpireTaskTest {

    @Mock
    private CouponSettleService settleService;
    @Mock
    private TaskRunRecorder recorder;

    private CouponExpireTask task;

    @BeforeEach
    void setUp() {
        task = new CouponExpireTask(settleService, recorder);
    }

    @Test
    @DisplayName("没命中：只跑一轮就停，不空转 20 轮")
    void stopsAfterEmptyScan() {
        when(settleService.expireOverdue(anyInt())).thenReturn(0);

        assertThat(task.execute()).isZero();
        verify(settleService, times(1)).expireOverdue(anyInt());
    }

    @Test
    @DisplayName("扫到不满一批：累加后停，不继续下一轮")
    void stopsWhenBatchNotFull() {
        when(settleService.expireOverdue(anyInt())).thenReturn(120);

        assertThat(task.execute()).isEqualTo(120);
        verify(settleService, times(1)).expireOverdue(anyInt());
    }

    @Test
    @DisplayName("多轮扫满：逐轮累加，直到某轮不满一批")
    void accumulatesAcrossRounds() {
        when(settleService.expireOverdue(anyInt())).thenReturn(500, 500, 37);

        assertThat(task.execute()).isEqualTo(1037);
        verify(settleService, times(3)).expireOverdue(anyInt());
    }

    @Test
    @DisplayName("一直满批：最多 20 轮，剩下的留给明天，不在一晚里长时间占行锁")
    void capsAtMaxRounds() {
        when(settleService.expireOverdue(anyInt())).thenReturn(500);

        assertThat(task.execute()).isEqualTo(500 * 20);
        verify(settleService, times(20)).expireOverdue(anyInt());
    }

    @Test
    @DisplayName("任务注册在 TaskDef.COUPON_EXPIRE 上，健康页能看到它")
    void registeredInTaskDef() {
        assertThat(task.def()).isEqualTo(TaskDef.COUPON_EXPIRE);
        assertThat(TaskDef.COUPON_EXPIRE.code()).isEqualTo("coupon-expire");
    }

    @Test
    @DisplayName("是 P1 级且允许多长时间无成功：放过一次失败，下个周期自己补")
    void isRetryableLevel() {
        assertThat(TaskDef.COUPON_EXPIRE.level()).isEqualTo(TaskDef.Level.P1);
    }

    @Test
    @DisplayName("调度入口走 TaskRunRecorder，成功失败都留痕")
    void scanDelegatesToRecorder() {
        task.scan();

        verify(recorder).run(org.mockito.ArgumentMatchers.eq(TaskDef.COUPON_EXPIRE),
                org.mockito.ArgumentMatchers.eq(TriggerType.SCHEDULE),
                org.mockito.ArgumentMatchers.eq(0L),
                org.mockito.ArgumentMatchers.any());
        verify(settleService, never()).expireOverdue(anyInt());
    }
}
