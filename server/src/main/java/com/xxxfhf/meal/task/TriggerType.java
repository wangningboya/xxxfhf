package com.xxxfhf.meal.task;

/**
 * 任务触发来源。
 *
 * <p>为什么要区分：手动执行会改写数据（关单、释放份数、补结账），事后必须回答
 * 「这单是谁在什么时候手动关的」。只记「跑过」而不记「谁按的」，等于把责任
 * 又推回给日志文本。
 */
public enum TriggerType {

    SCHEDULE("schedule"),
    MANUAL("manual");

    private final String code;

    TriggerType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
