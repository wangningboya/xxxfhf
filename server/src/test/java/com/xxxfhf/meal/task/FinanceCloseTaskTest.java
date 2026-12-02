package com.xxxfhf.meal.task;

import com.xxxfhf.meal.finance.service.FinanceSnapshotService;
import com.xxxfhf.meal.menu.ServeDateClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 日结兜底任务的边界（P0-1 / P0-4）。
 *
 * <p>这个任务的错法都很安静：窗口多算一天就把上线前的历史钉成「正式账」，
 * 单日失败没被 catch 就让后面几天永远补不上。
 *
 * <p>P0-4 起测试直接打 {@link FinanceCloseTask#execute()}：异常不再在任务内吞掉，
 * 而是抛给 {@link TaskRunRecorder} 记 fail（「抛出去不让调度线程停」这层保证
 * 由记录器负责，见 {@code TaskRunRecorderTest}）。所以这里的断言从「不抛」
 * 变成「抛，但先把能结的都结完」。
 */
@ExtendWith(MockitoExtension.class)
class FinanceCloseTaskTest {

    /** 任务在 D+2 凌晨跑，这里的「今天」取 11-29，到期日应为 11-27 */
    private static final LocalDate TODAY = LocalDate.of(2026, 11, 29);
    private static final LocalDate DUE = LocalDate.of(2026, 11, 27);

    @Mock
    private JdbcTemplate jdbcTemplate;
    @Mock
    private FinanceSnapshotService snapshotService;
    @Mock
    private ServeDateClock clock;
    @Mock
    private TaskRunRecorder recorder;

    private FinanceCloseTask task;

    @BeforeEach
    void setUp() {
        task = newTask(30);
    }

    /** lookbackDays 从构造器进（@Value 在单测里不生效，也不再靠反射改 final 字段） */
    private FinanceCloseTask newTask(int lookbackDays) {
        return new FinanceCloseTask(jdbcTemplate, snapshotService, clock, recorder, lookbackDays);
    }

    /** 精确匹配回看窗口，窗口算错时 stub 不命中，用例直接红 */
    private void stubScan(LocalDate floor, List<LocalDate> dates) {
        when(clock.today()).thenReturn(TODAY);
        when(jdbcTemplate.queryForList(anyString(), eq(LocalDate.class), eq(floor), eq(DUE)))
                .thenReturn(dates);
    }

    @Test
    @DisplayName("默认回看 30 天：窗口是「到期日往前 29 天」到「到期日」")
    void defaultLookbackCoversThirtyDays() {
        stubScan(DUE.minusDays(29), List.of());

        task.execute();

        verify(jdbcTemplate).queryForList(anyString(), eq(LocalDate.class),
                eq(DUE.minusDays(29)), eq(DUE));
        verify(snapshotService, never()).close(any(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("回看 0：只补到期那一天，不翻旧账")
    void lookbackZeroMeansOnlyDueDay() {
        task = newTask(0);
        stubScan(DUE, List.of());

        task.execute();

        verify(jdbcTemplate).queryForList(anyString(), eq(LocalDate.class), eq(DUE), eq(DUE));
    }

    @Test
    @DisplayName("回看 1：同样只有到期那一天（不是「往前 1 天」）")
    void lookbackOneMeansOnlyDueDay() {
        task = newTask(1);
        stubScan(DUE, List.of());

        task.execute();

        verify(jdbcTemplate).queryForList(anyString(), eq(LocalDate.class), eq(DUE), eq(DUE));
    }

    @Test
    @DisplayName("到期日不含今天与昨天：D+1 还在收尾款，不提前盖章")
    void dueIsTwoDaysAgo() {
        stubScan(DUE.minusDays(29), List.of());

        task.execute();

        // 今天 11-29 → 到期 11-27；11-28 不在窗口内
        verify(jdbcTemplate).queryForList(anyString(), eq(LocalDate.class),
                eq(LocalDate.of(2026, 10, 29)), eq(LocalDate.of(2026, 11, 27)));
    }

    @Test
    @DisplayName("有待结日期：逐日结，触发方式是 auto，操作人 0")
    void closesEachDueDayAsAuto() {
        stubScan(DUE.minusDays(29), List.of(LocalDate.of(2026, 11, 20), DUE));

        task.execute();

        verify(snapshotService).close(LocalDate.of(2026, 11, 20),
                FinanceSnapshotService.TRIGGER_AUTO, 0L, null);
        verify(snapshotService).close(DUE,
                FinanceSnapshotService.TRIGGER_AUTO, 0L, null);
    }

    @Test
    @DisplayName("影响行数 = 实际结掉的天数：页面显示「结了几天」，不是「扫到几天」")
    void affectedRowsCountsClosedDays() {
        stubScan(DUE.minusDays(29), List.of(LocalDate.of(2026, 11, 20), DUE));

        assertThat(task.execute()).isEqualTo(2);
    }

    @Test
    @DisplayName("某一天结账失败：不中断整批，后面几天照样结，最后抛出去让记录标 fail")
    void singleDayFailureDoesNotStopBatch() {
        stubScan(DUE.minusDays(29), List.of(LocalDate.of(2026, 11, 20), DUE));
        when(snapshotService.close(LocalDate.of(2026, 11, 20),
                FinanceSnapshotService.TRIGGER_AUTO, 0L, null))
                .thenThrow(new IllegalStateException("某天数据异常"));

        assertThatThrownBy(() -> task.execute())
                .isInstanceOf(TaskPartialFailureException.class)
                .hasMessageContaining("失败 1 条");

        // 关键：前一天的异常没有把后一天也拖死
        verify(snapshotService).close(DUE,
                FinanceSnapshotService.TRIGGER_AUTO, 0L, null);
    }

    @Test
    @DisplayName("没有待结日期：什么都不做，影响 0")
    void nothingToCloseDoesNothing() {
        stubScan(DUE.minusDays(29), List.of());

        assertThat(task.execute()).isZero();
        verify(snapshotService, never()).close(any(), anyString(), anyLong(), any());
    }

    @Test
    @DisplayName("查库异常：抛给记录器，由它记 fail 并兜住调度线程")
    void databaseFailurePropagatesForRecording() {
        when(clock.today()).thenReturn(TODAY);
        when(jdbcTemplate.queryForList(anyString(), eq(LocalDate.class), any(), any()))
                .thenThrow(new IllegalStateException("连不上库"));

        assertThatThrownBy(() -> task.execute()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("取今天失败：同样抛给记录器，不会一行记录都没有")
    void clockFailurePropagatesForRecording() {
        doThrow(new IllegalStateException("时钟异常")).when(clock).today();

        assertThatThrownBy(() -> task.execute()).isInstanceOf(IllegalStateException.class);

        verify(snapshotService, never()).close(any(), anyString(), anyLong(), any());
    }
}
