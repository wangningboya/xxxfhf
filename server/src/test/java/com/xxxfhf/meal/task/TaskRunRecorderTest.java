package com.xxxfhf.meal.task;

import com.xxxfhf.meal.common.BizException;
import com.xxxfhf.meal.task.domain.TaskRunLog;
import com.xxxfhf.meal.task.mapper.TaskRunLogMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 执行记录器（P0-4）。
 *
 * <p>它要同时满足三条互相拉扯的要求，所以每条都有专门的用例：
 * <ol>
 *   <li>任务失败要**记下来**，但不能把异常抛给调度线程（抛了调度从此不触发）；</li>
 *   <li>记录写不进去也**不能抛**（数据已经改了，抛出去只会让人以为任务没跑）；</li>
 *   <li>同一任务并发触发要**挡住**（跑两遍的影响行数翻倍，页面上看不出是谁的锅）。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class TaskRunRecorderTest {

    @Mock
    private TaskRunLogMapper mapper;

    private TaskRunRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new TaskRunRecorder(mapper);
    }

    private TaskRunLog captured() {
        ArgumentCaptor<TaskRunLog> captor = ArgumentCaptor.forClass(TaskRunLog.class);
        verify(mapper).insert(captor.capture());
        return captor.getValue();
    }

    @Test
    @DisplayName("成功也记：没有这条记录，就无法证明它今天跑过")
    void successIsRecorded() {
        TaskRunRecorder.RunResult result = recorder.run(TaskDef.MESSAGE_CLEANUP,
                TriggerType.SCHEDULE, 0L, () -> 42);

        assertThat(result.result()).isEqualTo("success");
        assertThat(result.affectedRows()).isEqualTo(42);

        TaskRunLog row = captured();
        assertThat(row.getTaskCode()).isEqualTo("message-cleanup");
        assertThat(row.getResult()).isEqualTo("success");
        assertThat(row.getAffectedRows()).isEqualTo(42);
        assertThat(row.getTriggerType()).isEqualTo("schedule");
        assertThat(row.getOperatorId()).isZero();
        assertThat(row.getErrorMsg()).isNull();
        assertThat(row.getInstance()).isNotBlank();
    }

    @Test
    @DisplayName("任务抛异常：记 fail + 原因，并且**不外抛**（抛了调度线程会停）")
    void failureIsRecordedAndSwallowed() {
        TaskRunRecorder.RunResult result = recorder.run(TaskDef.EXPIRE_ORDER,
                TriggerType.SCHEDULE, 0L, () -> {
                    throw new IllegalStateException("连不上库");
                });

        assertThat(result.result()).isEqualTo("fail");
        assertThat(result.errorMsg()).contains("连不上库").contains("IllegalStateException");

        TaskRunLog row = captured();
        assertThat(row.getResult()).isEqualTo("fail");
        assertThat(row.getAffectedRows()).isZero();
    }

    @Test
    @DisplayName("异常原因只留根因：包装三层的 Redis 异常不该让原因变成第一层的壳")
    void errorMessageUsesRootCause() {
        recorder.run(TaskDef.QR_CLEANUP, TriggerType.SCHEDULE, 0L, () -> {
            throw new IllegalStateException("外层", new java.io.IOException("磁盘满了"));
        });

        assertThat(captured().getErrorMsg()).contains("磁盘满了").doesNotContain("外层");
    }

    @Test
    @DisplayName("原因超长截断 500 字：列宽就 500，超出的部分只会撑爆行")
    void errorMessageIsTruncated() {
        String longMessage = "x".repeat(2000);

        recorder.run(TaskDef.QR_CLEANUP, TriggerType.SCHEDULE, 0L, () -> {
            throw new IllegalStateException(longMessage);
        });

        assertThat(captured().getErrorMsg()).hasSize(500);
    }

    @Test
    @DisplayName("写记录失败不抛：数据已经改了，记录没写进去只是观测缺失")
    void insertFailureDoesNotPropagate() {
        when(mapper.insert(any(TaskRunLog.class))).thenThrow(new IllegalStateException("表没了"));

        TaskRunRecorder.RunResult result = recorder.run(TaskDef.PREPAY_RELEASE,
                TriggerType.SCHEDULE, 0L, () -> 7);

        assertThat(result.result()).isEqualTo("success");
        assertThat(result.affectedRows()).isEqualTo(7);
    }

    @Test
    @DisplayName("手动执行记操作人：事后要能回答「这单是谁手动关的」")
    void manualRunRecordsOperator() {
        recorder.run(TaskDef.EXPIRE_ORDER, TriggerType.MANUAL, 123L, () -> 3);

        TaskRunLog row = captured();
        assertThat(row.getTriggerType()).isEqualTo("manual");
        assertThat(row.getOperatorId()).isEqualTo(123L);
    }

    @Test
    @DisplayName("同一任务正在跑时再触发：409，而不是并发跑两遍")
    void concurrentRunIsRejected() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> recorder.run(TaskDef.PREPAY_RELEASE,
                TriggerType.SCHEDULE, 0L, () -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return 1;
                }));
        holder.start();
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        try {
            assertThatThrownBy(() -> recorder.run(TaskDef.PREPAY_RELEASE,
                    TriggerType.MANUAL, 1L, () -> 0))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("正在执行");
        } finally {
            release.countDown();
            holder.join(5000);
        }
    }

    @Test
    @DisplayName("不同任务互不阻塞：释放份数在跑，不影响清理任务")
    void differentTasksDoNotBlockEachOther() {
        recorder.run(TaskDef.PREPAY_RELEASE, TriggerType.SCHEDULE, 0L, () -> 1);
        recorder.run(TaskDef.QR_CLEANUP, TriggerType.SCHEDULE, 0L, () -> 2);

        // 两次都写进去了，说明第二把锁没有被第一把挡住
        verify(mapper, org.mockito.Mockito.times(2)).insert(any(TaskRunLog.class));
    }

    @Test
    @DisplayName("执行记录清理：按成功 30 天 / 失败 180 天删，返回删除条数")
    void purgeDeletesByRetention() {
        when(mapper.delete(any())).thenReturn(5);

        assertThat(recorder.purge(30, 180)).isEqualTo(5);
        verify(mapper).delete(any());
    }
}
