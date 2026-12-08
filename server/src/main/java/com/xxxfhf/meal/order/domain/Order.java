package com.xxxfhf.meal.order.domain;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.Jackson3TypeHandler;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 订单。表名 `order` 是 MySQL 关键字，必须带反引号。
 *
 * 四组 JSON 快照（region / address / items / cancelRequest）+ 金额四件套，
 * 共同支撑一条铁律：**订单不依赖实时表**。改价、改配菜、改区域名、删地址，
 * 历史订单与备菜统计都不受影响。
 */
@TableName(value = "`order`", autoResultMap = true)
public class Order {

    /**
     * wrapper 写 JSON 列时必须带的映射参数。
     *
     * <p>实体字段上标了 {@code @TableField(typeHandler = ...)} 只管 {@code insert} /
     * {@code update(entity, ...)}；{@code Wrappers.lambdaUpdate().set(Order::getXxx, obj)}
     * 走的是「值 → Object → UnknownTypeHandler → ObjectTypeHandler」那条路，
     * 不认实体上的 typeHandler。拿它去写 JSON 列，MySQL 驱动会按 Java 序列化处理，
     * 自定义类型（如 {@link CancelRequest} 这个 record）当场抛 {@code NotSerializableException}。
     *
     * <p>用法：{@code .set(Order::getCancelRequest, value, Order.JSON_TYPE_HANDLER)}
     */
    public static final String JSON_TYPE_HANDLER =
            "typeHandler=com.baomidou.mybatisplus.extension.handlers.Jackson3TypeHandler";

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 订单号，yyyyMMdd-000001，对人报单号用这个 */
    private String orderNo;

    /**
     * 下单幂等号，前端每次提交生成一个，靠唯一索引拦住双击与重试。
     * 手工补单、代客下单可以留空（MySQL 唯一索引允许多个 NULL）。
     */
    private String requestId;

    private Long userId;

    private LocalDate serveDate;

    /** pickup 自取 / delivery 配送 */
    private String deliveryType;

    /** 配送单的区域；**自取单为空**（自取单没有地址，也就没有区域） */
    private Long regionId;

    @TableField(typeHandler = Jackson3TypeHandler.class)
    private RegionSnapshot regionSnapshot;

    @TableField(typeHandler = Jackson3TypeHandler.class)
    private AddressSnapshot addressSnapshot;

    @TableField(typeHandler = Jackson3TypeHandler.class)
    private List<OrderItem> items;

    private Integer goodsAmount;
    private Integer specAmount;
    private Integer deliveryFee;

    /**
     * 优惠金额（分），**下单快照**，未用券为 0。
     *
     * <p>改券模板、停发券、撤回券都**不回写这里** —— 与「金额四件套都是快照」
     * 同一条铁律：历史订单与对账只读落库那一刻的数。
     */
    private Integer discountAmount;

    /**
     * 券后应付（分）= {@code goodsAmount + specAmount + deliveryFee − discountAmount}。
     *
     * <p><b>语义在 v3.91 收敛</b>：此前等于前三项之和。全系统（六桶、勾稽、退款上限、
     * 日结快照、经营分析、渠道汇总）都读这一列，让它继续表示「原价」就要在每一处
     * 再减一次优惠 —— 六处各减一次，迟早有一处忘了减，而那一处会把账算多。
     * 改成「这是你要收的钱」，既有消费方一个都不用改。
     */
    private Integer totalAmount;

    /**
     * 实收金额（分）：商家确认收款时填，默认带出 {@code totalAmount}。
     *
     * <p><b>不进六桶与勾稽</b>，只用于渠道汇总的「收到」列与对账页的「收付差额」。
     * 一笔应收 12 的单用户转了 15，若「已收」记 15，则 12 − 15 = −3，勾稽天天报差额，
     * 而这不是错账、是多收了钱。把「多收」放单独一格，账平、钱也看得见。
     *
     * <p>为空表示历史单（v3.91 之前没有这个概念），一律回退 {@code totalAmount}。
     */
    private Integer receivedAmount;

    /** pending_accept / accepted / ready / completed / cancelled / rejected（ready：自取=待取餐，配送=配送中） */
    private String status;

    /** 取消申请中。为 true 时商家端禁用接单，必须先批或驳 */
    private Boolean cancelRequested;

    @TableField(typeHandler = Jackson3TypeHandler.class)
    private CancelRequest cancelRequest;

    /**
     * 取消申请提交时间。
     *
     * 单独存一列而不是从 cancel_request JSON 里取：超时自动同意任务要按时间范围扫描，
     * 只有独立列才能走索引（JSON 里取字段是逐行计算，几百单就会拖慢）。
     */
    private LocalDateTime cancelRequestedAt;

    /** unpaid / claimed / paid / refunding / refunded */
    private String payStatus;

    private String payMethod;

    /** 4 位取餐码，当日唯一。配送单同样生成，送达时核对 */
    private String pickupCode;

    /** 自取时段，仅自取单有值 */
    private String pickupSlot;

    /** 份数是否已被「超时未付款」释放；为 true 时商家端置顶标红 */
    private Boolean stockReleased;
    private LocalDateTime stockReleasedAt;

    /** 商家拒单原因。必填，用户端订单详情直接展示 */
    private String rejectReason;

    private String remark;

    private LocalDateTime createdAt;
    private LocalDateTime acceptedAt;
    private LocalDateTime claimedAt;
    private LocalDateTime paidAt;
    private LocalDateTime refundedAt;

    /** 标记退款的操作人，防重复退 */
    private Long refundOperator;

    /** 实际退款金额（分）。为 null 表示 v3.49 之前退的历史单，按 totalAmount 对待 */
    private Integer refundAmount;
    /** 退款备注：退到哪个账户、为什么少退 */
    private String refundRemark;

    /**
     * 转入待退款的时间。
     *
     * <p>退款台账要算「这笔钱挂了多久」，没有它只能拿 {@code updatedAt} 凑 ——
     * 而任何一次无关的改动都会刷新那个时间，等于把「拖了 5 天」显示成「今天刚欠」。
     */
    private LocalDateTime refundingAt;

    /**
     * 退款方式，取值为字典 {@code pay_method} 的 item_value。
     *
     * <p>不是「好看一点」才加的：渠道净额（微信收 1000、退 60、净 940）靠它。
     * 不分渠道，月底只能看到总账一个数，核实不了任何一个钱包。
     */
    private String refundMethod;

    /** 退款原因，见 {@link RefundReason}；历史单为空表示未记录，页面显示「未记录」而不猜值 */
    private String refundReason;

    /* ---------------- getters / setters ---------------- */

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getOrderNo() {
        return orderNo;
    }

    public void setOrderNo(String orderNo) {
        this.orderNo = orderNo;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public LocalDate getServeDate() {
        return serveDate;
    }

    public void setServeDate(LocalDate serveDate) {
        this.serveDate = serveDate;
    }

    public String getDeliveryType() {
        return deliveryType;
    }

    public void setDeliveryType(String deliveryType) {
        this.deliveryType = deliveryType;
    }

    public Long getRegionId() {
        return regionId;
    }

    public void setRegionId(Long regionId) {
        this.regionId = regionId;
    }

    public RegionSnapshot getRegionSnapshot() {
        return regionSnapshot;
    }

    public void setRegionSnapshot(RegionSnapshot regionSnapshot) {
        this.regionSnapshot = regionSnapshot;
    }

    public AddressSnapshot getAddressSnapshot() {
        return addressSnapshot;
    }

    public void setAddressSnapshot(AddressSnapshot addressSnapshot) {
        this.addressSnapshot = addressSnapshot;
    }

    public List<OrderItem> getItems() {
        return items;
    }

    public void setItems(List<OrderItem> items) {
        this.items = items;
    }

    public Integer getGoodsAmount() {
        return goodsAmount;
    }

    public void setGoodsAmount(Integer goodsAmount) {
        this.goodsAmount = goodsAmount;
    }

    public Integer getSpecAmount() {
        return specAmount;
    }

    public void setSpecAmount(Integer specAmount) {
        this.specAmount = specAmount;
    }

    public Integer getDeliveryFee() {
        return deliveryFee;
    }

    public void setDeliveryFee(Integer deliveryFee) {
        this.deliveryFee = deliveryFee;
    }

    public Integer getDiscountAmount() {
        return discountAmount;
    }

    public void setDiscountAmount(Integer discountAmount) {
        this.discountAmount = discountAmount;
    }

    public Integer getReceivedAmount() {
        return receivedAmount;
    }

    public void setReceivedAmount(Integer receivedAmount) {
        this.receivedAmount = receivedAmount;
    }

    /** 优惠金额（分），空值按 0 —— 历史单没有这一列 */
    public int discountOrZero() {
        return discountAmount == null ? 0 : discountAmount;
    }

    /**
     * 原价（分）= 商品 + 规格 + 配送。**只用于展示「优惠前多少」**，不参与任何账务计算。
     *
     * <p>不额外存一列：它是三个快照的派生值，存了就有第四个可能与前三项不一致的数。
     */
    public int originalAmount() {
        int goods = goodsAmount == null ? 0 : goodsAmount;
        int spec = specAmount == null ? 0 : specAmount;
        int delivery = deliveryFee == null ? 0 : deliveryFee;
        return goods + spec + delivery;
    }

    /** 实收金额（分）：为空回退 {@code totalAmount}，兼容 v3.91 之前的历史单 */
    public int receivedOrTotal() {
        return receivedAmount == null ? (totalAmount == null ? 0 : totalAmount) : receivedAmount;
    }

    public Integer getTotalAmount() {
        return totalAmount;
    }

    public void setTotalAmount(Integer totalAmount) {
        this.totalAmount = totalAmount;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Boolean getCancelRequested() {
        return cancelRequested;
    }

    public void setCancelRequested(Boolean cancelRequested) {
        this.cancelRequested = cancelRequested;
    }

    public CancelRequest getCancelRequest() {
        return cancelRequest;
    }

    public void setCancelRequest(CancelRequest cancelRequest) {
        this.cancelRequest = cancelRequest;
    }

    public LocalDateTime getCancelRequestedAt() {
        return cancelRequestedAt;
    }

    public void setCancelRequestedAt(LocalDateTime cancelRequestedAt) {
        this.cancelRequestedAt = cancelRequestedAt;
    }

    public String getPayStatus() {
        return payStatus;
    }

    public void setPayStatus(String payStatus) {
        this.payStatus = payStatus;
    }

    public String getPayMethod() {
        return payMethod;
    }

    public void setPayMethod(String payMethod) {
        this.payMethod = payMethod;
    }

    public String getPickupCode() {
        return pickupCode;
    }

    public void setPickupCode(String pickupCode) {
        this.pickupCode = pickupCode;
    }

    public String getPickupSlot() {
        return pickupSlot;
    }

    public void setPickupSlot(String pickupSlot) {
        this.pickupSlot = pickupSlot;
    }

    public Boolean getStockReleased() {
        return stockReleased;
    }

    public void setStockReleased(Boolean stockReleased) {
        this.stockReleased = stockReleased;
    }

    public LocalDateTime getStockReleasedAt() {
        return stockReleasedAt;
    }

    public void setStockReleasedAt(LocalDateTime stockReleasedAt) {
        this.stockReleasedAt = stockReleasedAt;
    }

    public String getRejectReason() {
        return rejectReason;
    }

    public void setRejectReason(String rejectReason) {
        this.rejectReason = rejectReason;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getAcceptedAt() {
        return acceptedAt;
    }

    public void setAcceptedAt(LocalDateTime acceptedAt) {
        this.acceptedAt = acceptedAt;
    }

    public LocalDateTime getClaimedAt() {
        return claimedAt;
    }

    public void setClaimedAt(LocalDateTime claimedAt) {
        this.claimedAt = claimedAt;
    }

    public LocalDateTime getPaidAt() {
        return paidAt;
    }

    public void setPaidAt(LocalDateTime paidAt) {
        this.paidAt = paidAt;
    }

    public LocalDateTime getRefundedAt() {
        return refundedAt;
    }

    public void setRefundedAt(LocalDateTime refundedAt) {
        this.refundedAt = refundedAt;
    }

    public Integer getRefundAmount() {
        return refundAmount;
    }

    public void setRefundAmount(Integer refundAmount) {
        this.refundAmount = refundAmount;
    }

    public String getRefundRemark() {
        return refundRemark;
    }

    public void setRefundRemark(String refundRemark) {
        this.refundRemark = refundRemark;
    }

    public Long getRefundOperator() {
        return refundOperator;
    }

    public void setRefundOperator(Long refundOperator) {
        this.refundOperator = refundOperator;
    }

    public LocalDateTime getRefundingAt() {
        return refundingAt;
    }

    public void setRefundingAt(LocalDateTime refundingAt) {
        this.refundingAt = refundingAt;
    }

    public String getRefundMethod() {
        return refundMethod;
    }

    public void setRefundMethod(String refundMethod) {
        this.refundMethod = refundMethod;
    }

    public String getRefundReason() {
        return refundReason;
    }

    public void setRefundReason(String refundReason) {
        this.refundReason = refundReason;
    }
}
