package com.xxxfhf.meal.task;

/**
 * 批处理里部分失败。
 *
 * <p>为什么用「抛出去」而不是在任务内部吞掉计个数字：任务的影响行数只有一个数，
 * 「处理 50 单、失败 3 单」如果只记 47，看记录的人会以为一共就 47 单，
 * 那 3 单永远不会有人管。抛出去让整条记录标 fail，错误消息里带上失败的订单号。
 *
 * <p>与「正常竞争」区分开：商家同时在后台处理同一单导致的冲突（{@code BizException}）
 * 属于预期内的并发，任务内部计 skip，不抛这个异常。
 */
public class TaskPartialFailureException extends RuntimeException {

    public TaskPartialFailureException(int total, int failed, String firstError) {
        super("共 " + total + " 条，失败 " + failed + " 条" + (firstError == null ? "" : "；首个：" + firstError));
    }
}
