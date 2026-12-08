package com.xxxfhf.meal.finance.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.xxxfhf.meal.finance.domain.FinanceDailySnapshot;
import com.xxxfhf.meal.menu.ServeDateClock;
import com.xxxfhf.meal.order.domain.Order;
import com.xxxfhf.meal.order.domain.OrderStatus;
import com.xxxfhf.meal.order.domain.OrderStatusLog;
import com.xxxfhf.meal.order.domain.PayStatus;
import com.xxxfhf.meal.order.mapper.OrderMapper;
import com.xxxfhf.meal.order.mapper.OrderStatusLogMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;

/**
 * 渠道汇总导出（P0-2 / FR-05）。
 *
 * <p>这张表是**给会计看的**，所以测试读的是真的 xlsx，不是内存里的 record：
 * 列序错一格、Sheet 名被改名、合计行没写进去，人拿到文件才会发现，而那时已经在核账了。
 *
 * <p>三条不能破的规矩：
 * <ul>
 *   <li>三个 Sheet 的名字与顺序固定，新表往后加；已有名字列序不动（会计手里有按列位置取数的旧表）；</li>
 *   <li>渠道表末尾必须有 <b>合计 / 净已收 / 收付差额 / 差</b> 四行 —— 只给各渠道的数字，对不上时只能回来问开发；
 *       （v3.91 券上线后加了「收付差额」：渠道记实收、六桶记券后应收，缺这一行这张表天天报不平）</li>
 *   <li>差额行要自己下判断（「对得上」/「请核查」），不能把差额丢给人去看。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class FinanceServiceExportTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 1);

    private static final int COL_NAME = 0;
    private static final int COL_AMOUNT = 1;
    private static final int COL_SNAPSHOT = 3;

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private OrderStatusLogMapper statusLogMapper;
    @Mock
    private ServeDateClock clock;

    private FinanceService service;

    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, Order.class);
        TableInfoHelper.initTableInfo(assistant, OrderStatusLog.class);
    }

    @BeforeEach
    void setUp() {
        service = new FinanceService(orderMapper, statusLogMapper, clock);
        lenient().when(statusLogMapper.selectList(any())).thenReturn(List.of());
    }

    /* ==================== 造数据 ==================== */

    private void givenOrders(Order... orders) {
        lenient().when(orderMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(orders)));
    }

    private static Order order(long id, String status, String payStatus, String payMethod, int total) {
        Order order = new Order();
        order.setId(id);
        order.setOrderNo("20261201-00000" + id);
        order.setServeDate(DAY);
        order.setStatus(status);
        order.setPayStatus(payStatus);
        order.setPayMethod(payMethod);
        order.setTotalAmount(total);
        return order;
    }

    private static FinanceDailySnapshot snapshot(int netReceived) {
        FinanceDailySnapshot row = new FinanceDailySnapshot();
        row.setId(11L);
        row.setServeDate(DAY);
        row.setVersion(1);
        row.setReceivableAmount(560000);
        row.setReceivableCount(3);
        row.setPaidAmount(560000);
        row.setPaidCount(3);
        row.setUnpaidAmount(0);
        row.setUnpaidCount(0);
        row.setClaimedAmount(0);
        row.setClaimedCount(0);
        row.setRefundingAmount(0);
        row.setRefundingCount(0);
        row.setRefundedAmount(0);
        row.setRefundedCount(0);
        row.setOrderCount(3);
        row.setCheckNetReceivable(560000);
        row.setCheckNetReceived(netReceived);
        row.setCheckDifference(0);
        row.setTriggerType(FinanceSnapshotService.TRIGGER_MANUAL);
        return row;
    }

    /* ==================== 读 xlsx ==================== */

    private static Workbook open(byte[] bytes) throws IOException {
        return new XSSFWorkbook(new ByteArrayInputStream(bytes));
    }

    private static String text(Sheet sheet, int rowIndex, int colIndex) {
        Row row = sheet.getRow(rowIndex);
        if (row == null || row.getCell(colIndex) == null) {
            return "";
        }
        return new DataFormatter().formatCellValue(row.getCell(colIndex));
    }

    private static int lastRow(Sheet sheet) {
        return sheet.getLastRowNum();
    }

    /* ==================== 用例 ==================== */

    @Test
    @DisplayName("三个 Sheet，名字与顺序固定：对账汇总 / 订单明细 / 按收款方式")
    void writesThreeSheetsInFixedOrder() throws IOException {
        givenOrders(order(1, OrderStatus.COMPLETED, PayStatus.PAID, "cash", 1500));

        try (Workbook workbook = open(service.export(DAY))) {
            assertEquals(3, workbook.getNumberOfSheets());
            assertEquals("对账汇总", workbook.getSheetName(0));
            // 未结账不叫「订单明细（当前）」：那个「（当前）」是给已结账日区分的
            assertEquals("订单明细", workbook.getSheetName(1));
            // 新表往后加：有人按位置取前两个 Sheet，插在中间会让人家全部错位
            assertEquals("按收款方式", workbook.getSheetName(2));
        }
    }

    @Test
    @DisplayName("已结账：明细 Sheet 更名「（当前）」，汇总表结账值列填上并多一行变动额")
    void closedDayFillsSnapshotColumnAndAddsChangeRow() throws IOException {
        givenOrders(order(1, OrderStatus.COMPLETED, PayStatus.PAID, "cash", 560000));

        try (Workbook workbook = open(service.export(DAY, snapshot(560000)))) {
            assertEquals("订单明细（当前）", workbook.getSheetName(1),
                    "已结账日必须自证「明细是现在的，不是快照那天的」");

            Sheet summary = workbook.getSheetAt(0);
            // 第 1 行是「应收」：当前值 5600.00，结账值 5600.00，两列并排
            assertEquals("应收（全部有效订单）", text(summary, 1, COL_NAME));
            assertEquals("5600.00", text(summary, 1, COL_AMOUNT));
            assertEquals("5600.00", text(summary, 1, COL_SNAPSHOT));

            // 最后一行是变动额：结账后没再动过账，应为 0
            int last = lastRow(summary);
            assertTrue(text(summary, last, COL_NAME).startsWith("变动额"),
                    "已结账的汇总表末尾应有「变动额」，实际是 " + text(summary, last, COL_NAME));
            assertEquals("0.00", text(summary, last, COL_AMOUNT));
        }
    }

    @Test
    @DisplayName("未结账：结账值列留空，而不是写 0 —— 0 和「没有结账」在账上是两回事")
    void openDayLeavesSnapshotColumnBlank() throws IOException {
        givenOrders(order(1, OrderStatus.COMPLETED, PayStatus.PAID, "cash", 1500));

        try (Workbook workbook = open(service.export(DAY))) {
            Sheet summary = workbook.getSheetAt(0);
            assertEquals("", text(summary, 1, COL_SNAPSHOT));
            assertEquals("", text(summary, lastRow(summary), COL_SNAPSHOT));
            // 没有结账值就不该有「变动额」这一行
            assertTrue(!text(summary, lastRow(summary), COL_NAME).startsWith("变动额"));
        }
    }

    @Test
    @DisplayName("渠道 Sheet 末尾四行：合计 / 净已收 / 收付差额 / 差，且差行为 0 时自己写「对得上」")
    void methodSheetEndsWithSelfCheckRows() throws IOException {
        // 现金收 15 元、支付宝收 41 元；两单退款方式记成了微信，各退 13 / 14 元
        Order cash = order(1, OrderStatus.COMPLETED, PayStatus.PAID, "cash", 1500);
        Order alipay = order(2, OrderStatus.COMPLETED, PayStatus.PAID, "alipay", 4100);
        Order refundCash = order(3, OrderStatus.COMPLETED, PayStatus.REFUNDED, "cash", 1300);
        refundCash.setRefundMethod("wechat");
        refundCash.setRefundAmount(1300);
        Order refundAlipay = order(4, OrderStatus.COMPLETED, PayStatus.REFUNDED, "alipay", 1400);
        refundAlipay.setRefundMethod("wechat");
        refundAlipay.setRefundAmount(1400);
        givenOrders(cash, alipay, refundCash, refundAlipay);

        try (Workbook workbook = open(service.export(DAY))) {
            Sheet sheet = workbook.getSheet("按收款方式");
            int last = lastRow(sheet);

            assertEquals("合计", text(sheet, last - 3, COL_NAME));
            assertTrue(text(sheet, last - 2, COL_NAME).startsWith("净已收"));
            // 券上线后渠道表记实收、六桶记券后应收，两者之间必然夹着这一行
            assertTrue(text(sheet, last - 1, COL_NAME).startsWith("收付差额"),
                    "实际是 " + text(sheet, last - 1, COL_NAME));
            assertTrue(text(sheet, last, COL_NAME).startsWith("差"));

            // 收到 15 + 41 + 13 + 14 = 83 元；退出 13 + 14 = 27；净 56
            assertEquals("83.00", text(sheet, last - 3, COL_AMOUNT));
            assertEquals("27.00", text(sheet, last - 3, COL_AMOUNT + 2));
            assertEquals("56.00", text(sheet, last - 2, COL_AMOUNT + 6));
            // 没填实收 = 收到即应收，差额这行必须是 0，不能是空白
            assertEquals("0.00", text(sheet, last - 1, COL_AMOUNT + 6));
            // 两个独立来源（渠道合计 / 六桶净已收 + 差额）并排，差值必须是 0
            assertEquals("0.00", text(sheet, last, COL_AMOUNT + 6));

            Sheet summary = workbook.getSheetAt(0);
            int netRow = -1;
            for (int i = 1; i <= lastRow(summary); i++) {
                if (text(summary, i, COL_NAME).startsWith("净已收")) {
                    netRow = i;
                }
            }
            assertEquals("56.00", text(summary, netRow, COL_AMOUNT),
                    "渠道合计必须与「对账汇总」的净已收同一个数，否则这张表不能自证");
        }
    }

    @Test
    @DisplayName("券后应收 12、实收 15：渠道记 15，六桶记 12，差额 3 单列，差行仍对得上")
    void methodSheetSeparatesPaymentDeltaFromBuckets() throws IOException {
        // 用户不知道有券、按原价转了 15。若把「已收」记成 15，勾稽 12 − 15 = −3，
        // 每天都报不平 —— 而这不是错账，是多收了钱
        Order order = order(1, OrderStatus.COMPLETED, PayStatus.PAID, "wechat", 1500);
        order.setDiscountAmount(300);
        order.setTotalAmount(1200);
        order.setReceivedAmount(1500);
        givenOrders(order);

        try (Workbook workbook = open(service.export(DAY))) {
            Sheet sheet = workbook.getSheet("按收款方式");
            int last = lastRow(sheet);

            assertEquals("15.00", text(sheet, last - 3, COL_AMOUNT), "渠道表记的是钱实际进了多少");
            assertEquals("12.00", text(sheet, last - 2, COL_AMOUNT + 6), "六桶记券后应收");
            assertEquals("3.00", text(sheet, last - 1, COL_AMOUNT + 6), "多收的 3 元要单独摆出来");
            assertEquals("对得上", text(sheet, last, COL_AMOUNT + 8),
                    "15 = 12 + 3，不应该因为多收就报「请核查」");
        }
    }

    @Test
    @DisplayName("取消单的钱还挂在已收款：渠道合计与净已收差出来，差额行写「请核查」")
    void methodSheetFlagsMoneyLeftOnCancelledOrder() throws IOException {
        // 单子取消了，但收款状态没跟着改回去 —— 钱还在渠道里，六桶已经不认它
        Order cancelled = order(1, OrderStatus.CANCELLED, PayStatus.PAID, "cash", 1000);
        givenOrders(cancelled);

        try (Workbook workbook = open(service.export(DAY))) {
            Sheet sheet = workbook.getSheet("按收款方式");
            int last = lastRow(sheet);

            assertEquals("10.00", text(sheet, last - 3, COL_AMOUNT + 6), "渠道合计仍算着这 10 元");
            assertEquals("0.00", text(sheet, last - 2, COL_AMOUNT + 6), "六桶不认取消单，净已收为 0");
            // 这单没填实收，差额为 0；差异全部来自「取消单的钱还挂着」，不该被差额吃掉
            assertEquals("0.00", text(sheet, last - 1, COL_AMOUNT + 6));
            assertEquals("10.00", text(sheet, last, COL_AMOUNT + 6), "差额要显式写出来");
            assertEquals("请核查", text(sheet, last, COL_AMOUNT + 8),
                    "差额不为 0 时不能只给数字，得直接告诉会计要查");
        }
    }

    @Test
    @DisplayName("渠道 Sheet 的每行金额带笔数，未记录行不会被并进现金")
    void methodSheetKeepsUnrecordedSeparate() throws IOException {
        givenOrders(
                order(1, OrderStatus.COMPLETED, PayStatus.PAID, null, 900),
                order(2, OrderStatus.COMPLETED, PayStatus.PAID, "cash", 600));

        try (Workbook workbook = open(service.export(DAY))) {
            Sheet sheet = workbook.getSheet("按收款方式");
            // 两个渠道行（未记录 + 现金）+ 四行自校验
            assertEquals(6, lastRow(sheet));

            boolean foundUnrecorded = false;
            for (int i = 1; i <= lastRow(sheet); i++) {
                if ("未记录".equals(text(sheet, i, COL_NAME))) {
                    foundUnrecorded = true;
                    assertEquals("9.00", text(sheet, i, COL_AMOUNT));
                    assertEquals(1, Integer.parseInt(text(sheet, i, COL_AMOUNT + 1)));
                }
            }
            assertTrue(foundUnrecorded, "没记方式的 9 元必须单列一行，不能悄悄算进现金");
        }
    }
}
