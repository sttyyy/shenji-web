package cn.shenji.web.toolbox;

import static cn.shenji.web.toolbox.SpecialistToolbox.rows;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import org.w3c.dom.Node;

final class ImageTools {
    private ImageTools() {}

    static SpecialistToolbox.Result match(List<SpecialistToolbox.Source> files, Map<String, Object> parameters) throws IOException {
        var hashes = new ArrayList<Long>();
        var colors = new ArrayList<int[]>();
        for (var file : files) {
            var mini = scaled(read(file).image(), 9, 8);
            long hash = 0;
            var histogram = new int[64];
            for (int y = 0; y < 8; y++) for (int x = 0; x < 9; x++) {
                int rgb = mini.getRGB(x, y);
                if (x < 8) hash = (hash << 1) | (luma(rgb) > luma(mini.getRGB(x + 1, y)) ? 1 : 0);
                histogram[((rgb >>> 22) & 3) * 16 + ((rgb >>> 14) & 3) * 4 + ((rgb >>> 6) & 3)]++;
            }
            hashes.add(hash); colors.add(histogram);
        }
        int threshold = (Integer) parameters.get("threshold");
        var matches = new ArrayList<Map<String, Object>>();
        for (int left = 0; left < hashes.size(); left++) for (int right = left + 1; right < hashes.size(); right++) {
            var a = files.get(left); var b = files.get(right);
            int distance = Long.bitCount(hashes.get(left) ^ hashes.get(right));
            int colorDelta = 0;
            for (int bin = 0; bin < 64; bin++) colorDelta += Math.abs(colors.get(left)[bin] - colors.get(right)[bin]);
            int score = (int) Math.round(75d * (64 - distance) / 64 + 25d * (144 - colorDelta) / 144);
            matches.add(a.location("对照图", b.projectPath(), "对照源文件ID", b.fileId(), "对照源版本ID", b.versionId(),
                    "相似分", score, "感知距离", distance, "文件指纹相同", a.sha256().equals(b.sha256()) ? "是" : "否",
                    "复核", score >= threshold ? "相似候选" : "低于阈值"));
        }
        matches.sort(Comparator.comparingInt(item -> -(Integer) item.get("相似分")));
        return SpecialistToolbox.result(rows("图像对数", matches.size(),
                        "相似候选数", matches.stream().filter(item -> (Integer) item.get("相似分") >= threshold).count(),
                        "最低相似分", threshold, "算法", "dHash 结构距离与色彩直方图联合评分"),
                Map.of("相似图像对", matches));
    }

    static SpecialistToolbox.Result review(List<SpecialistToolbox.Source> files, int minResidual) throws IOException {
        var metadata = new ArrayList<Map<String, Object>>();
        var regions = new ArrayList<Map<String, Object>>();
        var artifacts = new ArrayList<SpecialistToolbox.Artifact>();
        for (var file : files) {
            var loaded = read(file);
            var raw = loaded.image();
            double scale = Math.min(1, 1000d / Math.max(raw.getWidth(), raw.getHeight()));
            var image = scale == 1 ? raw : scaled(raw, Math.max(1, (int) Math.round(raw.getWidth() * scale)),
                    Math.max(1, (int) Math.round(raw.getHeight() * scale)));
            var copy = ImageIO.read(new ByteArrayInputStream(jpeg(image)));
            var heat = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            int grid = 4;
            double[] sums = new double[grid * grid];
            int[] sizes = new int[sums.length];
            for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
                int diff = Math.abs(luma(image.getRGB(x, y)) - luma(copy.getRGB(x, y)));
                int tile = grid * (y * grid / image.getHeight()) + (x * grid / image.getWidth());
                sums[tile] += diff; sizes[tile]++;
                heat.setRGB(x, y, (Math.min(diff * 10, 255) << 16) | (Math.min(diff * 4, 160) << 8));
            }
            boolean jpeg = "JPEG".equals(loaded.format());
            double[] scores = java.util.stream.IntStream.range(0, sums.length).mapToDouble(i -> sizes[i] == 0 ? 0 : sums[i] / sizes[i]).toArray();
            double[] sorted = scores.clone();
            java.util.Arrays.sort(sorted);
            double median = (sorted[7] + sorted[8]) / 2;
            for (int i = 0; i < scores.length; i++) if (jpeg && sizes[i] > 0 && scores[i] >= Math.max(minResidual, median * 2.5)) {
                int x = (int) Math.ceil((i % grid) * raw.getWidth() / (double) grid);
                int y = (int) Math.ceil((i / grid) * raw.getHeight() / (double) grid);
                int width = (int) Math.ceil((i % grid + 1) * raw.getWidth() / (double) grid) - x;
                int height = (int) Math.ceil((i / grid + 1) * raw.getHeight() / (double) grid) - y;
                regions.add(file.location("区域（原图像素）", x + "," + y + "," + width + "," + height,
                        "平均亮度残差", round(scores[i]), "片内残差中位数", round(median),
                        "复核", "定位高残差，核对纹理、二次压缩和编辑记录"));
            }
            var out = new ByteArrayOutputStream();
            ImageIO.write(heat, "png", out);
            String name = "压缩差异预览-" + (artifacts.size() + 1) + ".png";
            artifacts.add(new SpecialistToolbox.Artifact(name, out.toByteArray()));
            metadata.add(file.location("图像格式", loaded.format(), "宽", raw.getWidth(), "高", raw.getHeight(),
                    "EXIF 段", loaded.exif() ? "存在" : "未发现", "差异图", name,
                    "复核", jpeg ? "结合原始照片、传输和编辑记录核对" : "此格式的差异图显示模拟压缩残差"));
        }
        return new SpecialistToolbox.Result(rows("图像数", files.size(), "需复核区域", regions.size(), "最低亮度残差", minResidual,
                "口径", "压缩残差与元数据仅供人工辅助复核"),
                Map.of("图像元数据", metadata, "局部观察", regions), artifacts);
    }

    private static Loaded read(SpecialistToolbox.Source file) throws IOException {
        try (var stream = ImageIO.createImageInputStream(file.path().toFile())) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IllegalArgumentException("无法识别图片格式：" + file.name());
            var reader = readers.next();
            try {
                reader.setInput(stream, true, false);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > 16_000_000)
                    throw new IllegalArgumentException("图片超过 1600 万像素：" + file.name());
                String format = reader.getFormatName().toUpperCase(java.util.Locale.ROOT);
                boolean exif = false;
                if ("JPEG".equals(format)) {
                    try {
                        var metadata = reader.getImageMetadata(0);
                        exif = metadata != null && exif(metadata.getAsTree("javax_imageio_jpeg_image_1.0"));
                    } catch (IOException | RuntimeException invalid) { /* Some JPEGs omit readable metadata. */ }
                }
                return new Loaded(reader.read(0), format, exif);
            } finally { reader.dispose(); }
        }
    }

    private static boolean exif(Node node) {
        if (node instanceof javax.imageio.metadata.IIOMetadataNode item && item.getUserObject() instanceof byte[] data
                && data.length >= 6 && data[0] == 'E' && data[1] == 'x' && data[2] == 'i' && data[3] == 'f'
                && data[4] == 0 && data[5] == 0) return true;
        for (Node child = node.getFirstChild(); child != null; child = child.getNextSibling()) if (exif(child)) return true;
        return false;
    }

    private static byte[] jpeg(BufferedImage image) throws IOException {
        var output = new ByteArrayOutputStream();
        var writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (var stream = ImageIO.createImageOutputStream(output)) {
            writer.setOutput(stream);
            var options = writer.getDefaultWriteParam();
            options.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            options.setCompressionQuality(.92f);
            writer.write(null, new IIOImage(scaled(image, image.getWidth(), image.getHeight()), null, null), options);
            stream.flush();
        } finally { writer.dispose(); }
        return output.toByteArray();
    }

    private static BufferedImage scaled(BufferedImage source, int width, int height) {
        var target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        var graphics = target.createGraphics();
        try {
            graphics.setColor(Color.WHITE); graphics.fillRect(0, 0, width, height);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.drawImage(source, 0, 0, width, height, null);
        } finally { graphics.dispose(); }
        return target;
    }
    private static int luma(int rgb) { return (((rgb >> 16) & 255) * 299 + ((rgb >> 8) & 255) * 587 + (rgb & 255) * 114) / 1000; }
    private static double round(double value) { return Math.round(value * 100d) / 100d; }
    private record Loaded(BufferedImage image, String format, boolean exif) {}
}
