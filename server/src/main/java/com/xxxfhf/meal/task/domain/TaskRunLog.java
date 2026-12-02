package com.xxxfhf.meal.task.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

/**
 * 一条定时任务的执行记录（P0-4）。
 *
 * <p><b>成功也记</b>：只记失败的话，「它昨天到底跑没跑」这个问题只能去翻 logs/ 文本，
 * 而文本会轮转、也拿不到「影响了几行」。没有记录本身就是一个可判定的状态
 * （{@link com.xxxfhf.meal.task.TaskDef} 的「等待首次执行」与「超期未执行」都靠它）。
 *
 * <p>{@code affectedRows} 的语义按任务不同：释放份数、关闭单数、结账天数、删除条数。
 * 页面文案要跟着 {@code taskCode} 变，不能统一写「影响 N 行」——商家看不懂。
 */
@TableName("task_run_log")
public class TaskRunLog {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 与 {@code TaskDef.code()} 一致；不存中文名，改名不影响历史 */
    private String taskCode;

    /** schedule / manual */
    private String triggerType;

    /** 手动执行的操作人；定时为 0（与「系统经办」的约定一致） */
    private Long operatorId;

    private LocalDateTime startedAt;

    private LocalDateTime finishedAt;

    private Integer durationMs;

    /** success / fail */
    private String result;

    private Integer affectedRows;

    /** 失败原因，已截断 500 字 */
    private String errorMsg;

    /** 主机名:PID，多实例部署时用来分辨谁跑的 */
    private String instance;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getTaskCode() {
        return taskCode;
    }

    public void setTaskCode(String taskCode) {
        this.taskCode = taskCode;
    }

    public String getTriggerType() {
        return triggerType;
    }

    public void setTriggerType(String triggerType) {
        this.triggerType = triggerType;
    }

    public Long getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(Long operatorId) {
        this.operatorId = operatorId;
    }

    public LocalDateTime getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(LocalDateTime startedAt) {
        this.startedAt = startedAt;
    }

    public LocalDateTime getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(LocalDateTime finishedAt) {
        this.finishedAt = finishedAt;
    }

    public Integer getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(Integer durationMs) {
        this.durationMs = durationMs;
    }

    public String getResult() {
        return result;
    }

    public void setResult(String result) {
        this.result = result;
    }

    public Integer getAffectedRows() {
        return affectedRows;
    }

    public void setAffectedRows(Integer affectedRows) {
        this.affectedRows = affectedRows;
    }

    public String getErrorMsg() {
        return errorMsg;
    }

    public void setErrorMsg(String errorMsg) {
        this.errorMsg = errorMsg;
    }

    public String getInstance() {
        return instance;
    }

    public void setInstance(String instance) {
        this.instance = instance;
    }
}
