package com.xxxfhf.meal.file.service;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Iterator;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 证照水印效果预览：不是断言测试，是一个「跑一次、出一张图」的调参工具。
 *
 * <p>为什么用单测而不是接口：证照只有两张、一次性的事，走一遍上传接口要起服务、
 * 拿 token、传文件，调一次参数就得重来一轮。放在测试里，改完常量点一下就跑，
 * 输出直接落盘，用看图软件放大比对关键字段是否还清楚。
 *
 * <p>用法：
 * <ol>
 *   <li>把原图放到 {@link #INPUT_PATH}，或在下面改成你自己的路径；</li>
 *   <li>调 {@code ALPHA / ANGLE_DEG / FONT_SCALE / ROW_GAP / COL_GAP} 五个常量；</li>
 *   <li>执行 {@code mvn -Dtest=WatermarkPreviewTest test}，或 IDE 里点行号旁的绿三角；</li>
 *   <li>到 {@code server/target/watermark/} 打开输出的图，<b>放大看信用代码、许可证编号、有效期</b>。</li>
 * </ol>
 *
 * <p>调参方向：字糊了 → 降 {@code ALPHA} 或缩 {@code FONT_SCALE}；水印太稀盖不住 →
 * 缩 {@code ROW_GAP}；一行字太长跑到图外 → 缩 {@code FONT_SCALE}。
 *
 * <p>参数定下来之后，{@link #applyWatermark} 可以整段搬进 {@code ImageCompressor}，
 * 在 {@code downscale()} 之后、{@code encodeJpeg()} 之前调用一次即可。
 *
 * $env:JAVA_HOME = "D:\Java\ms-17.0.19"
 * mvn -B -s maven-settings.xml test -Dtest=WatermarkPreviewTest
 */
class WatermarkPreviewTest {

    // ==================== 只改这两行 ====================

    /** 原图路径。相对路径按 {@code server/} 解析；建议直接写绝对路径，省得混 */
//    private static final String INPUT_PATH = "C:/Users/10728/Desktop/xxxf文件/证件/营业执照纸条.jpg";
    private static final String INPUT_PATH = "C:/Users/10728/Desktop/xxxf文件/证件/食品经营许可纸条.jpg";

    /** 输出路径。相对路径落在 {@code server/target/} 下，跑完去那里找 */
//    private static final String OUTPUT_PATH = "C:/Users/10728/Desktop/xxxf文件/证件/yyzzsy.jpg";
    private static final String OUTPUT_PATH = "C:/Users/10728/Desktop/xxxf文件/证件/spjyxksy.jpg";

    // ==================== 水印文案 ====================

    /**
     * 水印文字。
     *
     * <p>别加「严禁复制」「严禁保存」——顾客截图给家人看是正常行为，写了自相矛盾；
     * 也别写「仅供办理XX业务」——会削弱公示效力。带「他用无效」是明确的意思表示，
     * 日后维权时比空口说「这是我拍的」有用。
     */
    private static final String TEXT = "仅用于「烟火便当」小程序公示，他用无效";

    // ==================== 调这五个参数 ====================

    /**
     * 不透明度，0~255。28 ≈ 11%。
     *
     * <p>常见防盗图水印是 25%~35%（64~89），那个浓度在证照上会把 18 位信用代码压糊。
     * 证照要「看得清」优先，所以默认压到 11%。低于 8% 又容易被裁边裁掉。
     */
    private static final int ALPHA = 28;

    /** 倾斜角度，负值即左下到右上的常见水印走向 */
    private static final double ANGLE_DEG = -30;

    /** 字号 = 图片短边 × 该值。850×1200 的 A4 竖图取 0.035 → 约 30px */
    private static final double FONT_SCALE = 0.035;

    /** 行距 = 字号 × 该值。3.2 → 整图约 5 行；想更密就调到 2.4 左右 */
    private static final double ROW_GAP = 3.2;

    /** 列距 = 文字宽 + 字号 × 该值。奇偶行还会错开半格，避免竖列对齐得太整齐 */
    private static final double COL_GAP = 2.0;

    // ==================== 与线上保持一致，一般不用动 ====================

    /** 长边上限，对齐 {@code app.upload.max-edge} 的默认值 1200 */
    private static final int LONG_EDGE = 1200;

    /** JPEG 质量，对齐 {@code app.upload.jpeg-quality} 的默认值 0.82 */
    private static final float JPEG_QUALITY = 0.82f;

    @Test
    @DisplayName("烧一张水印预览图，人工判断关键字段是否还能看清")
    void renderPreview() throws IOException {
        Path input = Paths.get(INPUT_PATH);
        Assumptions.assumeTrue(Files.isRegularFile(input),
                "未找到原图，已跳过。请把证照图片放到：" + input.toAbsolutePath());

        BufferedImage raw = ImageIO.read(input.toFile());
        assertTrue(raw != null, "图片无法解析（可能不是 jpg/png），换一张试试");

        BufferedImage scaled = toRgbAndScale(raw, LONG_EDGE);
        int fontSize = Math.max(12,
                (int) Math.round(Math.min(scaled.getWidth(), scaled.getHeight()) * FONT_SCALE));
        Font font = pickCjkFont(fontSize);

        applyWatermark(scaled, TEXT, font);

        Path out = Paths.get(OUTPUT_PATH);
        if (out.getParent() != null) {
            Files.createDirectories(out.getParent());
        }
        writeJpeg(scaled, out, JPEG_QUALITY);

        assertTrue(Files.size(out) > 0, "输出文件为空，写入可能失败");

        System.out.printf(Locale.ROOT, """

                [水印预览] 原图 %d×%d → 输出 %d×%d
                  文案     : %s
                  字体     : %s %dpx
                  不透明度 : %d/255（%.1f%%）
                  角度     : %.0f°
                  行距     : %.1f × 字号
                  列距     : 文字宽 + %.1f × 字号
                  输出     : %s
                  下一步   : 放大看信用代码、许可证编号、有效期是否还能辨认
                """,
                raw.getWidth(), raw.getHeight(), scaled.getWidth(), scaled.getHeight(),
                TEXT,
                font.getFamily(Locale.ROOT), fontSize,
                ALPHA, ALPHA * 100.0 / 255,
                ANGLE_DEG,
                ROW_GAP,
                COL_GAP,
                out.toAbsolutePath());
    }

    /**
     * 在整张图上铺斜向文字。
     *
     * <p>以图片中心为旋转原点，向外铺一个「对角线长度」为半径的方形区域——
     * 旋转后四个角才不会有空白漏掉。奇偶行错开半个列距，看起来是散铺而不是网格。
     *
     * <p>参数全部取自本类常量，搬进生产代码时把常量一起带走。
     */
    static void applyWatermark(BufferedImage image, String text, Font font) {
        int width = image.getWidth();
        int height = image.getHeight();
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                    RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setFont(font);
            // 黑色 + 低 alpha：白底证件上呈现为浅灰，比直接用灰更有层次
            g.setColor(new Color(0, 0, 0, ALPHA));

            FontMetrics fm = g.getFontMetrics();
            float size = font.getSize2D();
            int stepX = Math.max(1, fm.stringWidth(text) + Math.round(size * (float) COL_GAP));
            int stepY = Math.max(1, Math.round(size * (float) ROW_GAP));

            double cx = width / 2.0;
            double cy = height / 2.0;
            AffineTransform saved = g.getTransform();
            g.rotate(Math.toRadians(ANGLE_DEG), cx, cy);

            int radius = (int) Math.ceil(Math.hypot(width, height) / 2.0) + stepY;
            int row = 0;
            for (int y = (int) (cy - radius); y <= cy + radius; y += stepY, row++) {
                int offset = (row % 2 == 0) ? 0 : stepX / 2;
                for (int x = (int) (cx - radius) - offset; x <= cx + radius; x += stepX) {
                    g.drawString(text, x, y);
                }
            }
            g.setTransform(saved);
        } finally {
            g.dispose();
        }
    }

    /**
     * 挑一个能显示中文的字体。
     *
     * <p>这一步不能省：运行镜像 {@code eclipse-temurin:17-jre} 里只装了 curl，
     * 没有任何中文字体，{@code drawString} 会画出一排豆腐块。而 Windows 开发机有中文字体，
     * 本地跑一百遍都正常——只有部署到 Linux 才现形。所以在选字体时就先验一遍
     * {@code canDisplayUpTo}，验不过直接中止，而不是默默产出一张方块图。
     */
    private static Font pickCjkFont(int size) {
        String[] candidates = {
                "Microsoft YaHei", "微软雅黑", "SimHei", "PingFang SC",
                "Noto Sans CJK SC", "Source Han Sans SC", "WenQuanYi Zen Hei",
        };
        for (String name : candidates) {
            Font candidate = new Font(name, Font.PLAIN, size);
            if (candidate.canDisplayUpTo(TEXT) < 0) {
                return candidate;
            }
        }
        Font fallback = new Font(Font.SANS_SERIF, Font.PLAIN, size);
        if (fallback.canDisplayUpTo(TEXT) < 0) {
            return fallback;
        }
        Assumptions.abort("本机没有能显示中文的字体，烧出来会是方块。"
                + "请安装中文字体，或把 TEXT 临时改成英文再跑。");
        return fallback;
    }

    /** 铺白底转 RGB（JPEG 无透明通道）并按长边等比缩小，不做放大 */
    private static BufferedImage toRgbAndScale(BufferedImage src, int maxEdge) {
        int width = src.getWidth();
        int height = src.getHeight();
        int longest = Math.max(width, height);
        double scale = longest > maxEdge ? (double) maxEdge / longest : 1.0;
        int tw = Math.max(1, (int) Math.round(width * scale));
        int th = Math.max(1, (int) Math.round(height * scale));

        BufferedImage dst = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, tw, th);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(src, 0, 0, tw, th, null);
        } finally {
            g.dispose();
        }
        return dst;
    }

    private static void writeJpeg(BufferedImage image, Path out, float quality) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            throw new IllegalStateException("缺少 JPEG 编码器");
        }
        ImageWriter writer = writers.next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out.toFile())) {
            if (ios == null) {
                throw new IOException("无法创建输出流：" + out);
            }
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null, new IIOImage(image, null, null), param);
        } finally {
            writer.dispose();
        }
    }
}
